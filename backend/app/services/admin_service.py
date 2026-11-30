"""Dịch vụ quản trị ADM-1: báo cáo, kiểm duyệt bài đăng và đối soát ảnh cũ ST37."""
from __future__ import annotations

import asyncio
from collections import Counter
from datetime import datetime, timezone
import hashlib
import logging
from typing import Any, Dict, List, Optional

import firebase_admin.auth as fb_auth
from google.cloud import firestore as _fs
from google.cloud.firestore import Client as FirestoreClient
from google.cloud.firestore_v1 import FieldFilter, Query

from app.core.errors import ApiHTTPException
from app.schemas.admin import (
    AdminCountItem, AdminLegacyMediaItem, AdminLegacyMediaListResponse, AdminLegacyMediaStatus,
    AdminModerationAction, AdminModerationResponse, AdminPostSummary, AdminPostsResponse,
    AdminReportItem, AdminReportResolution, AdminReportsResponse, AdminStatsResponse,
    AdminUserItem, AdminUsersResponse,
)
from app.schemas.post import EventChangeType, ModerationStatus, PersistedPostEvent, PostStatus, PostType
from app.schemas.taxonomy import AREA_LABELS, CATEGORY_LABELS
from app.services.matching_service import sync_matches_for_post
from app.services.vector_index_service import delete_post_embedding

logger = logging.getLogger(__name__)

def _to_utc(value: Any) -> datetime:
    if isinstance(value, datetime):
        return value.replace(tzinfo=timezone.utc) if value.tzinfo is None else value.astimezone(timezone.utc)
    return datetime.now(tz=timezone.utc)

def _enum_or(enum_cls: Any, raw: Any, default: Any) -> Any:
    try:
        return enum_cls(str(raw or default.value))
    except ValueError:
        return default

def _build_post_summary(db: FirestoreClient, post_id: str, post_data: Dict[str, Any]) -> AdminPostSummary:
    mod_snap = db.collection("post_moderations").document(post_id).get()
    note_snap = db.collection("admin_moderation_notes").document(post_id).get()
    mod_data = mod_snap.to_dict() if getattr(mod_snap, "exists", False) else {}
    note_data = note_snap.to_dict() if getattr(note_snap, "exists", False) else {}
    reason = (mod_data or {}).get("reason")
    note = (note_data or {}).get("note")
    return AdminPostSummary(
        post_id=post_id,
        title=str(post_data.get("title") or "Không có tiêu đề"),
        type=_enum_or(PostType, post_data.get("type"), PostType.LOST),
        status=_enum_or(PostStatus, post_data.get("status"), PostStatus.OPEN),
        moderation_status=_enum_or(ModerationStatus, post_data.get("moderationStatus"), ModerationStatus.VISIBLE),
        moderation_reason=str(reason) if isinstance(reason, str) and reason.strip() else None,
        internal_note=str(note) if isinstance(note, str) and note.strip() else None,
        author_id=str(post_data.get("authorId") or ""),
        author_name=str(post_data.get("authorName") or ""),
        category_id=str(post_data.get("categoryId") or ""),
        area_id=str(post_data.get("areaId") or ""),
        location=str(post_data.get("location") or ""),
        image_url=post_data.get("imageUrl") if isinstance(post_data.get("imageUrl"), str) else None,
        version=int(post_data.get("version") or 1),
        created_at=_to_utc(post_data.get("createdAt")),
        updated_at=_to_utc(post_data.get("updatedAt")) if post_data.get("updatedAt") else None,
    )

def list_admin_posts_sync(db: FirestoreClient, *, moderation_status: Optional[str] = None, limit: int = 50) -> AdminPostsResponse:
    snaps = list(db.collection("posts").order_by("createdAt", direction=Query.DESCENDING).limit(200).stream())
    items = [
        _build_post_summary(db, s.id, s.to_dict() or {})
        for s in snaps
        if not moderation_status or str((s.to_dict() or {}).get("moderationStatus") or "VISIBLE") == moderation_status
    ]
    items.sort(key=lambda it: it.created_at, reverse=True)
    return AdminPostsResponse(items=items[:limit])

def list_admin_reports_sync(db: FirestoreClient, *, status_filter: Optional[str] = None, limit: int = 50) -> AdminReportsResponse:
    items: List[AdminReportItem] = []
    for snap in db.collection("reports").order_by("createdAt", direction=Query.DESCENDING).limit(200).stream():
        data = snap.to_dict() or {}
        r_status = str(data.get("status") or "PENDING")
        if status_filter == "PENDING" and r_status != "PENDING":
            continue
        if status_filter == "RESOLVED" and r_status == "PENDING":
            continue
        if status_filter and status_filter not in ("ALL", "PENDING", "RESOLVED") and r_status != status_filter:
            continue

        post_id = str(data.get("postId") or "")
        p_snap = db.collection("posts").document(post_id).get() if post_id else None
        post_summary = _build_post_summary(db, post_id, p_snap.to_dict() or {}) if p_snap and getattr(p_snap, "exists", False) else None
        items.append(AdminReportItem(
            report_id=snap.id, post_id=post_id, reporter_uid=str(data.get("reporterUid") or ""),
            reason=str(data.get("reason") or "OTHER"),
            description=data.get("description") if isinstance(data.get("description"), str) else None,
            status=r_status,
            public_note=data.get("publicNote") if isinstance(data.get("publicNote"), str) else None,
            resolved_by=data.get("resolvedBy") if isinstance(data.get("resolvedBy"), str) else None,
            resolved_at=_to_utc(data.get("resolvedAt")) if data.get("resolvedAt") else None,
            created_at=_to_utc(data.get("createdAt")), post=post_summary,
        ))
    items.sort(key=lambda it: (0 if it.status == "PENDING" else 1, -it.created_at.timestamp(), it.report_id))
    return AdminReportsResponse(items=items[:limit])

def moderate_post_sync(
    db: FirestoreClient, *, post_id: str, action: AdminModerationAction,
    reason: Optional[str], internal_note: Optional[str], admin_uid: str, report_id: Optional[str] = None,
) -> AdminModerationResponse:
    now = datetime.now(tz=timezone.utc)
    clean_reason = reason.strip() if isinstance(reason, str) and reason.strip() else None
    if action == AdminModerationAction.HIDE and not clean_reason:
        raise ApiHTTPException(status_code=422, detail="Bắt buộc nhập lý do khi ẩn bài đăng.", code="REASON_REQUIRED")

    target_status = ModerationStatus.HIDDEN if action == AdminModerationAction.HIDE else ModerationStatus.VISIBLE
    post_ref = db.collection("posts").document(post_id)

    @_fs.transactional
    def _txn(txn: _fs.Transaction) -> tuple[int, str, Dict[str, Any]]:
        snap = post_ref.get(transaction=txn)
        if not getattr(snap, "exists", False):
            raise ApiHTTPException(status_code=404, detail="Không tìm thấy bài đăng.", code="POST_NOT_FOUND")
        post_data = snap.to_dict() or {}
        author_id = str(post_data.get("authorId") or "").strip()
        new_ver = int(post_data.get("version") or 1) + 1
        event_id = f"{post_id}_v{new_ver}"

        txn.update(post_ref, {"moderationStatus": target_status.value, "version": new_ver, "updatedAt": now})
        txn.set(db.collection("post_moderations").document(post_id), {
            "postId": post_id, "authorId": author_id, "moderationStatus": target_status.value,
            "reason": clean_reason if action == AdminModerationAction.HIDE else None, "updatedAt": now,
        })
        if isinstance(internal_note, str) and internal_note.strip():
            txn.set(db.collection("admin_moderation_notes").document(post_id), {
                "postId": post_id, "note": internal_note.strip(), "updatedBy": admin_uid, "updatedAt": now,
            })
        ev = PersistedPostEvent.build_initial(
            post_id=post_id, author_id=author_id or "unknown", post_version=new_ver,
            change_type=EventChangeType.MODERATION, created_at=now,
        ).model_dump(mode="json", by_alias=True)
        ev["createdAt"] = now
        txn.set(db.collection("post_events").document(event_id), ev)
        return new_ver, event_id, {**post_data, "moderationStatus": target_status.value, "version": new_ver, "updatedAt": now}

    new_ver, event_id, updated_post = _txn(db.transaction())

    # Cập nhật trạng thái các báo cáo liên quan
    rep_status = "RESOLVED_HIDDEN" if action == AdminModerationAction.HIDE else "RESOLVED_RESTORED"
    rep_update = {"status": rep_status, "publicNote": clean_reason, "resolvedBy": admin_uid, "resolvedAt": now}
    if report_id:
        r_ref = db.collection("reports").document(report_id)
        if getattr(r_ref.get(), "exists", False):
            r_ref.update(rep_update)
    elif action == AdminModerationAction.HIDE:
        for r_snap in db.collection("reports").where(filter=FieldFilter("postId", "==", post_id)).stream():
            if (r_snap.to_dict() or {}).get("status") == "PENDING":
                r_snap.reference.update(rep_update)

    # Đồng bộ ngay vector tìm kiếm & gợi ý ghép cặp
    try:
        if action == AdminModerationAction.HIDE:
            delete_post_embedding(db, post_id=post_id, min_version=new_ver)
        sync_matches_for_post(db, post_id=post_id, post_data=updated_post, vector=None, now=now)
    except Exception as exc:
        logger.warning("Đồng bộ AI sau kiểm duyệt lỗi cho post=%s: %s", post_id, exc)

    return AdminModerationResponse(
        post_id=post_id, moderation_status=target_status,
        reason=clean_reason if action == AdminModerationAction.HIDE else None,
        version=new_ver, event_id=event_id, updated_at=now,
    )

def resolve_report_sync(
    db: FirestoreClient, *, report_id: str, resolution: AdminReportResolution,
    reason: Optional[str], internal_note: Optional[str], admin_uid: str,
) -> AdminReportItem:
    r_ref = db.collection("reports").document(report_id)
    r_snap = r_ref.get()
    if not getattr(r_snap, "exists", False):
        raise ApiHTTPException(status_code=404, detail="Không tìm thấy báo cáo.", code="REPORT_NOT_FOUND")
    post_id = str((r_snap.to_dict() or {}).get("postId") or "")
    now = datetime.now(tz=timezone.utc)

    if resolution == AdminReportResolution.DISMISS:
        note = reason.strip() if isinstance(reason, str) and reason.strip() else "Không phát hiện vi phạm."
        r_ref.update({"status": "DISMISSED", "publicNote": note, "resolvedBy": admin_uid, "resolvedAt": now})
    else:
        act = AdminModerationAction.HIDE if resolution == AdminReportResolution.HIDE_POST else AdminModerationAction.RESTORE
        moderate_post_sync(db, post_id=post_id, action=act, reason=reason, internal_note=internal_note, admin_uid=admin_uid, report_id=report_id)

    fresh = r_ref.get().to_dict() or {}
    p_snap = db.collection("posts").document(post_id).get() if post_id else None
    post_summary = _build_post_summary(db, post_id, p_snap.to_dict() or {}) if p_snap and getattr(p_snap, "exists", False) else None
    return AdminReportItem(
        report_id=report_id, post_id=post_id, reporter_uid=str(fresh.get("reporterUid") or ""),
        reason=str(fresh.get("reason") or "OTHER"),
        description=fresh.get("description") if isinstance(fresh.get("description"), str) else None,
        status=str(fresh.get("status") or "PENDING"),
        public_note=fresh.get("publicNote") if isinstance(fresh.get("publicNote"), str) else None,
        resolved_by=fresh.get("resolvedBy") if isinstance(fresh.get("resolvedBy"), str) else None,
        resolved_at=_to_utc(fresh.get("resolvedAt")) if fresh.get("resolvedAt") else None,
        created_at=_to_utc(fresh.get("createdAt")), post=post_summary,
    )

def list_legacy_media_audits_sync(db: FirestoreClient, *, status_filter: Optional[str] = None) -> AdminLegacyMediaListResponse:
    existing = {snap.id: (snap.to_dict() or {}) for snap in db.collection("legacy_media_audits").stream()}
    for req_snap in db.collection("deletion_requests").stream():
        req_data = req_snap.to_dict() or {}
        uid = req_snap.id
        legacy_urls = ((req_data.get("steps") or {}).get("legacyMediaAudit") or {}).get("legacyUrls") or []
        recorded_at = _to_utc(req_data.get("updatedAt") or req_data.get("createdAt"))
        for entry in legacy_urls:
            if not isinstance(entry, dict):
                continue
            post_id, url = str(entry.get("postId") or ""), str(entry.get("url") or "").strip()
            if not url:
                continue
            audit_id = f"{uid}_{hashlib.sha256(f'{uid}:{post_id}:{url}'.encode()).hexdigest()[:16]}"
            if audit_id not in existing:
                doc = {
                    "auditId": audit_id, "uid": uid, "postId": post_id, "imageUrl": url,
                    "status": AdminLegacyMediaStatus.PENDING.value, "note": None, "reviewedBy": None, "updatedAt": recorded_at,
                }
                db.collection("legacy_media_audits").document(audit_id).set(doc)
                existing[audit_id] = doc

    items: List[AdminLegacyMediaItem] = []
    for audit_id, data in existing.items():
        st = _enum_or(AdminLegacyMediaStatus, data.get("status"), AdminLegacyMediaStatus.PENDING)
        if status_filter and status_filter != "ALL" and st.value != status_filter:
            continue
        items.append(AdminLegacyMediaItem(
            audit_id=audit_id, uid=str(data.get("uid") or ""), post_id=str(data.get("postId") or ""),
            image_url=str(data.get("imageUrl") or ""), status=st,
            note=data.get("note") if isinstance(data.get("note"), str) else None,
            reviewed_by=data.get("reviewedBy") if isinstance(data.get("reviewedBy"), str) else None,
            updated_at=_to_utc(data.get("updatedAt")),
        ))
    items.sort(key=lambda it: (0 if it.status == AdminLegacyMediaStatus.PENDING else 1, -it.updated_at.timestamp()))
    return AdminLegacyMediaListResponse(items=items)

def update_legacy_media_audit_sync(
    db: FirestoreClient, *, audit_id: str, status_val: AdminLegacyMediaStatus, note: Optional[str], admin_uid: str,
) -> AdminLegacyMediaItem:
    list_legacy_media_audits_sync(db)
    ref = db.collection("legacy_media_audits").document(audit_id)
    if not getattr(ref.get(), "exists", False):
        raise ApiHTTPException(status_code=404, detail="Không tìm thấy bản ghi đối soát ảnh cũ.", code="AUDIT_NOT_FOUND")
    now = datetime.now(tz=timezone.utc)
    clean_note = note.strip() if isinstance(note, str) and note.strip() else None
    ref.update({"status": status_val.value, "note": clean_note, "reviewedBy": admin_uid, "updatedAt": now})
    data = ref.get().to_dict() or {}
    return AdminLegacyMediaItem(
        audit_id=audit_id, uid=str(data.get("uid") or ""), post_id=str(data.get("postId") or ""),
        image_url=str(data.get("imageUrl") or ""), status=status_val, note=clean_note, reviewed_by=admin_uid, updated_at=now,
    )

async def list_admin_posts(db: FirestoreClient, *, moderation_status: Optional[str] = None, limit: int = 50) -> AdminPostsResponse:
    return await asyncio.to_thread(list_admin_posts_sync, db, moderation_status=moderation_status, limit=limit)

async def list_admin_reports(db: FirestoreClient, *, status_filter: Optional[str] = None, limit: int = 50) -> AdminReportsResponse:
    return await asyncio.to_thread(list_admin_reports_sync, db, status_filter=status_filter, limit=limit)

async def moderate_post(
    db: FirestoreClient, *, post_id: str, action: AdminModerationAction,
    reason: Optional[str], internal_note: Optional[str], admin_uid: str, report_id: Optional[str] = None,
) -> AdminModerationResponse:
    return await asyncio.to_thread(moderate_post_sync, db, post_id=post_id, action=action, reason=reason, internal_note=internal_note, admin_uid=admin_uid, report_id=report_id)

async def resolve_report(
    db: FirestoreClient, *, report_id: str, resolution: AdminReportResolution,
    reason: Optional[str], internal_note: Optional[str], admin_uid: str,
) -> AdminReportItem:
    return await asyncio.to_thread(resolve_report_sync, db, report_id=report_id, resolution=resolution, reason=reason, internal_note=internal_note, admin_uid=admin_uid)

async def list_legacy_media_audits(db: FirestoreClient, *, status_filter: Optional[str] = None) -> AdminLegacyMediaListResponse:
    return await asyncio.to_thread(list_legacy_media_audits_sync, db, status_filter=status_filter)

async def update_legacy_media_audit(
    db: FirestoreClient, *, audit_id: str, status_val: AdminLegacyMediaStatus, note: Optional[str], admin_uid: str,
) -> AdminLegacyMediaItem:
    return await asyncio.to_thread(update_legacy_media_audit_sync, db, audit_id=audit_id, status_val=status_val, note=note, admin_uid=admin_uid)

def _safe_list_auth_users(max_results: int = 200) -> Optional[List[Any]]:
    try:
        return list(fb_auth.list_users(max_results=max_results).iterate_all())[:max_results]
    except Exception:
        return None

def _build_user_item(
    uid: str, auth_user: Any, state_map: Dict[str, str], post_counts: Dict[str, List[int]],
) -> AdminUserItem:
    claims = (getattr(auth_user, "custom_claims", None) or {}) if auth_user else {}
    ts_ms = getattr(getattr(auth_user, "user_metadata", None), "creation_timestamp", None) if auth_user else None
    created = datetime.fromtimestamp(ts_ms / 1000, tz=timezone.utc) if isinstance(ts_ms, (int, float)) and ts_ms > 0 else None
    counts = post_counts.get(uid, [0, 0])
    return AdminUserItem(
        uid=uid,
        email=str(getattr(auth_user, "email", "") or "") if auth_user else "",
        display_name=str(getattr(auth_user, "display_name", "") or "") if auth_user else "",
        email_verified=bool(getattr(auth_user, "email_verified", False)) if auth_user else False,
        disabled=bool(getattr(auth_user, "disabled", False)) if auth_user else False,
        is_admin=bool(claims.get("admin") is True),
        account_state=state_map.get(uid, "ACTIVE"),
        post_count=counts[0],
        hidden_post_count=counts[1],
        created_at=created,
    )

def list_admin_users_sync(db: FirestoreClient, *, status_filter: Optional[str] = None, limit: int = 100) -> AdminUsersResponse:
    state_map = {s.id: str((s.to_dict() or {}).get("status") or "ACTIVE") for s in db.collection("account_states").stream()}
    post_counts: Dict[str, List[int]] = {}
    for p_snap in db.collection("posts").stream():
        d = p_snap.to_dict() or {}
        aid = str(d.get("authorId") or "").strip()
        if not aid:
            continue
        row = post_counts.setdefault(aid, [0, 0])
        row[0] += 1
        if d.get("moderationStatus") == "HIDDEN":
            row[1] += 1

    auth_users = _safe_list_auth_users(max_results=max(1, min(limit, 200)))
    if auth_users is not None:
        items = [_build_user_item(u.uid, u, state_map, post_counts) for u in auth_users]
    else:
        uids = sorted(set(state_map.keys()) | set(post_counts.keys()))
        items = [_build_user_item(uid, None, state_map, post_counts) for uid in uids[:limit]]

    if status_filter == "DISABLED":
        items = [it for it in items if it.disabled]
    elif status_filter == "DELETING":
        items = [it for it in items if it.account_state in ("DELETING", "DELETED")]
    elif status_filter == "ACTIVE":
        items = [it for it in items if not it.disabled and it.account_state == "ACTIVE"]

    items.sort(key=lambda it: (0 if it.disabled else 1, -it.post_count, it.email or it.uid))
    return AdminUsersResponse(items=items[:limit])

def update_admin_user_status_sync(
    db: FirestoreClient, *, target_uid: str, disabled: bool, reason: Optional[str], admin_uid: str,
) -> AdminUserItem:
    if target_uid == admin_uid and disabled:
        raise ApiHTTPException(status_code=400, detail="Không thể tự khóa tài khoản quản trị đang đăng nhập.", code="CANNOT_DISABLE_SELF")
    try:
        user = fb_auth.update_user(target_uid, disabled=disabled)
        if disabled:
            fb_auth.revoke_refresh_tokens(target_uid)
    except fb_auth.UserNotFoundError as exc:
        raise ApiHTTPException(status_code=404, detail="Không tìm thấy tài khoản sinh viên.", code="USER_NOT_FOUND") from exc

    state_snap = db.collection("account_states").document(target_uid).get()
    acc_state = str((state_snap.to_dict() or {}).get("status") or "ACTIVE") if getattr(state_snap, "exists", False) else "ACTIVE"
    p_snaps = list(db.collection("posts").where(filter=FieldFilter("authorId", "==", target_uid)).stream())
    hidden_cnt = sum(1 for s in p_snaps if (s.to_dict() or {}).get("moderationStatus") == "HIDDEN")
    return _build_user_item(target_uid, user, {target_uid: acc_state}, {target_uid: [len(p_snaps), hidden_cnt]})

def get_admin_stats_sync(db: FirestoreClient) -> AdminStatsResponse:
    total_posts = lost_posts = found_posts = open_posts = resolved_posts = hidden_posts = 0
    area_counts: Counter[str] = Counter()
    cat_counts: Counter[str] = Counter()
    day_counts: Counter[str] = Counter()
    for snap in db.collection("posts").stream():
        d = snap.to_dict() or {}
        total_posts += 1
        if d.get("type") == "LOST":
            lost_posts += 1
        elif d.get("type") == "FOUND":
            found_posts += 1
        if d.get("status") == "OPEN":
            open_posts += 1
        elif d.get("status") == "RESOLVED":
            resolved_posts += 1
        if d.get("moderationStatus") == "HIDDEN":
            hidden_posts += 1
        if d.get("areaId"):
            area_counts[str(d["areaId"])] += 1
        if d.get("categoryId"):
            cat_counts[str(d["categoryId"])] += 1
        if isinstance(d.get("createdAt"), datetime):
            day_counts[_to_utc(d["createdAt"]).strftime("%Y-%m-%d")] += 1

    total_matches = confirmed_matches = pending_matches = 0
    for snap in db.collection("match_suggestions").stream():
        st = (snap.to_dict() or {}).get("status")
        total_matches += 1
        if st == "CONFIRMED":
            confirmed_matches += 1
        elif st == "PENDING":
            pending_matches += 1

    total_reports = pending_reports = 0
    for snap in db.collection("reports").stream():
        total_reports += 1
        if str((snap.to_dict() or {}).get("status") or "PENDING") == "PENDING":
            pending_reports += 1

    deleting_users = sum(
        1 for s in db.collection("account_states").stream()
        if str((s.to_dict() or {}).get("status") or "") in ("DELETING", "DELETED")
    )
    auth_users = _safe_list_auth_users(max_results=500)
    total_users = len(auth_users) if auth_users is not None else len(list(db.collection("account_states").stream()))
    disabled_users = sum(1 for u in (auth_users or []) if getattr(u, "disabled", False))

    pending_legacy = list_legacy_media_audits_sync(db, status_filter="PENDING").items
    pending_jobs = failed_jobs = 0
    for snap in db.collection("post_events").stream():
        sj = (snap.to_dict() or {}).get("searchJob") or {}
        if sj.get("status") == "PENDING":
            pending_jobs += 1
        elif sj.get("status") == "FAILED":
            failed_jobs += 1

    top_areas = [AdminCountItem(key=k, label=AREA_LABELS.get(k, k), count=v) for k, v in area_counts.most_common(6)]
    top_cats = [AdminCountItem(key=k, label=CATEGORY_LABELS.get(k, k), count=v) for k, v in cat_counts.most_common(6)]
    posts_by_day = [
        AdminCountItem(key=k, label=f"{k[8:10]}/{k[5:7]}", count=day_counts[k])
        for k in sorted(day_counts.keys())[-7:]
    ]
    return AdminStatsResponse(
        total_posts=total_posts, lost_posts=lost_posts, found_posts=found_posts,
        open_posts=open_posts, resolved_posts=resolved_posts, hidden_posts=hidden_posts,
        resolved_rate=round(resolved_posts * 100.0 / total_posts, 1) if total_posts else 0.0,
        total_matches=total_matches, confirmed_matches=confirmed_matches, pending_matches=pending_matches,
        total_reports=total_reports, pending_reports=pending_reports,
        total_users=total_users, disabled_users=disabled_users, deleting_users=deleting_users,
        pending_legacy_media=len(pending_legacy), pending_search_jobs=pending_jobs, failed_search_jobs=failed_jobs,
        top_areas=top_areas, top_categories=top_cats, posts_by_day=posts_by_day,
    )

async def get_admin_stats(db: FirestoreClient) -> AdminStatsResponse:
    return await asyncio.to_thread(get_admin_stats_sync, db)

async def list_admin_users(db: FirestoreClient, *, status_filter: Optional[str] = None, limit: int = 100) -> AdminUsersResponse:
    return await asyncio.to_thread(list_admin_users_sync, db, status_filter=status_filter, limit=limit)

async def update_admin_user_status(
    db: FirestoreClient, *, target_uid: str, disabled: bool, reason: Optional[str], admin_uid: str,
) -> AdminUserItem:
    return await asyncio.to_thread(update_admin_user_status_sync, db, target_uid=target_uid, disabled=disabled, reason=reason, admin_uid=admin_uid)
