"""Dịch vụ ghép cặp tự động ST43-ST45: lọc luật nghiệp vụ, chấm điểm ngữ nghĩa, lưu chống trùng và phản hồi."""
from __future__ import annotations

import asyncio
from datetime import datetime, timezone
import logging
import math
from typing import Any, Dict, List, Optional, Set, Tuple

from google.cloud import firestore as _fs
from google.cloud.firestore import Client as FirestoreClient
from google.cloud.firestore_v1 import FieldFilter, Query

from app.core.auth import AccountStateStatus, parse_account_state_snapshot
from app.core.config import Settings, get_settings
from app.core.errors import ApiHTTPException
from app.schemas.matching import (
    MatchCounterpartPost, MatchFeedbackAction, MatchFeedbackResponse,
    MatchScoreBreakdown, MatchStatus, MatchSuggestionItem, PostMatchesResponse,
)
from app.schemas.taxonomy import normalize_area_id, normalize_category_id
from app.services.embedding_service import build_post_embedding_text, local_embed_text
from app.services.vector_index_service import is_post_indexable

logger = logging.getLogger(__name__)

# Ngưỡng chấm điểm đã tinh chỉnh ở ST46
MAX_MATCH_TIME_DELTA_DAYS = 14
MIN_SEMANTIC_SCORE = 0.72
MIN_COMBINED_SCORE = 0.75
MAX_SUGGESTIONS_PER_POST = 5
SEMANTIC_WEIGHT = 0.65
RULE_WEIGHT = 0.35

_COMPATIBLE_CATEGORIES = {
    frozenset({"wallet", "documents"}),
    frozenset({"student_card", "documents"}),
    frozenset({"wallet", "bag"}),
}
_ISOLATED_CAMPUSES = {"campus_1", "campus_2", "campus_3"}


def _to_utc(value: Any) -> Optional[datetime]:
    if not isinstance(value, datetime):
        return None
    return value.replace(tzinfo=timezone.utc) if value.tzinfo is None else value.astimezone(timezone.utc)


def build_match_pair_key(post_id_a: str, post_id_b: str) -> str:
    """Khóa đối xứng cố định để worker retry không tạo cặp trùng."""
    a, b = post_id_a.strip(), post_id_b.strip()
    return f"{a}__{b}" if a <= b else f"{b}__{a}"


def cosine_similarity(vec_a: List[float], vec_b: List[float]) -> float:
    if not vec_a or not vec_b or len(vec_a) != len(vec_b):
        return 0.0
    dot = sum(float(a) * float(b) for a, b in zip(vec_a, vec_b))
    na = sum(float(a) * float(a) for a in vec_a)
    nb = sum(float(b) * float(b) for b in vec_b)
    if na <= 0.0 or nb <= 0.0:
        return 0.0
    sim = dot / (math.sqrt(na) * math.sqrt(nb))
    return round(max(0.0, min(1.0, sim)), 4) if math.isfinite(sim) else 0.0


def _extract_time_ms(post_data: Dict[str, Any]) -> Optional[int]:
    mode = str(post_data.get("timeMode") or "").upper()
    if mode == "EXACT" and isinstance(post_data.get("exactAtMillis"), (int, float)):
        return int(post_data["exactAtMillis"])
    if mode == "RANGE":
        for k in ("rangeEndMillis", "rangeStartMillis"):
            if isinstance(post_data.get(k), (int, float)):
                return int(post_data[k])
    created = _to_utc(post_data.get("createdAt"))
    return int(created.timestamp() * 1000) if created else None


def _score_category(raw_a: Any, raw_b: Any) -> Optional[float]:
    ca = normalize_category_id(raw_a if isinstance(raw_a, str) else None)
    cb = normalize_category_id(raw_b if isinstance(raw_b, str) else None)
    if ca is None or cb is None:
        return None
    if ca == cb:
        return 1.0
    if frozenset({ca.value, cb.value}) in _COMPATIBLE_CATEGORIES:
        return 0.65
    return 0.45 if (ca.value == "other" or cb.value == "other") else None


def _score_area(raw_a: Any, raw_b: Any) -> Optional[float]:
    aa = normalize_area_id(raw_a if isinstance(raw_a, str) else None)
    ab = normalize_area_id(raw_b if isinstance(raw_b, str) else None)
    va, vb = (aa.value if aa else ""), (ab.value if ab else "")
    if va and vb:
        if va == vb:
            return 1.0
        if va in _ISOLATED_CAMPUSES and vb in _ISOLATED_CAMPUSES and va != vb:
            return None
        return 0.55 if (va in _ISOLATED_CAMPUSES or vb in _ISOLATED_CAMPUSES) else 0.30
    return 0.55


def _score_time(source: Dict[str, Any], candidate: Dict[str, Any]) -> Optional[float]:
    lost_doc = source if source.get("type") == "LOST" else candidate
    found_doc = candidate if source.get("type") == "LOST" else source
    lost_ms, found_ms = _extract_time_ms(lost_doc), _extract_time_ms(found_doc)
    if lost_ms is None or found_ms is None:
        return 0.55
    if str(lost_doc.get("timeMode") or "").upper() == "EXACT" and str(found_doc.get("timeMode") or "").upper() == "EXACT":
        if found_ms < lost_ms - 86_400_000:
            return None
    delta_days = abs(found_ms - lost_ms) / 86_400_000.0
    if delta_days > MAX_MATCH_TIME_DELTA_DAYS:
        return None
    if delta_days <= 1.0:
        return 1.0
    if delta_days <= 3.0:
        return 0.80
    return 0.60 if delta_days <= 7.0 else 0.35


def evaluate_business_rules(source: Dict[str, Any], candidate: Dict[str, Any]) -> Optional[Tuple[float, Dict[str, float]]]:
    """Lọc cứng: OPEN + VISIBLE, ngược loại LOST<->FOUND, khác tác giả, hợp danh mục/khu vực/14 ngày."""
    if (
        source.get("status") != "OPEN" or source.get("moderationStatus") != "VISIBLE"
        or candidate.get("status") != "OPEN" or candidate.get("moderationStatus") != "VISIBLE"
    ):
        return None
    if {str(source.get("type") or "").upper(), str(candidate.get("type") or "").upper()} != {"LOST", "FOUND"}:
        return None
    author_a, author_b = str(source.get("authorId") or "").strip(), str(candidate.get("authorId") or "").strip()
    if not author_a or not author_b or author_a == author_b:
        return None
    cat_s = _score_category(source.get("categoryId"), candidate.get("categoryId"))
    area_s = _score_area(source.get("areaId"), candidate.get("areaId"))
    time_s = _score_time(source, candidate)
    if cat_s is None or area_s is None or time_s is None:
        return None
    rule_s = round(0.50 * cat_s + 0.30 * area_s + 0.20 * time_s, 4)
    return rule_s, {"categoryScore": round(cat_s, 4), "areaScore": round(area_s, 4), "timeScore": round(time_s, 4), "ruleScore": rule_s}


def score_match_pair(
    source: Dict[str, Any],
    candidate: Dict[str, Any],
    source_vec: List[float],
    candidate_vec: List[float],
) -> Optional[Tuple[float, Dict[str, float]]]:
    rule_eval = evaluate_business_rules(source, candidate)
    if rule_eval is None:
        return None
    rule_score, breakdown = rule_eval
    sem_score = cosine_similarity(source_vec, candidate_vec)
    if sem_score < MIN_SEMANTIC_SCORE:
        return None
    final_score = round(SEMANTIC_WEIGHT * sem_score + RULE_WEIGHT * rule_score, 4)
    if final_score < MIN_COMBINED_SCORE:
        return None
    return final_score, {"semanticScore": sem_score, **breakdown}


def _derive_pair_status(responses: Dict[str, Any]) -> str:
    vals = {str(responses.get("lost") or "").upper(), str(responses.get("found") or "").upper()}
    if "DISMISSED" in vals:
        return MatchStatus.DISMISSED.value
    return MatchStatus.CONFIRMED.value if "CONFIRMED" in vals else MatchStatus.PENDING.value


def _is_author_active(db: FirestoreClient, author_id: str) -> bool:
    if not author_id:
        return False
    return parse_account_state_snapshot(db.collection("account_states").document(author_id).get(), uid=author_id) == AccountStateStatus.ACTIVE


def _load_candidate_vector(db: FirestoreClient, *, post_id: str, post_data: Dict[str, Any], dimensions: int) -> Optional[List[float]]:
    emb_snap = db.collection("post_embeddings").document(post_id).get()
    if getattr(emb_snap, "exists", False):
        raw_vec = (emb_snap.to_dict() or {}).get("vector")
        if hasattr(raw_vec, "__iter__") and not isinstance(raw_vec, (str, bytes, dict)):
            vec_list = list(raw_vec)
            if len(vec_list) == dimensions:
                return [float(x) for x in vec_list]
    text = build_post_embedding_text(post_data)
    return local_embed_text(text, dimensions=dimensions) if text.strip() else None


def _find_existing_pairs_for_post(db: FirestoreClient, post_id: str) -> List[Any]:
    col = db.collection("match_suggestions")
    seen: Dict[str, Any] = {}
    for field in ("lostPostId", "foundPostId"):
        for snap in col.where(filter=FieldFilter(field, "==", post_id)).stream():
            seen[snap.id] = snap
    return list(seen.values())


def sync_matches_for_post(
    db: FirestoreClient,
    *,
    post_id: str,
    post_data: Optional[Dict[str, Any]],
    vector: Optional[List[float]],
    settings: Optional[Settings] = None,
    now: Optional[datetime] = None,
) -> int:
    """Tính và lưu tối đa top-K gợi ý ghép cặp; giữ nguyên phản hồi CONFIRMED/DISMISSED cũ."""
    cfg = settings or get_settings()
    eff_now = now or datetime.now(tz=timezone.utc)
    has_tomb = bool(getattr(db.collection("post_tombstones").document(post_id).get(), "exists", False))
    author_id = str((post_data or {}).get("authorId") or "").strip() if isinstance(post_data, dict) else ""
    author_active = _is_author_active(db, author_id) if author_id else False

    if not is_post_indexable(post_data, author_active=author_active, has_tombstone=has_tomb):
        for snap in _find_existing_pairs_for_post(db, post_id):
            if (snap.to_dict() or {}).get("status") != MatchStatus.STALE.value:
                snap.reference.update({"status": MatchStatus.STALE.value, "updatedAt": eff_now})
        return 0

    assert isinstance(post_data, dict)
    source_vec = vector or _load_candidate_vector(db, post_id=post_id, post_data=post_data, dimensions=cfg.embedding_dimensions)
    if not source_vec:
        return 0

    opposite = "FOUND" if post_data.get("type") == "LOST" else "LOST"
    cands = list(
        db.collection("posts")
        .where(filter=FieldFilter("moderationStatus", "==", "VISIBLE"))
        .where(filter=FieldFilter("status", "==", "OPEN"))
        .where(filter=FieldFilter("type", "==", opposite))
        .order_by("createdAt", direction=Query.DESCENDING)
        .limit(100)
        .stream()
    )

    scored_rows: List[Tuple[float, str, Dict[str, Any], Dict[str, float]]] = []
    for snap in cands:
        cid = snap.id
        if cid == post_id or getattr(db.collection("post_tombstones").document(cid).get(), "exists", False):
            continue
        cdata = snap.to_dict() or {}
        if not _is_author_active(db, str(cdata.get("authorId") or "").strip()):
            continue
        cvec = _load_candidate_vector(db, post_id=cid, post_data=cdata, dimensions=cfg.embedding_dimensions)
        scored = score_match_pair(post_data, cdata, source_vec, cvec) if cvec else None
        if scored:
            scored_rows.append((scored[0], cid, cdata, scored[1]))

    scored_rows.sort(key=lambda r: (-r[0], r[1]))
    kept: Set[str] = set()
    for final_score, cid, cdata, breakdown in scored_rows[:MAX_SUGGESTIONS_PER_POST]:
        pair_key = build_match_pair_key(post_id, cid)
        kept.add(pair_key)
        is_lost = post_data.get("type") == "LOST"
        lost_id, found_id = (post_id, cid) if is_lost else (cid, post_id)
        lost_auth = author_id if is_lost else str(cdata.get("authorId") or "")
        found_auth = str(cdata.get("authorId") or "") if is_lost else author_id
        pair_ref = db.collection("match_suggestions").document(pair_key)

        @_fs.transactional
        def _upsert_txn(txn: _fs.Transaction) -> None:
            ex = pair_ref.get(transaction=txn)
            ex_data = (ex.to_dict() if getattr(ex, "exists", False) else None) or {}
            responses = dict(ex_data.get("responses") or {})
            txn.set(pair_ref, {
                "pairKey": pair_key, "lostPostId": lost_id, "foundPostId": found_id,
                "lostAuthorId": lost_auth, "foundAuthorId": found_auth,
                "participantUids": [lost_auth, found_auth], "score": final_score,
                "breakdown": breakdown, "status": _derive_pair_status(responses),
                "responses": responses, "sourceVersion": int(post_data.get("version") or 1),
                "createdAt": ex_data.get("createdAt") or eff_now, "updatedAt": eff_now,
            }, merge=True)

        _upsert_txn(db.transaction())

    # Thu hồi gợi ý PENDING cũ nếu bài sau khi sửa không còn khớp
    for old_snap in _find_existing_pairs_for_post(db, post_id):
        if old_snap.id not in kept and (old_snap.to_dict() or {}).get("status") == MatchStatus.PENDING.value:
            old_snap.reference.update({"status": MatchStatus.STALE.value, "updatedAt": eff_now})
    return len(kept)


def _counterpart_status(db: FirestoreClient, counterpart_id: str) -> Tuple[Optional[Dict[str, Any]], bool, Optional[str]]:
    p_snap = db.collection("posts").document(counterpart_id).get()
    t_snap = db.collection("post_tombstones").document(counterpart_id).get()
    if getattr(t_snap, "exists", False) or not getattr(p_snap, "exists", False):
        return None, False, "Bài đăng đối ứng đã bị xóa."
    data = p_snap.to_dict() or {}
    if not _is_author_active(db, str(data.get("authorId") or "").strip()):
        return data, False, "Tài khoản người đăng không còn hoạt động."
    if data.get("moderationStatus") != "VISIBLE":
        return data, False, "Bài đăng đối ứng hiện đang bị ẩn."
    st = str(data.get("status") or "").upper()
    if st == "RESOLVED":
        return data, False, "Bài đăng đối ứng đã được đánh dấu hoàn tất."
    return (data, True, None) if st == "OPEN" else (data, False, "Bài đăng đối ứng đã tạm đóng.")


def get_matches_for_post_sync(
    db: FirestoreClient, *, post_id: str, caller_uid: str,
    include_dismissed: bool = False, refresh: bool = False, settings: Optional[Settings] = None,
) -> PostMatchesResponse:
    p_snap = db.collection("posts").document(post_id).get()
    if not getattr(p_snap, "exists", False):
        raise ApiHTTPException(status_code=404, detail="Không tìm thấy bài đăng.", code="POST_NOT_FOUND")
    p_data = p_snap.to_dict() or {}
    if p_data.get("authorId") != caller_uid:
        raise ApiHTTPException(status_code=403, detail="Chỉ chủ bài đăng mới có quyền xem gợi ý ghép cặp.", code="FORBIDDEN")

    snaps = _find_existing_pairs_for_post(db, post_id)
    if p_data.get("status") == "OPEN" and p_data.get("moderationStatus") == "VISIBLE" and (refresh or not snaps):
        sync_matches_for_post(db, post_id=post_id, post_data=p_data, vector=None, settings=settings or get_settings())
        snaps = _find_existing_pairs_for_post(db, post_id)

    items: List[MatchSuggestionItem] = []
    for snap in snaps:
        data = snap.to_dict() or {}
        if data.get("lostPostId") == post_id:
            my_role, other_role, cp_id = "lost", "found", str(data.get("foundPostId") or "")
        elif data.get("foundPostId") == post_id:
            my_role, other_role, cp_id = "found", "lost", str(data.get("lostPostId") or "")
        else:
            continue

        responses = dict(data.get("responses") or {})
        my_resp, other_resp = responses.get(my_role), responses.get(other_role)
        if data.get("status") == MatchStatus.STALE.value and my_resp != "CONFIRMED":
            continue
        if not include_dismissed and (my_resp == "DISMISSED" or (data.get("status") == MatchStatus.DISMISSED.value and my_resp != "CONFIRMED")):
            continue

        c_data, c_active, reason = _counterpart_status(db, cp_id)
        if (not c_active and my_resp != "CONFIRMED") or c_data is None:
            continue

        allow_contact = bool(c_data.get("allowContact"))
        email = str(c_data.get("contactEmail") or "").strip() if allow_contact else None
        area = normalize_area_id(c_data.get("areaId") if isinstance(c_data.get("areaId"), str) else None)
        bd = dict(data.get("breakdown") or {})
        try:
            m_status = MatchStatus(str(data.get("status") or "PENDING"))
        except ValueError:
            m_status = MatchStatus.PENDING

        items.append(MatchSuggestionItem(
            match_id=snap.id, pair_key=str(data.get("pairKey") or snap.id), post_id=post_id,
            status=m_status, my_response=str(my_resp) if my_resp else None,
            counterpart_response=str(other_resp) if other_resp else None,
            score=float(data.get("score") or 0.0),
            breakdown=MatchScoreBreakdown(
                semantic_score=float(bd.get("semanticScore") or 0.0),
                category_score=float(bd.get("categoryScore") or 0.0),
                area_score=float(bd.get("areaScore") or 0.0),
                time_score=float(bd.get("timeScore") or 0.0),
                rule_score=float(bd.get("ruleScore") or 0.0),
            ),
            counterpart=MatchCounterpartPost(
                post_id=cp_id, title=str(c_data.get("title") or "Bài đăng đối ứng"),
                type=str(c_data.get("type") or "FOUND"), status=str(c_data.get("status") or "OPEN"),
                category_id=str(c_data.get("categoryId") or ""), area_id=area.value if area else "",
                location=str(c_data.get("location") or ""),
                created_at=_to_utc(c_data.get("createdAt")) or datetime.now(tz=timezone.utc),
                image_url=c_data.get("imageUrl") if isinstance(c_data.get("imageUrl"), str) else None,
                author_name=str(c_data.get("authorName") or ""),
                allow_contact=allow_contact, contact_email=email or None,
            ),
            counterpart_active=c_active, counterpart_unavailable_reason=reason,
            updated_at=_to_utc(data.get("updatedAt")) or datetime.now(tz=timezone.utc),
        ))

    items.sort(key=lambda it: (0 if it.my_response == "CONFIRMED" else 1, -it.score, it.match_id))
    return PostMatchesResponse(post_id=post_id, items=items)


def submit_match_feedback_sync(
    db: FirestoreClient, *, match_id: str, post_id: str, action: MatchFeedbackAction, caller_uid: str,
) -> MatchFeedbackResponse:
    match_ref = db.collection("match_suggestions").document(match_id)
    now = datetime.now(tz=timezone.utc)

    @_fs.transactional
    def _txn(txn: _fs.Transaction) -> MatchFeedbackResponse:
        m_snap = match_ref.get(transaction=txn)
        if not getattr(m_snap, "exists", False):
            raise ApiHTTPException(status_code=404, detail="Không tìm thấy gợi ý ghép cặp.", code="MATCH_NOT_FOUND")
        m_data = m_snap.to_dict() or {}
        lost_id, found_id = str(m_data.get("lostPostId") or ""), str(m_data.get("foundPostId") or "")
        if post_id == lost_id:
            my_role, cp_id = "lost", found_id
        elif post_id == found_id:
            my_role, cp_id = "found", lost_id
        else:
            raise ApiHTTPException(status_code=400, detail="Bài đăng không thuộc cặp gợi ý này.", code="INVALID_MATCH_POST")

        own_snap = db.collection("posts").document(post_id).get(transaction=txn)
        if not getattr(own_snap, "exists", False):
            raise ApiHTTPException(status_code=404, detail="Không tìm thấy bài đăng.", code="POST_NOT_FOUND")
        own_data = own_snap.to_dict() or {}
        if own_data.get("authorId") != caller_uid:
            raise ApiHTTPException(status_code=403, detail="Bạn không có quyền phản hồi gợi ý của bài đăng này.", code="FORBIDDEN")
        if action == MatchFeedbackAction.CONFIRM and (
            m_data.get("status") == MatchStatus.STALE.value
            or own_data.get("status") != "OPEN" or own_data.get("moderationStatus") != "VISIBLE"
        ):
            raise ApiHTTPException(status_code=409, detail="Gợi ý này không còn hiệu lực để xác nhận.", code="MATCH_STALE")

        cp_snap = db.collection("posts").document(cp_id).get(transaction=txn)
        cp_tomb = db.collection("post_tombstones").document(cp_id).get(transaction=txn)
        c_data = cp_snap.to_dict() if getattr(cp_snap, "exists", False) else None
        c_active = False
        if isinstance(c_data, dict) and not getattr(cp_tomb, "exists", False):
            c_author = str(c_data.get("authorId") or "").strip()
            acc = db.collection("account_states").document(c_author).get(transaction=txn) if c_author else None
            c_active = (
                acc is not None and parse_account_state_snapshot(acc, uid=c_author) == AccountStateStatus.ACTIVE
                and c_data.get("moderationStatus") == "VISIBLE" and c_data.get("status") == "OPEN"
            )
        if action == MatchFeedbackAction.CONFIRM and not c_active:
            txn.update(match_ref, {"status": MatchStatus.STALE.value, "updatedAt": now})
            raise ApiHTTPException(status_code=409, detail="Bài đăng đối ứng đã bị ẩn, đã đóng hoặc bị xóa trước khi bạn xác nhận.", code="COUNTERPART_UNAVAILABLE")

        responses = dict(m_data.get("responses") or {})
        my_resp = "CONFIRMED" if action == MatchFeedbackAction.CONFIRM else "DISMISSED"
        responses[my_role] = my_resp
        new_status = _derive_pair_status(responses)
        txn.update(match_ref, {"responses": responses, "status": new_status, "updatedAt": now})

        allow_contact = bool(isinstance(c_data, dict) and c_data.get("allowContact"))
        email = str(c_data.get("contactEmail") or "").strip() if (action == MatchFeedbackAction.CONFIRM and allow_contact and isinstance(c_data, dict)) else None
        return MatchFeedbackResponse(
            match_id=match_id, post_id=post_id, status=MatchStatus(new_status),
            my_response=my_resp, contact_email=email or None, allow_contact=allow_contact, updated_at=now,
        )

    return _txn(db.transaction())


async def get_matches_for_post(db: FirestoreClient, *, post_id: str, caller_uid: str, include_dismissed: bool = False, refresh: bool = False) -> PostMatchesResponse:
    return await asyncio.to_thread(get_matches_for_post_sync, db, post_id=post_id, caller_uid=caller_uid, include_dismissed=include_dismissed, refresh=refresh)


async def submit_match_feedback(db: FirestoreClient, *, match_id: str, post_id: str, action: MatchFeedbackAction, caller_uid: str) -> MatchFeedbackResponse:
    return await asyncio.to_thread(submit_match_feedback_sync, db, match_id=match_id, post_id=post_id, action=action, caller_uid=caller_uid)
