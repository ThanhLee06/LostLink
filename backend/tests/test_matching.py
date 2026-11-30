"""Kiểm thử ST43-ST46: luật nghiệp vụ, chống trùng, phản hồi và đánh giá độ chính xác."""
from __future__ import annotations

from datetime import datetime, timedelta, timezone
from typing import Any, Dict
from fastapi.testclient import TestClient
import pytest

from app.core import auth as auth_mod
from app.main import create_app
from app.schemas.post import EventChangeType, PersistedPostEvent
from app.services.matching_eval import evaluate_matching_corpus
from app.services.matching_service import (
    MAX_SUGGESTIONS_PER_POST, build_match_pair_key, evaluate_business_rules, sync_matches_for_post,
)
from app.worker.runner import drain_until_idle
from tests.conftest import FakeFirestoreClient


def _mock_tokens(monkeypatch: pytest.MonkeyPatch, token_map: Dict[str, Dict[str, Any]]) -> None:
    def _verify(token: str, check_revoked: bool = True) -> Dict[str, Any]:
        if token not in token_map:
            raise auth_mod.fb_auth.InvalidIdTokenError("invalid")
        return dict(token_map[token])
    monkeypatch.setattr(auth_mod.fb_auth, "verify_id_token", _verify)


def _post(author_id: str, ptype: str, title: str, desc: str, *, cat: str = "wallet", area: str = "canteen",
          status: str = "OPEN", mod: str = "VISIBLE", allow: bool = False, email: str = "",
          created_at: datetime | None = None) -> Dict[str, Any]:
    ts = created_at or datetime(2026, 11, 20, 10, 0, 0, tzinfo=timezone.utc)
    return {
        "title": title, "description": desc, "type": ptype, "status": status, "moderationStatus": mod,
        "categoryId": cat, "areaId": area, "location": "Căn tin CS1", "timeMode": "UNKNOWN",
        "authorId": author_id, "authorName": f"User {author_id}", "allowContact": allow, "contactEmail": email,
        "createdAt": ts, "updatedAt": ts, "version": 1,
    }


def test_st43_business_rules_reject_invalid_pairs() -> None:
    now = datetime(2026, 11, 20, 10, 0, 0, tzinfo=timezone.utc)
    lost = _post("u1", "LOST", "Mất ví da", "Ví da màu nâu ở căn tin", created_at=now)
    found = _post("u2", "FOUND", "Nhặt ví da", "Ví da nâu căn tin", created_at=now)
    assert evaluate_business_rules(lost, found) is not None
    assert evaluate_business_rules(lost, dict(found, authorId="u1")) is None
    assert evaluate_business_rules(lost, dict(found, type="LOST")) is None
    assert evaluate_business_rules(lost, dict(found, status="RESOLVED")) is None
    assert evaluate_business_rules(lost, dict(found, moderationStatus="HIDDEN")) is None
    assert evaluate_business_rules(lost, dict(found, createdAt=now - timedelta(days=20))) is None
    assert evaluate_business_rules(dict(lost, areaId="campus_2"), dict(found, areaId="campus_3")) is None


@pytest.mark.asyncio
async def test_st43_st44_worker_sync_deduplicates_and_caps_top_k(fake_db: FakeFirestoreClient, test_settings_env: None) -> None:
    now = datetime(2026, 11, 20, 10, 0, 0, tzinfo=timezone.utc)
    fake_db.collection("posts").document("lost-main").set(
        _post("u-lost", "LOST", "Mất ví da màu nâu có thẻ ATM", "Rơi ví da nâu tại căn tin cơ sở 1", created_at=now)
    )
    for i in range(MAX_SUGGESTIONS_PER_POST + 3):
        fake_db.collection("posts").document(f"found-{i}").set(
            _post(f"u-f-{i}", "FOUND", f"Nhặt được ví da nâu có thẻ ATM #{i}", "Ví da màu nâu gần căn tin cơ sở 1", created_at=now - timedelta(hours=i + 1))
        )
    ev = PersistedPostEvent.build_initial(
        post_id="lost-main", author_id="u-lost", post_version=1, change_type=EventChangeType.CREATE, created_at=now,
    ).model_dump(mode="json", by_alias=True)
    ev["createdAt"] = now
    fake_db.collection("post_events").document("lost-main_v1").set(ev)

    await drain_until_idle(fake_db, max_batches=10)
    first_ids = {d.id for d in fake_db.collection("match_suggestions").stream()}
    assert len(first_ids) == MAX_SUGGESTIONS_PER_POST

    sync_matches_for_post(fake_db, post_id="lost-main", post_data=fake_db.collection("posts").document("lost-main").get().to_dict(), vector=None, now=now)
    assert {d.id for d in fake_db.collection("match_suggestions").stream()} == first_ids


def test_st44_st45_api_owner_access_dismiss_confirm_privacy_and_race(
    monkeypatch: pytest.MonkeyPatch, fake_db: FakeFirestoreClient, test_settings_env: None,
) -> None:
    _mock_tokens(monkeypatch, {
        "tok-lost": {"uid": "u-lost", "email": "lost@ut.edu.vn", "email_verified": True},
        "tok-other": {"uid": "u-other", "email": "other@ut.edu.vn", "email_verified": True},
    })
    now = datetime(2026, 11, 20, 10, 0, 0, tzinfo=timezone.utc)
    fake_db.collection("posts").document("lost-1").set(_post("u-lost", "LOST", "Mất ví da nâu có thẻ sinh viên", "Rơi ví da nâu tại căn tin cơ sở 1", created_at=now))
    fake_db.collection("posts").document("found-1").set(_post("u-found", "FOUND", "Nhặt được ví da màu nâu ở căn tin", "Bên trong ví da nâu có thẻ sinh viên", allow=True, email="found@ut.edu.vn", created_at=now - timedelta(hours=1)))
    fake_db.collection("posts").document("found-2").set(_post("u-found", "FOUND", "Nhặt được ví da nâu không công khai email", "Ví da nâu ở căn tin", allow=False, email="secret@ut.edu.vn", created_at=now - timedelta(hours=2)))

    client = TestClient(create_app())
    assert client.get("/api/v1/posts/lost-1/matches", headers={"Authorization": "Bearer tok-other"}).status_code == 403

    r_list = client.get("/api/v1/posts/lost-1/matches", headers={"Authorization": "Bearer tok-lost"})
    assert r_list.status_code == 200
    by_cp = {it["counterpart"]["postId"]: it for it in r_list.json()["items"]}
    assert len(by_cp) == 2 and by_cp["found-2"]["counterpart"]["contactEmail"] is None

    # Dismiss found-2 -> không hiện lại sau khi worker đồng bộ lại
    r_dis = client.post(f"/api/v1/matches/{by_cp['found-2']['matchId']}/feedback", json={"postId": "lost-1", "action": "DISMISS"}, headers={"Authorization": "Bearer tok-lost"})
    assert r_dis.status_code == 200 and r_dis.json()["status"] == "DISMISSED"
    sync_matches_for_post(fake_db, post_id="lost-1", post_data=fake_db.collection("posts").document("lost-1").get().to_dict(), vector=None, now=now)
    assert [it["counterpart"]["postId"] for it in client.get("/api/v1/posts/lost-1/matches", headers={"Authorization": "Bearer tok-lost"}).json()["items"]] == ["found-1"]

    # Confirm found-1 -> trả email khi allowContact=True
    m1_id = by_cp["found-1"]["matchId"]
    r_conf = client.post(f"/api/v1/matches/{m1_id}/feedback", json={"postId": "lost-1", "action": "CONFIRM"}, headers={"Authorization": "Bearer tok-lost"})
    assert r_conf.status_code == 200 and r_conf.json()["contactEmail"] == "found@ut.edu.vn"

    # Race condition: bài đối ứng bị ẩn ngay trước lúc xác nhận -> 409
    fake_db.collection("posts").document("found-1").update({"moderationStatus": "HIDDEN"})
    fake_db.collection("match_suggestions").document(build_match_pair_key("lost-1", "found-1")).update({"responses": {}, "status": "PENDING"})
    r_race = client.post(f"/api/v1/matches/{m1_id}/feedback", json={"postId": "lost-1", "action": "CONFIRM"}, headers={"Authorization": "Bearer tok-lost"})
    assert r_race.status_code == 409 and r_race.json()["code"] == "COUNTERPART_UNAVAILABLE"


def test_st46_evaluation_corpus_quality_and_edit_withdrawal(fake_db: FakeFirestoreClient, test_settings_env: None) -> None:
    res = evaluate_matching_corpus(fake_db)
    assert res.precision >= 0.85 and res.recall >= 0.85
    assert res.true_positives == 5 and res.false_positives == 0

    fake_db.collection("posts").document("m-lost-wallet").update({"status": "RESOLVED", "version": 2})
    sync_matches_for_post(fake_db, post_id="m-lost-wallet", post_data=fake_db.collection("posts").document("m-lost-wallet").get().to_dict(), vector=None)
    assert fake_db.collection("match_suggestions").document(build_match_pair_key("m-lost-wallet", "m-found-wallet")).get().to_dict()["status"] == "STALE"

    # Sửa mô tả/danh mục khác hẳn -> rút gợi ý cũ và không hiện/không cho CONFIRM
    fake_db.collection("posts").document("m-lost-card").update({"title": "Mất chìa khóa xe Honda", "description": "Rơi chìa khóa ở bãi xe", "categoryId": "keys", "areaId": "parking", "version": 2})
    sync_matches_for_post(fake_db, post_id="m-lost-card", post_data=fake_db.collection("posts").document("m-lost-card").get().to_dict(), vector=None)
    stale_card_id = build_match_pair_key("m-lost-card", "m-found-card")
    assert fake_db.collection("match_suggestions").document(stale_card_id).get().to_dict()["status"] == "STALE"
    from app.services.matching_service import get_matches_for_post_sync, submit_match_feedback_sync
    from app.schemas.matching import MatchFeedbackAction
    from app.core.errors import ApiHTTPException
    assert all(it.match_id != stale_card_id for it in get_matches_for_post_sync(fake_db, post_id="m-lost-card", caller_uid="u-l2").items)
    with pytest.raises(ApiHTTPException) as exc_info:
        submit_match_feedback_sync(fake_db, match_id=stale_card_id, post_id="m-lost-card", action=MatchFeedbackAction.CONFIRM, caller_uid="u-l2")
    assert exc_info.value.status_code == 409

    # Ẩn bài -> rút gợi ý
    fake_db.collection("posts").document("m-lost-bag").update({"moderationStatus": "HIDDEN", "version": 2})
    sync_matches_for_post(fake_db, post_id="m-lost-bag", post_data=fake_db.collection("posts").document("m-lost-bag").get().to_dict(), vector=None)
    assert fake_db.collection("match_suggestions").document(build_match_pair_key("m-lost-bag", "m-found-bag")).get().to_dict()["status"] == "STALE"
