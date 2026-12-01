"""Kiểm thử cốt lõi tìm kiếm thông minh ST31: phân quyền, validate, lọc & phân trang."""
from __future__ import annotations

from datetime import datetime, timedelta, timezone
from typing import Any, Dict
import firebase_admin.auth as fb_auth
from fastapi.testclient import TestClient
import pytest

from app.main import create_app
from tests.conftest import FakeFirestoreClient

def _mock_tokens(monkeypatch: pytest.MonkeyPatch, token_map: Dict[str, Dict[str, Any]]) -> None:
    def _verify(token: str, check_revoked: bool = True) -> Dict[str, Any]:
        if token not in token_map:
            raise fb_auth.InvalidIdTokenError("invalid")
        return dict(token_map[token])
    monkeypatch.setattr(fb_auth, "verify_id_token", _verify)

def _post(author: str, ptype: str, title: str, desc: str, *, cat: str = "wallet", area: str = "canteen",
          status: str = "OPEN", mod: str = "VISIBLE", created_at: datetime) -> Dict[str, Any]:
    return {
        "title": title, "description": desc, "type": ptype, "status": status, "moderationStatus": mod,
        "categoryId": cat, "areaId": area, "location": "CS1", "timeMode": "UNKNOWN",
        "authorId": author, "authorName": "SV", "allowContact": True, "contactEmail": f"{author}@ut.edu.vn",
        "createdAt": created_at, "updatedAt": created_at, "version": 1,
    }

def test_st31_search_auth_and_validation(
    monkeypatch: pytest.MonkeyPatch, fake_db: FakeFirestoreClient, test_settings_env: None,
) -> None:
    _mock_tokens(monkeypatch, {
        "sv-tok": {"uid": "u-caller", "email": "sv@ut.edu.vn", "email_verified": True},
        "del-tok": {"uid": "u-del", "email": "del@ut.edu.vn", "email_verified": True},
    })
    fake_db.collection("account_states").document("u-del").set({"status": "DELETING"})
    client = TestClient(create_app())

    assert client.post("/api/v1/search", json={}).status_code == 401
    assert client.post("/api/v1/search", json={}, headers={"Authorization": "Bearer del-tok"}).status_code == 403
    assert client.post("/api/v1/search", json={"authorId": "hack"}, headers={"Authorization": "Bearer sv-tok"}).status_code == 422
    assert client.post("/api/v1/search", json={"pageSize": 99}, headers={"Authorization": "Bearer sv-tok"}).status_code == 422
    assert client.post("/api/v1/search", json={"cursor": "bad-cursor"}, headers={"Authorization": "Bearer sv-tok"}).status_code == 400

def test_st31_search_filtering_privacy_and_pagination(
    monkeypatch: pytest.MonkeyPatch, fake_db: FakeFirestoreClient, test_settings_env: None,
) -> None:
    _mock_tokens(monkeypatch, {"sv-tok": {"uid": "u-caller", "email": "sv@ut.edu.vn", "email_verified": True}})
    now = datetime(2026, 11, 20, 10, 0, 0, tzinfo=timezone.utc)
    fake_db.collection("posts").document("p-ok-1").set(_post("u1", "LOST", "Mất ví da nâu", "Rơi ví da tại căn tin", created_at=now))
    fake_db.collection("posts").document("p-ok-2").set(_post("u2", "LOST", "Ví da đen", "Mất ví da màu đen ở căn tin", created_at=now - timedelta(hours=1)))
    fake_db.collection("posts").document("p-ok-3").set(_post("u3", "LOST", "Ví da sinh viên", "Có thẻ ATM trong ví da", created_at=now - timedelta(hours=2)))
    fake_db.collection("posts").document("p-hidden").set(_post("u4", "LOST", "Ví da bị ẩn", "Nội dung ẩn", mod="HIDDEN", created_at=now))
    fake_db.collection("posts").document("p-closed").set(_post("u5", "LOST", "Ví da đã đóng", "Bài đóng", status="CLOSED", created_at=now))
    fake_db.collection("posts").document("p-tomb").set(_post("u6", "LOST", "Ví da đã xóa", "Tombstone", created_at=now))
    fake_db.collection("post_tombstones").document("p-tomb").set({"authorId": "u6", "deletedAt": now})
    fake_db.collection("posts").document("p-del").set(_post("u-del", "LOST", "Ví da tài khoản xóa", "Deleting", created_at=now))
    fake_db.collection("account_states").document("u-del").set({"status": "DELETING"})
    fake_db.collection("posts").document("p-other").set(_post("u7", "FOUND", "Nhặt tai nghe", "Tai nghe tòa B", cat="electronics", area="b", created_at=now))

    client = TestClient(create_app())
    headers = {"Authorization": "Bearer sv-tok"}

    # Trang 1: tìm không dấu + lọc đúng category/type + bảo mật không lộ authorId/contactEmail
    r1 = client.post("/api/v1/search", json={
        "query": "vi da", "type": "LOST", "categoryIds": ["wallet"], "pageSize": 2,
    }, headers=headers)
    assert r1.status_code == 200
    d1 = r1.json()
    assert len(d1["items"]) == 2 and d1["hasMore"] is True and d1["nextCursor"]
    for item in d1["items"]:
        assert "authorId" not in item and "contactEmail" not in item
        assert item["postId"] in ("p-ok-1", "p-ok-2")

    # Trang 2: phân trang tiếp theo với cursor
    r2 = client.post("/api/v1/search", json={
        "query": "vi da", "type": "LOST", "categoryIds": ["wallet"], "pageSize": 2, "cursor": d1["nextCursor"],
    }, headers=headers)
    assert r2.status_code == 200
    d2 = r2.json()
    assert [it["postId"] for it in d2["items"]] == ["p-ok-3"] and d2["hasMore"] is False
