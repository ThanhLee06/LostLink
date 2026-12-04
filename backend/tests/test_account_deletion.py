from __future__ import annotations

import time
from datetime import datetime, timedelta, timezone
from typing import Any, Dict, List

import firebase_admin.auth as fb_auth
import pytest
from fastapi.testclient import TestClient

from app.main import create_app
from app.schemas.media import MediaAssetStatus
from app.services import media_service
from app.services.admin_service import list_legacy_media_audits_sync
from app.worker.runner import drain_until_idle, recover_pending_on_boot, run_batch
from tests.conftest import FakeFirestoreClient

UID = "u-del"
EMAIL = "deleter@ut.edu.vn"


def _token(auth_age_seconds: float | None = 10, **overrides: Any) -> Dict[str, Any]:
    tok: Dict[str, Any] = {"uid": UID, "email": EMAIL, "email_verified": True}
    if auth_age_seconds is not None:
        tok["auth_time"] = int(time.time() - auth_age_seconds)
    tok.update(overrides)
    return tok


@pytest.fixture
def auth_setup(monkeypatch: pytest.MonkeyPatch) -> Dict[str, Any]:
    state: Dict[str, Any] = {"revoked": [], "revoke_error": None}
    tokens = {
        "fresh": _token(10),
        "stale": _token(3600),
        "no-auth-time": _token(None),
        "future": _token(-3600),
        "other": {"uid": "u-other", "email": "other@ut.edu.vn", "email_verified": True,
                  "auth_time": int(time.time())},
    }

    def _verify(token: str, check_revoked: bool = False) -> Dict[str, Any]:
        assert check_revoked is True
        if token not in tokens:
            raise fb_auth.InvalidIdTokenError("unknown test token")
        return dict(tokens[token])

    def _revoke(uid: str, app: Any = None) -> None:
        if state["revoke_error"] is not None:
            raise state["revoke_error"]
        state["revoked"].append(uid)

    monkeypatch.setattr(fb_auth, "verify_id_token", _verify)
    monkeypatch.setattr(fb_auth, "revoke_refresh_tokens", _revoke)
    return state


def _seed_post(db: FakeFirestoreClient, post_id: str, author: str, *, mod: str = "VISIBLE",
               version: int = 1) -> None:
    now = datetime.now(tz=timezone.utc)
    db.collection("posts").document(post_id).set(
        {"authorId": author, "moderationStatus": mod, "status": "OPEN", "version": version,
         "createdAt": now, "updatedAt": now, "title": "t", "mediaAssetIds": []}
    )


def _post(client: TestClient, token: str = "fresh", body: Dict[str, Any] | None = None):
    return client.post(
        "/api/v1/account/deletion",
        json={"confirm": True} if body is None else body,
        headers={"Authorization": f"Bearer {token}"},
    )


@pytest.mark.parametrize("token", ["stale", "no-auth-time", "future"])
def test_requires_recent_reauthentication(
    fake_db: FakeFirestoreClient, test_settings_env: None, auth_setup: Dict[str, Any], token: str
) -> None:
    client = TestClient(create_app())
    resp = _post(client, token)
    assert resp.status_code == 403
    assert resp.json()["code"] == "RECENT_AUTH_REQUIRED"
    assert fake_db.collection("account_states").document(UID).get().exists is False
    assert fake_db.collection("deletion_requests").document(UID).get().exists is False
    assert auth_setup["revoked"] == []


def test_requires_explicit_confirmation_and_auth(
    fake_db: FakeFirestoreClient, test_settings_env: None, auth_setup: Dict[str, Any]
) -> None:
    client = TestClient(create_app())
    assert client.post("/api/v1/account/deletion", json={"confirm": True}).status_code == 401
    resp = _post(client, body={"confirm": False})
    assert resp.status_code == 400
    assert resp.json()["code"] == "DELETION_NOT_CONFIRMED"
    assert _post(client, body={}).status_code == 422
    assert _post(client, body={"confirm": True, "uid": "victim"}).status_code == 422
    assert fake_db.collection("account_states").document(UID).get().exists is False


def test_locks_deleting_creates_job_hides_posts_and_revokes(
    fake_db: FakeFirestoreClient, test_settings_env: None, auth_setup: Dict[str, Any]
) -> None:
    _seed_post(fake_db, "p-open", UID, version=3)
    _seed_post(fake_db, "p-hidden", UID, mod="HIDDEN", version=2)
    _seed_post(fake_db, "p-foreign", "u-other")
    fake_db.collection("post_embeddings").document("p-open").set(
        {"moderationStatus": "VISIBLE", "status": "OPEN"}
    )

    client = TestClient(create_app())
    resp = _post(client, body={"confirm": True, "reason": "  graduated  "})
    assert resp.status_code == 202, resp.text
    body = resp.json()
    assert body["accountStatus"] == "DELETING"
    assert body["created"] is True
    assert body["deletionStatus"] == "QUEUED"
    assert body["steps"]["postsHidden"]["status"] == "DONE"
    assert body["steps"]["postsHidden"]["hiddenCount"] == 1
    assert body["steps"]["sessionsRevoked"]["status"] == "DONE"

    acct = fake_db.collection("account_states").document(UID).get().to_dict()
    assert acct["status"] == "DELETING"
    job = fake_db.collection("deletion_requests").document(UID).get().to_dict()
    assert job["requestId"] == body["requestId"]
    assert job["reason"] == "graduated"
    assert job["cleanupJob"]["status"] == "PENDING"
    assert job["emailHint"] == "de***@ut.edu.vn"
    assert auth_setup["revoked"] == [UID]

    p_open = fake_db.collection("posts").document("p-open").get().to_dict()
    assert p_open["moderationStatus"] == "HIDDEN"
    assert p_open["version"] == 4
    mod = fake_db.collection("post_moderations").document("p-open").get().to_dict()
    assert mod["reason"] == "ACCOUNT_DELETING" and mod["authorId"] == UID
    ev = fake_db.collection("post_events").document("p-open_v4").get().to_dict()
    assert ev["changeType"] == "MODERATION"
    assert ev["searchJob"]["status"] == "PENDING"
    assert ev["notifyJob"]["status"] == "SKIPPED"
    assert ev["mediaCleanupJob"]["status"] == "SKIPPED"
    emb = fake_db.collection("post_embeddings").document("p-open").get().to_dict()
    assert emb["moderationStatus"] == "HIDDEN"

    assert fake_db.collection("posts").document("p-hidden").get().to_dict()["version"] == 2
    assert fake_db.collection("post_moderations").document("p-hidden").get().exists is False
    assert fake_db.collection("posts").document("p-foreign").get().to_dict()["moderationStatus"] == "VISIBLE"

    assert client.get("/api/v1/session", headers={"Authorization": "Bearer fresh"}).json()["code"] == "ACCOUNT_INACTIVE"
    state = client.get("/api/v1/account/state", headers={"Authorization": "Bearer fresh"})
    assert state.status_code == 200 and state.json()["status"] == "DELETING"
    progress = client.get("/api/v1/account/deletion", headers={"Authorization": "Bearer fresh"})
    assert progress.status_code == 200 and progress.json()["status"] == "QUEUED"


def test_resubmission_is_idempotent(
    fake_db: FakeFirestoreClient, test_settings_env: None, auth_setup: Dict[str, Any]
) -> None:
    _seed_post(fake_db, "p1", UID)
    client = TestClient(create_app())
    first = _post(client)
    assert first.status_code == 202
    second = _post(client)
    assert second.status_code == 200
    assert second.json()["created"] is False
    assert second.json()["requestId"] == first.json()["requestId"]
    assert auth_setup["revoked"] == [UID]
    events: List[str] = [eid for eid, _ in fake_db._snapshot_collection("post_events")]
    assert events == ["p1_v2"]


def test_failed_step_keeps_lock_and_retry_resumes(
    fake_db: FakeFirestoreClient, test_settings_env: None, auth_setup: Dict[str, Any]
) -> None:
    _seed_post(fake_db, "p1", UID)
    auth_setup["revoke_error"] = RuntimeError("auth backend down")
    client = TestClient(create_app())

    failed = _post(client)
    assert failed.status_code == 503
    assert failed.json()["code"] == "DELETION_STEP_FAILED"
    assert "auth backend down" not in failed.text
    assert fake_db.collection("account_states").document(UID).get().to_dict()["status"] == "DELETING"
    job = fake_db.collection("deletion_requests").document(UID).get().to_dict()
    assert job["status"] == "LOCKING"
    assert job["steps"]["postsHidden"]["status"] == "DONE"
    assert job["steps"]["sessionsRevoked"]["status"] == "FAILED"

    auth_setup["revoke_error"] = None
    retry = _post(client)
    assert retry.status_code == 200
    assert retry.json()["deletionStatus"] == "QUEUED"
    assert retry.json()["steps"]["postsHidden"]["hiddenCount"] == 1
    assert auth_setup["revoked"] == [UID]


def test_deleted_account_conflict_and_user_not_found_revoke(
    fake_db: FakeFirestoreClient, test_settings_env: None, auth_setup: Dict[str, Any]
) -> None:
    client = TestClient(create_app())
    fake_db.collection("account_states").document(UID).set({"status": "DELETED"})
    resp = _post(client)
    assert resp.status_code == 409
    assert resp.json()["code"] == "ACCOUNT_ALREADY_DELETED"

    fake_db.collection("account_states").document(UID).set({"status": "ACTIVE"})
    auth_setup["revoke_error"] = fb_auth.UserNotFoundError("gone")
    ok = _post(client)
    assert ok.status_code == 202
    assert ok.json()["steps"]["sessionsRevoked"]["status"] == "DONE"


def test_other_user_cannot_affect_caller(
    fake_db: FakeFirestoreClient, test_settings_env: None, auth_setup: Dict[str, Any]
) -> None:
    _seed_post(fake_db, "p-mine", UID)
    client = TestClient(create_app())
    assert _post(client, "other").status_code == 202
    assert fake_db.collection("account_states").document(UID).get().exists is False
    assert fake_db.collection("posts").document("p-mine").get().to_dict()["moderationStatus"] == "VISIBLE"
    assert auth_setup["revoked"] == ["u-other"]


def _seed_queued_deletion_backlog(
    db: FakeFirestoreClient,
    uid: str = UID,
    *,
    post_count: int = 4,
    with_legacy_urls: bool = True,
) -> None:
    now = datetime.now(tz=timezone.utc)
    db.collection("account_states").document(uid).set(
        {"status": "DELETING", "deletionRequestedAt": now, "updatedAt": now}
    )
    db.collection("deletion_requests").document(uid).set(
        {
            "uid": uid,
            "requestId": "req-backlog-1",
            "status": "QUEUED",
            "emailHint": "de***@ut.edu.vn",
            "reason": "test cleanup",
            "steps": {
                "postsHidden": {"status": "DONE", "hiddenCount": post_count, "completedAt": now, "lastError": None},
                "sessionsRevoked": {"status": "DONE", "completedAt": now, "lastError": None},
            },
            "cleanupJob": {
                "status": "PENDING",
                "attempts": 0,
                "claimToken": None,
                "lockOwner": None,
                "lockExpiresAt": None,
                "nextRetryAt": None,
                "lastError": None,
            },
            "createdAt": now,
            "updatedAt": now,
        }
    )
    db.collection("users").document(uid).set({"uid": uid, "email": EMAIL, "displayName": "Tester"})
    db.collection(f"users/{uid}/fcmTokens").document("inst-1").set({"token": "tok-1"})
    db.collection(f"users/{uid}/savedPosts").document("p-other").set({"postId": "p-other"})
    db.collection(f"users/{uid}/notifications").document("n1").set({"title": "hi"})
    for idx in range(post_count):
        pid = f"p-hidden-{idx}"
        doc = {
            "authorId": uid,
            "moderationStatus": "HIDDEN",
            "status": "OPEN",
            "version": 2,
            "createdAt": now,
            "updatedAt": now,
            "title": f"Tin {idx}",
            "mediaAssetIds": [],
        }
        if with_legacy_urls and idx == 0:
            doc["imageUrl"] = "https://res.cloudinary.com/dsu1wq6r/image/upload/v1/legacy0.jpg"
        db.collection("posts").document(pid).set(doc)
        db.collection("post_embeddings").document(pid).set({"moderationStatus": "HIDDEN", "status": "OPEN"})
        db.collection("post_moderations").document(pid).set({"postId": pid, "reason": "ACCOUNT_DELETING"})
        db.collection("match_suggestions").document(f"{pid}_other").set(
            {"lostPostId": pid, "foundPostId": "other-post", "status": "PENDING"}
        )


@pytest.mark.asyncio
async def test_boot_recovery_processes_queued_deletion_backlog_after_restart(
    fake_db: FakeFirestoreClient, test_settings_env: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    _seed_queued_deletion_backlog(fake_db, UID, post_count=4, with_legacy_urls=True)
    monkeypatch.setenv("CLOUDINARY_API_KEY", "")
    monkeypatch.setenv("CLOUDINARY_API_SECRET", "")
    deleted_auth: List[str] = []
    monkeypatch.setattr(fb_auth, "delete_user", lambda uid: deleted_auth.append(uid))

    processed = await recover_pending_on_boot(fake_db)
    assert processed == 1
    assert deleted_auth == [UID]

    req = fake_db.collection("deletion_requests").document(UID).get().to_dict()
    assert req is not None
    assert req["status"] == "COMPLETED"
    assert req["cleanupJob"]["status"] == "DONE"
    assert req["steps"]["postsHidden"]["hiddenCount"] == 4
    assert req["steps"]["postsPurged"]["status"] == "DONE"
    assert req["steps"]["postsPurged"]["deletedCount"] == 4
    assert req["steps"]["mediaCleaned"]["status"] == "DONE"
    assert req["steps"]["userDataPurged"]["status"] == "DONE"
    assert req["steps"]["authDeleted"]["status"] == "DONE"

    audits = list_legacy_media_audits_sync(fake_db)
    assert len(audits.items) == 1
    assert audits.items[0].uid == UID
    assert audits.items[0].post_id == "p-hidden-0"

    acct = fake_db.collection("account_states").document(UID).get().to_dict()
    assert acct is not None and acct["status"] == "DELETED"

    for idx in range(4):
        pid = f"p-hidden-{idx}"
        assert fake_db.collection("posts").document(pid).get().exists is False
        assert fake_db.collection("post_embeddings").document(pid).get().exists is False
        assert fake_db.collection("post_moderations").document(pid).get().exists is False
        assert fake_db.collection("post_tombstones").document(pid).get().exists is True
        ms = fake_db.collection("match_suggestions").document(f"{pid}_other").get().to_dict()
        assert ms is not None and ms["status"] == "STALE"

    assert fake_db.collection("users").document(UID).get().exists is False
    assert fake_db.collection(f"users/{UID}/fcmTokens").document("inst-1").get().exists is False
    assert fake_db.collection(f"users/{UID}/savedPosts").document("p-other").get().exists is False
    assert fake_db.collection(f"users/{UID}/notifications").document("n1").get().exists is False


def test_initiate_deletion_wakes_worker_loop_when_queued(
    fake_db: FakeFirestoreClient, test_settings_env: None, auth_setup: Dict[str, Any]
) -> None:
    wakes: List[str] = []

    class _DummyLoop:
        def wake(self) -> None:
            wakes.append("wake")

    app = create_app()
    app.state.worker_loop = _DummyLoop()
    client = TestClient(app)
    resp = _post(client)
    assert resp.status_code == 202
    assert resp.json()["deletionStatus"] == "QUEUED"
    assert wakes == ["wake"]


@pytest.mark.asyncio
async def test_tracked_media_asset_defers_cleanup_job_allows_email_reregister_and_finalizes_after_media_deleted(
    fake_db: FakeFirestoreClient, test_settings_env: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    _seed_queued_deletion_backlog(fake_db, UID, post_count=1, with_legacy_urls=True)
    fake_db.collection("media_assets").document("asset-1").set(
        {
            "assetId": "asset-1",
            "ownerUid": UID,
            "postId": "p-hidden-0",
            "cloudinaryPublicId": "lostlink/u-del/asset-1",
            "secureUrl": "https://res.cloudinary.com/dsu1wq6r/image/upload/v1/tracked.jpg",
            "status": MediaAssetStatus.READY.value,
            "cleanupPending": False,
        }
    )
    monkeypatch.setenv("CLOUDINARY_API_KEY", "")
    monkeypatch.setenv("CLOUDINARY_API_SECRET", "")
    deleted_auth: List[str] = []
    monkeypatch.setattr(fb_auth, "delete_user", lambda uid: deleted_auth.append(uid))

    first = await run_batch(fake_db)
    assert first == 1
    assert deleted_auth == [UID]

    asset_mid = fake_db.collection("media_assets").document("asset-1").get().to_dict()
    assert asset_mid is not None
    assert asset_mid["status"] == "DELETING"
    assert asset_mid["cleanupPending"] is True
    assert asset_mid["cleanupReason"] == "ACCOUNT_DELETED"
    assert asset_mid["deletionRequestUid"] == UID
    assert asset_mid["cloudinaryPublicId"] == "lostlink/u-del/asset-1"
    assert asset_mid["secureUrl"] == "https://res.cloudinary.com/dsu1wq6r/image/upload/v1/tracked.jpg"
    assert asset_mid["nextCleanupAt"] is not None

    req_mid = fake_db.collection("deletion_requests").document(UID).get().to_dict()
    assert req_mid is not None
    assert req_mid["status"] == "CLEANING"
    assert req_mid["cleanupJob"]["status"] == "PENDING"
    assert req_mid["cleanupJob"]["attempts"] == 0
    assert req_mid["cleanupJob"]["nextRetryAt"] is not None
    assert req_mid["steps"]["mediaCleaned"]["status"] == "PENDING"
    assert req_mid["steps"]["mediaCleaned"]["pendingCount"] == 1
    assert len(req_mid["steps"]["mediaCleaned"]["pendingAssets"]) == 1
    assert req_mid["steps"]["mediaCleaned"]["pendingAssets"][0]["cloudinaryPublicId"] == "lostlink/u-del/asset-1"
    assert req_mid["steps"]["legacyMediaAudit"]["count"] == 1
    assert req_mid["steps"]["postsPurged"]["status"] == "DONE"
    assert req_mid["steps"]["userDataPurged"]["status"] == "DONE"
    assert req_mid["steps"]["authDeleted"]["status"] == "DONE"
    assert fake_db.collection("posts").document("p-hidden-0").get().exists is False
    assert fake_db.collection("post_tombstones").document("p-hidden-0").get().exists is True
    assert fake_db.collection("account_states").document(UID).get().to_dict()["status"] == "DELETING"

    destroyed: List[str] = []

    async def _fake_destroy(public_id: str, settings: Any) -> bool:
        destroyed.append(public_id)
        return True

    monkeypatch.setattr(media_service, "delete_cloudinary_asset", _fake_destroy)
    past = datetime.now(tz=timezone.utc) - timedelta(seconds=5)
    fake_db.collection("media_assets").document("asset-1").update({"nextCleanupAt": past})
    fake_db.collection("deletion_requests").document(UID).update({"cleanupJob.nextRetryAt": past})

    second = await drain_until_idle(fake_db)
    assert second >= 1
    assert destroyed == ["lostlink/u-del/asset-1"]
    assert deleted_auth == [UID]

    asset_final = fake_db.collection("media_assets").document("asset-1").get().to_dict()
    assert asset_final is not None and asset_final["status"] == "DELETED"

    req_final = fake_db.collection("deletion_requests").document(UID).get().to_dict()
    assert req_final is not None
    assert req_final["status"] == "COMPLETED"
    assert req_final["cleanupJob"]["status"] == "DONE"
    assert req_final["steps"]["mediaCleaned"]["status"] == "DONE"
    assert req_final["steps"]["mediaCleaned"]["pendingCount"] == 0
    assert req_final["steps"]["mediaCleaned"]["pendingAssets"] == []
    assert req_final["steps"]["legacyMediaAudit"]["count"] == 1
    assert len(req_final["steps"]["legacyMediaAudit"]["legacyUrls"]) == 1
    assert fake_db.collection("account_states").document(UID).get().to_dict()["status"] == "DELETED"


@pytest.mark.asyncio
async def test_expired_processing_deletion_lease_reclaimed_on_boot_recovery(
    fake_db: FakeFirestoreClient, test_settings_env: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    _seed_queued_deletion_backlog(fake_db, UID, post_count=1, with_legacy_urls=False)
    expired = datetime.now(tz=timezone.utc) - timedelta(minutes=5)
    fake_db.collection("deletion_requests").document(UID).update(
        {
            "status": "CLEANING",
            "cleanupJob.status": "PROCESSING",
            "cleanupJob.attempts": 0,
            "cleanupJob.claimToken": "crashed-worker-token",
            "cleanupJob.lockOwner": "crashed-worker",
            "cleanupJob.lockExpiresAt": expired,
        }
    )
    deleted_auth: List[str] = []
    monkeypatch.setattr(fb_auth, "delete_user", lambda uid: deleted_auth.append(uid))

    processed = await recover_pending_on_boot(fake_db)
    assert processed == 1
    assert deleted_auth == [UID]
    req = fake_db.collection("deletion_requests").document(UID).get().to_dict()
    assert req is not None
    assert req["status"] == "COMPLETED"
    assert req["cleanupJob"]["status"] == "DONE"
    assert req["cleanupJob"]["attempts"] == 1
    assert fake_db.collection("account_states").document(UID).get().to_dict()["status"] == "DELETED"


@pytest.mark.asyncio
async def test_recover_previously_failed_cloudinary_credentials_deletion_request_on_boot(
    fake_db: FakeFirestoreClient, test_settings_env: None, monkeypatch: pytest.MonkeyPatch
) -> None:
    _seed_queued_deletion_backlog(fake_db, UID, post_count=1, with_legacy_urls=False)
    now = datetime.now(tz=timezone.utc)
    fake_db.collection("media_assets").document("asset-1").set(
        {
            "assetId": "asset-1",
            "ownerUid": UID,
            "postId": "p-hidden-0",
            "cloudinaryPublicId": "lostlink/u-del/asset-1",
            "secureUrl": "https://res.cloudinary.com/dsu1wq6r/image/upload/v1/tracked.jpg",
            "status": MediaAssetStatus.READY.value,
            "cleanupPending": False,
        }
    )
    fake_db.collection("deletion_requests").document(UID).update(
        {
            "status": "FAILED",
            "cleanupJob.status": "FAILED",
            "cleanupJob.attempts": 3,
            "cleanupJob.lastError": "RuntimeError: Cloudinary credentials are not configured.",
            "steps.mediaCleaned": {
                "status": "FAILED",
                "lastError": "RuntimeError: Cloudinary credentials are not configured.",
                "completedAt": None,
            },
        }
    )

    other_uid = "u-other-fail"
    _seed_queued_deletion_backlog(fake_db, other_uid, post_count=1, with_legacy_urls=False)
    fake_db.collection("deletion_requests").document(other_uid).update(
        {
            "status": "FAILED",
            "cleanupJob.status": "FAILED",
            "cleanupJob.attempts": 3,
            "cleanupJob.lastError": "Database error",
            "steps.postsPurged": {
                "status": "FAILED",
                "lastError": "Database error",
                "completedAt": None,
            },
            "updatedAt": now,
        }
    )

    monkeypatch.setenv("CLOUDINARY_API_KEY", "")
    monkeypatch.setenv("CLOUDINARY_API_SECRET", "")
    deleted_auth: List[str] = []
    monkeypatch.setattr(fb_auth, "delete_user", lambda uid: deleted_auth.append(uid))

    processed = await recover_pending_on_boot(fake_db)
    assert processed == 1
    assert deleted_auth == [UID]

    assert fake_db.collection("media_assets").document("asset-1").get().to_dict()["cleanupPending"] is True
    req_recovered = fake_db.collection("deletion_requests").document(UID).get().to_dict()
    assert req_recovered is not None
    assert req_recovered["status"] == "CLEANING"
    assert req_recovered["cleanupJob"]["status"] == "PENDING"
    assert fake_db.collection("account_states").document(UID).get().to_dict()["status"] == "DELETING"

    req_other = fake_db.collection("deletion_requests").document(other_uid).get().to_dict()
    assert req_other is not None
    assert req_other["status"] == "FAILED"
    assert req_other["cleanupJob"]["status"] == "FAILED"
