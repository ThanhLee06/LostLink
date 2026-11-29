"""Kiểm thử API quản trị /api/v1/admin/* (ADM-1)."""
from __future__ import annotations

from datetime import datetime, timezone
from typing import Any, Dict
from fastapi.testclient import TestClient
import pytest

from app.core import auth as auth_mod
from app.main import create_app
from tests.conftest import FakeFirestoreClient

def _mock_tokens(monkeypatch: pytest.MonkeyPatch, token_map: Dict[str, Dict[str, Any]]) -> None:
    def _verify(token: str, check_revoked: bool = True) -> Dict[str, Any]:
        if token not in token_map:
            raise auth_mod.fb_auth.InvalidIdTokenError("invalid")
        return dict(token_map[token])
    monkeypatch.setattr(auth_mod.fb_auth, "verify_id_token", _verify)

def test_admin_rbac_rejects_missing_or_non_admin_tokens(
    monkeypatch: pytest.MonkeyPatch, fake_db: FakeFirestoreClient, test_settings_env: None,
) -> None:
    _mock_tokens(monkeypatch, {
        "student-tok": {"uid": "u-student", "email": "sv@ut.edu.vn", "email_verified": True},
        "admin-tok": {"uid": "u-admin", "email": "admin@ut.edu.vn", "email_verified": True, "admin": True},
    })
    client = TestClient(create_app())
    assert client.get("/api/v1/admin/posts").status_code == 401
    for path in ("/api/v1/admin/posts", "/api/v1/admin/reports", "/api/v1/admin/legacy-media"):
        r = client.get(path, headers={"Authorization": "Bearer student-tok"})
        assert r.status_code == 403 and r.json()["code"] == "ADMIN_REQUIRED"
    assert client.get("/api/v1/admin/posts", headers={"Authorization": "Bearer admin-tok"}).status_code == 200

def test_admin_moderate_hide_restore_reports_and_ai_sync(
    monkeypatch: pytest.MonkeyPatch, fake_db: FakeFirestoreClient, test_settings_env: None,
) -> None:
    _mock_tokens(monkeypatch, {"admin-tok": {"uid": "u-admin", "email": "admin@ut.edu.vn", "email_verified": True, "admin": True}})
    now = datetime(2026, 11, 20, 10, 0, 0, tzinfo=timezone.utc)
    fake_db.collection("posts").document("p-spam").set({
        "title": "Tin nghi spam", "description": "Nội dung quảng cáo không đúng", "type": "LOST", "status": "OPEN",
        "moderationStatus": "VISIBLE", "categoryId": "other", "areaId": "canteen", "authorId": "u-author",
        "authorName": "Author", "version": 1, "createdAt": now, "updatedAt": now,
    })
    fake_db.collection("post_embeddings").document("p-spam").set({"postId": "p-spam", "postVersion": 1, "vector": [0.1] * 768})
    fake_db.collection("reports").document("p-spam_u-rep").set({
        "postId": "p-spam", "reporterUid": "u-rep", "reason": "SPAM", "description": "Quảng cáo rác", "status": "PENDING", "createdAt": now,
    })

    client = TestClient(create_app())
    headers = {"Authorization": "Bearer admin-tok"}
    r_rep = client.get("/api/v1/admin/reports?status=PENDING", headers=headers)
    assert r_rep.status_code == 200 and r_rep.json()["items"][0]["post"]["title"] == "Tin nghi spam"

    # Ẩn bài thiếu lý do -> 422
    assert client.patch("/api/v1/admin/posts/p-spam/moderate", json={"action": "HIDE", "reason": "  "}, headers=headers).status_code == 422

    # Ẩn bài từ báo cáo -> đồng bộ post, post_moderations, notes, post_events và xóa embedding
    r_hide = client.patch("/api/v1/admin/reports/p-spam_u-rep", json={
        "resolution": "HIDE_POST", "reason": "Vi phạm nội quy: đăng nội dung quảng cáo.", "internalNote": "Đã kiểm tra.",
    }, headers=headers)
    assert r_hide.status_code == 200 and r_hide.json()["status"] == "RESOLVED_HIDDEN"
    assert fake_db.collection("posts").document("p-spam").get().to_dict()["moderationStatus"] == "HIDDEN"
    assert fake_db.collection("post_moderations").document("p-spam").get().to_dict()["reason"] == "Vi phạm nội quy: đăng nội dung quảng cáo."
    assert fake_db.collection("admin_moderation_notes").document("p-spam").get().to_dict()["note"] == "Đã kiểm tra."
    assert fake_db.collection("post_events").document("p-spam_v2").get().exists is True
    assert fake_db.collection("post_embeddings").document("p-spam").get().exists is False

    # Khôi phục hiển thị
    r_restore = client.patch("/api/v1/admin/posts/p-spam/moderate", json={"action": "RESTORE"}, headers=headers)
    assert r_restore.status_code == 200 and r_restore.json()["moderationStatus"] == "VISIBLE"

def test_admin_legacy_media_audit_list_and_mark(
    monkeypatch: pytest.MonkeyPatch, fake_db: FakeFirestoreClient, test_settings_env: None,
) -> None:
    _mock_tokens(monkeypatch, {"admin-tok": {"uid": "u-admin", "email": "admin@ut.edu.vn", "email_verified": True, "admin": True}})
    fake_db.collection("deletion_requests").document("u-del-1").set({
        "status": "COMPLETED", "updatedAt": datetime(2026, 11, 20, 10, 0, 0, tzinfo=timezone.utc),
        "steps": {"legacyMediaAudit": {"status": "DONE", "legacyUrls": [{"postId": "old-p1", "url": "https://res.cloudinary.com/demo/image/upload/v1/legacy1.jpg"}]}},
    })
    client = TestClient(create_app())
    headers = {"Authorization": "Bearer admin-tok"}
    items = client.get("/api/v1/admin/legacy-media", headers=headers).json()["items"]
    assert len(items) == 1 and items[0]["status"] == "PENDING"

    r_mark = client.patch(f"/api/v1/admin/legacy-media/{items[0]['auditId']}", json={"status": "DELETED", "note": "Đã xóa."}, headers=headers)
    assert r_mark.status_code == 200 and r_mark.json()["status"] == "DELETED" and r_mark.json()["reviewedBy"] == "u-admin"

def test_admin_stats_and_user_management(
    monkeypatch: pytest.MonkeyPatch, fake_db: FakeFirestoreClient, test_settings_env: None,
) -> None:
    from types import SimpleNamespace
    from app.services import admin_service as adm_svc

    _mock_tokens(monkeypatch, {"admin-tok": {"uid": "u-admin", "email": "admin@ut.edu.vn", "email_verified": True, "admin": True}})
    now = datetime(2026, 11, 20, 10, 0, 0, tzinfo=timezone.utc)
    fake_db.collection("posts").document("p1").set({
        "title": "Ví da", "type": "LOST", "status": "RESOLVED", "moderationStatus": "VISIBLE",
        "categoryId": "wallet", "areaId": "canteen", "authorId": "u-sv1", "createdAt": now, "version": 1,
    })
    fake_db.collection("match_suggestions").document("p1__p2").set({"status": "CONFIRMED"})

    fake_users = {
        "u-sv1": SimpleNamespace(uid="u-sv1", email="sv1@ut.edu.vn", display_name="SV 1", email_verified=True, disabled=False, custom_claims={}, user_metadata=None),
        "u-admin": SimpleNamespace(uid="u-admin", email="admin@ut.edu.vn", display_name="Admin", email_verified=True, disabled=False, custom_claims={"admin": True}, user_metadata=None),
    }
    monkeypatch.setattr(adm_svc.fb_auth, "list_users", lambda max_results=200: SimpleNamespace(iterate_all=lambda: list(fake_users.values())))

    def _update_user(uid: str, disabled: bool = False) -> Any:
        fake_users[uid].disabled = disabled
        return fake_users[uid]

    monkeypatch.setattr(adm_svc.fb_auth, "update_user", _update_user)
    monkeypatch.setattr(adm_svc.fb_auth, "revoke_refresh_tokens", lambda uid: None)

    client = TestClient(create_app())
    headers = {"Authorization": "Bearer admin-tok"}
    st = client.get("/api/v1/admin/stats", headers=headers).json()
    assert st["totalPosts"] == 1 and st["resolvedPosts"] == 1 and st["confirmedMatches"] == 1 and st["totalUsers"] == 2

    users = client.get("/api/v1/admin/users", headers=headers).json()["items"]
    assert len(users) == 2 and any(u["uid"] == "u-sv1" and u["postCount"] == 1 for u in users)

    assert client.patch("/api/v1/admin/users/u-admin/status", json={"disabled": True}, headers=headers).status_code == 400
    r_lock = client.patch("/api/v1/admin/users/u-sv1/status", json={"disabled": True, "reason": "Spam"}, headers=headers)
    assert r_lock.status_code == 200 and r_lock.json()["disabled"] is True
