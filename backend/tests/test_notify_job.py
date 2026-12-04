"""
tests/test_notify_job.py — Unit tests for the FCM dispatch layer and handle_notify_job worker handler.
"""
from __future__ import annotations

from datetime import datetime, timedelta, timezone
import logging
from typing import Any, Dict, List

from firebase_admin import exceptions as fb_exceptions
from firebase_admin import messaging
import pytest

from app.schemas.post import EventChangeType, PersistedPostEvent
from app.worker.claim import ClaimError, TokenMismatchError, claim_job, fail_job
from app.worker.handlers.notify_handler import (
    MatchCandidate,
    NotificationType,
    TransientNotificationError,
    build_fcm_data_message,
    build_fcm_data_payload,
    handle_notify_job,
    invalidate_stale_token_sync,
    redact_fcm_token,
    send_notification_to_user,
)
from tests.conftest import FakeFirestoreClient


def _seed_user(
    db: FakeFirestoreClient,
    uid: str = "uid-1",
    *,
    email: Any = "student1@ut.edu.vn",
    is_email_verified: Any = True,
    account_status: str | None = None,
) -> None:
    doc: Dict[str, Any] = {
        "displayName": f"User {uid}",
        "createdAt": datetime.now(tz=timezone.utc),
    }
    if email is not None:
        doc["email"] = email
    if is_email_verified is not None:
        doc["isEmailVerified"] = is_email_verified
    db.collection("users").document(uid).set(doc)
    if account_status is not None:
        db.collection("account_states").document(uid).set(
            {
                "status": account_status,
                "updatedAt": datetime.now(tz=timezone.utc),
            }
        )


def _seed_fcm_token(
    db: FakeFirestoreClient,
    uid: str = "uid-1",
    installation_id: str = "inst-1",
    *,
    token: Any = "fcm_valid_token_abc123",
    platform: Any = "android",
    enabled: Any = True,
) -> None:
    db.collection(f"users/{uid}/fcmTokens").document(installation_id).set(
        {
            "token": token,
            "platform": platform,
            "enabled": enabled,
            "updatedAt": datetime.now(tz=timezone.utc),
        }
    )


def _get_fcm_token_doc(
    db: FakeFirestoreClient,
    uid: str,
    installation_id: str,
) -> Dict[str, Any] | None:
    snap = db.collection(f"users/{uid}/fcmTokens").document(installation_id).get()
    return snap.to_dict() if snap.exists else None


def _seed_post(
    db: FakeFirestoreClient,
    *,
    post_id: str = "post-1",
    author_id: str = "uid-1",
    title: str = "Ví da màu đen",
    post_type: str = "LOST",
    status: str = "OPEN",
    moderation_status: str = "VISIBLE",
    version: int = 1,
) -> None:
    db.collection("posts").document(post_id).set(
        {
            "id": post_id,
            "title": title,
            "type": post_type,
            "categoryId": "wallet",
            "areaId": "library",
            "status": status,
            "moderationStatus": moderation_status,
            "version": version,
            "authorId": author_id,
            "createdAt": datetime.now(tz=timezone.utc),
            "updatedAt": datetime.now(tz=timezone.utc),
        }
    )


def _seed_event(
    db: FakeFirestoreClient,
    *,
    event_id: str = "post-1_v1",
    post_id: str = "post-1",
    author_id: str = "uid-1",
    post_version: int = 1,
    change_type: EventChangeType = EventChangeType.CREATE,
) -> Dict[str, Any]:
    ev = PersistedPostEvent.build_initial(
        post_id=post_id,
        author_id=author_id,
        post_version=post_version,
        change_type=change_type,
        created_at=datetime.now(tz=timezone.utc),
    )
    payload = ev.to_firestore_dict()
    db.collection("post_events").document(event_id).set(payload)
    return payload


def test_build_fcm_data_message_exact_five_fields_no_notification_and_size_limit() -> None:
    msg = build_fcm_data_message(
        token="  tok_device_01  ",
        notification_type=NotificationType.MATCH_SUGGESTION,
        post_id="post-101",
        title="Có gợi ý bài đăng phù hợp",
        body="Hệ thống tìm thấy bài nhặt đồ khớp với tin của bạn.",
        target_uid="uid-owner-1",
    )
    assert msg.notification is None
    assert msg.token == "tok_device_01"
    assert set(msg.data.keys()) == {"type", "postId", "title", "body", "targetUid"}
    assert msg.data["type"] == "MATCH_SUGGESTION"
    assert msg.data["postId"] == "post-101"
    assert msg.data["targetUid"] == "uid-owner-1"

    with pytest.raises(ValueError, match="Unsupported notification type"):
        build_fcm_data_payload(
            notification_type="UNKNOWN_TYPE",
            post_id="p1",
            title="T",
            body="B",
            target_uid="u1",
        )

    with pytest.raises(ValueError, match="must not be empty"):
        build_fcm_data_payload(
            notification_type=NotificationType.POST_HIDDEN,
            post_id="   ",
            title="T",
            body="B",
            target_uid="u1",
        )

    with pytest.raises(ValueError, match="exceeds 4096 bytes"):
        build_fcm_data_payload(
            notification_type=NotificationType.POST_STATUS_UPDATED,
            post_id="p1",
            title="T",
            body="X" * 4200,
            target_uid="u1",
        )


@pytest.mark.asyncio
async def test_send_notification_valid_multi_device_and_deduplicates_tokens(
    fake_db: FakeFirestoreClient,
) -> None:
    _seed_user(fake_db, "uid-1")
    _seed_fcm_token(fake_db, "uid-1", "inst-1", token="tok_alpha")
    _seed_fcm_token(fake_db, "uid-1", "inst-2", token="tok_beta")
    _seed_fcm_token(fake_db, "uid-1", "inst-3", token="tok_alpha")

    sent_messages: List[messaging.Message] = []

    def _fake_send(msg: messaging.Message) -> str:
        sent_messages.append(msg)
        return f"projects/demo-lostlink/messages/{len(sent_messages)}"

    result = await send_notification_to_user(
        fake_db,  # type: ignore[arg-type]
        target_uid="uid-1",
        notification_type=NotificationType.POST_HIDDEN,
        post_id="post-99",
        title="Bài đăng đã bị ẩn",
        body="Lý do: Thông tin không phù hợp.",
        send_fn=_fake_send,
    )

    assert result.skipped_reason is None
    assert result.sent_count == 2
    assert not result.has_retryable_failure
    assert [m.token for m in sent_messages] == ["tok_alpha", "tok_beta"]
    for m in sent_messages:
        assert m.notification is None
        assert set(m.data.keys()) == {"type", "postId", "title", "body", "targetUid"}
        assert m.data["targetUid"] == "uid-1"


@pytest.mark.asyncio
async def test_filters_out_empty_wrong_type_disabled_and_non_android_tokens(
    fake_db: FakeFirestoreClient,
) -> None:
    _seed_user(fake_db, "uid-1")
    _seed_fcm_token(fake_db, "uid-1", "inst-empty", token="   ")
    _seed_fcm_token(fake_db, "uid-1", "inst-int", token=12345)
    _seed_fcm_token(fake_db, "uid-1", "inst-disabled", token="tok_dis", enabled=False)
    _seed_fcm_token(fake_db, "uid-1", "inst-str-bool", token="tok_str_bool", enabled="true")
    _seed_fcm_token(fake_db, "uid-1", "inst-ios", token="tok_ios", platform="ios")

    called = False

    def _fake_send(_msg: messaging.Message) -> str:
        nonlocal called
        called = True
        return "msg-1"

    result = await send_notification_to_user(
        fake_db,  # type: ignore[arg-type]
        target_uid="uid-1",
        notification_type=NotificationType.POST_STATUS_UPDATED,
        post_id="p-1",
        title="Cập nhật bài đăng",
        body="Bài đăng đã được mở lại.",
        send_fn=_fake_send,
    )

    assert not called
    assert result.skipped_reason == "NO_ACTIVE_TOKENS"
    assert result.sent_count == 0


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "uid,setup_fn,expected_reason",
    [
        ("uid-missing", lambda _db: None, "USER_NOT_FOUND"),
        (
            "uid-deleting",
            lambda db: _seed_user(db, "uid-deleting", account_status="DELETING"),
            "ACCOUNT_INACTIVE",
        ),
        (
            "uid-deleted",
            lambda db: _seed_user(db, "uid-deleted", account_status="DELETED"),
            "ACCOUNT_INACTIVE",
        ),
        (
            "uid-unverified",
            lambda db: _seed_user(db, "uid-unverified", is_email_verified=False),
            "USER_INELIGIBLE",
        ),
        (
            "uid-missing-verified",
            lambda db: _seed_user(db, "uid-missing-verified", is_email_verified=None),
            "USER_INELIGIBLE",
        ),
        (
            "uid-missing-email",
            lambda db: _seed_user(db, "uid-missing-email", email=None),
            "USER_INELIGIBLE",
        ),
        (
            "uid-outsider",
            lambda db: _seed_user(db, "uid-outsider", email="outsider@gmail.com"),
            "USER_INELIGIBLE",
        ),
    ],
)
async def test_skips_nonexistent_inactive_deleting_deleted_or_ineligible_accounts(
    fake_db: FakeFirestoreClient,
    uid: str,
    setup_fn: Any,
    expected_reason: str,
) -> None:
    setup_fn(fake_db)
    _seed_fcm_token(fake_db, uid, "inst-1", token="tok_should_not_send")

    sent: List[str] = []
    result = await send_notification_to_user(
        fake_db,  # type: ignore[arg-type]
        target_uid=uid,
        notification_type=NotificationType.MATCH_SUGGESTION,
        post_id="p-1",
        title="Tiêu đề",
        body="Nội dung",
        send_fn=lambda m: sent.append(m.token) or "id",
    )

    assert sent == []
    assert result.skipped_reason == expected_reason


@pytest.mark.asyncio
async def test_error_handling_unregistered_sender_mismatch_invalid_arg_and_network_errors(
    fake_db: FakeFirestoreClient,
) -> None:
    _seed_user(fake_db, "uid-1")
    _seed_fcm_token(fake_db, "uid-1", "inst-ok", token="tok_ok_111")
    _seed_fcm_token(fake_db, "uid-1", "inst-unreg", token="tok_unreg_222")
    _seed_fcm_token(fake_db, "uid-1", "inst-sender", token="tok_sender_333")
    _seed_fcm_token(fake_db, "uid-1", "inst-bad-tok-arg", token="tok_bad_arg_350")
    _seed_fcm_token(fake_db, "uid-1", "inst-bad-payload", token="tok_payload_444")
    _seed_fcm_token(fake_db, "uid-1", "inst-net-err", token="tok_net_555")

    def _fake_send(msg: messaging.Message) -> str:
        if msg.token == "tok_ok_111":
            return "msg-ok-1"
        if msg.token == "tok_unreg_222":
            raise messaging.UnregisteredError("Token is unregistered")
        if msg.token == "tok_sender_333":
            raise messaging.SenderIdMismatchError("SenderId mismatch")
        if msg.token == "tok_bad_arg_350":
            raise fb_exceptions.InvalidArgumentError(
                "The registration token is not a valid FCM registration token"
            )
        if msg.token == "tok_payload_444":
            raise fb_exceptions.InvalidArgumentError("Invalid data payload key format")
        if msg.token == "tok_net_555":
            raise fb_exceptions.UnavailableError("FCM service temporarily unavailable")
        raise AssertionError(f"Unexpected token {msg.token}")

    result = await send_notification_to_user(
        fake_db,  # type: ignore[arg-type]
        target_uid="uid-1",
        notification_type=NotificationType.MATCH_SUGGESTION,
        post_id="p-1",
        title="Gợi ý ghép cặp",
        body="Có bài đăng phù hợp.",
        send_fn=_fake_send,
    )

    assert result.sent_count == 1
    assert result.succeeded_installation_ids == {"inst-ok"}
    assert _get_fcm_token_doc(fake_db, "uid-1", "inst-unreg")["enabled"] is False  # type: ignore[index]
    assert _get_fcm_token_doc(fake_db, "uid-1", "inst-sender")["enabled"] is False  # type: ignore[index]
    assert _get_fcm_token_doc(fake_db, "uid-1", "inst-bad-tok-arg")["enabled"] is False  # type: ignore[index]
    assert _get_fcm_token_doc(fake_db, "uid-1", "inst-bad-payload")["enabled"] is True  # type: ignore[index]
    assert result.payload_failure_count == 1
    assert _get_fcm_token_doc(fake_db, "uid-1", "inst-net-err")["enabled"] is True  # type: ignore[index]
    assert result.transient_failure_count == 1
    assert result.has_retryable_failure


def test_concurrent_token_refresh_is_not_disabled_by_stale_invalidation(
    fake_db: FakeFirestoreClient,
) -> None:
    _seed_user(fake_db, "uid-1")
    _seed_fcm_token(fake_db, "uid-1", "inst-1", token="tok_brand_new_refreshed_999")

    invalidated = invalidate_stale_token_sync(
        fake_db,  # type: ignore[arg-type]
        uid="uid-1",
        installation_id="inst-1",
        failed_token="tok_old_stale_000",
    )

    assert invalidated is False
    doc = _get_fcm_token_doc(fake_db, "uid-1", "inst-1")
    assert doc is not None
    assert doc["enabled"] is True
    assert doc["token"] == "tok_brand_new_refreshed_999"


@pytest.mark.asyncio
async def test_worker_lease_verification_and_no_sensitive_token_leak_in_logs(
    fake_db: FakeFirestoreClient,
    caplog: pytest.LogCaptureFixture,
) -> None:
    _seed_user(fake_db, "uid-1")
    secret_token = "fcm_super_secret_device_token_xyz987654321"
    _seed_fcm_token(fake_db, "uid-1", "inst-1", token=secret_token)

    _seed_event(fake_db, event_id="post-1_v1", post_id="post-1", author_id="uid-1")
    claim_tok = claim_job(fake_db, "post-1_v1", "notifyJob", "worker-1")  # type: ignore[arg-type]

    with caplog.at_level(logging.INFO):
        res = await send_notification_to_user(
            fake_db,  # type: ignore[arg-type]
            target_uid="uid-1",
            notification_type=NotificationType.POST_HIDDEN,
            post_id="post-1",
            title="Bài đăng bị ẩn",
            body="Lý do kiểm duyệt",
            event_id="post-1_v1",
            claim_token=claim_tok,
            send_fn=lambda _m: (_ for _ in ()).throw(
                messaging.UnregisteredError(f"Unregistered token={secret_token}")
            ),
        )

    assert res.invalidated_token_count == 1
    assert secret_token not in caplog.text
    assert secret_token not in redact_fcm_token(secret_token)

    fake_db.collection("post_events").document("post-1_v1").update(
        {"notifyJob.lockExpiresAt": datetime.now(tz=timezone.utc) - timedelta(seconds=5)}
    )
    with pytest.raises(TokenMismatchError):
        await send_notification_to_user(
            fake_db,  # type: ignore[arg-type]
            target_uid="uid-1",
            notification_type=NotificationType.POST_HIDDEN,
            post_id="post-1",
            title="Bài đăng bị ẩn",
            body="Lý do kiểm duyệt",
            event_id="post-1_v1",
            claim_token=claim_tok,
            send_fn=lambda _m: "should-not-run",
        )


@pytest.mark.asyncio
async def test_handle_notify_job_moderation_hidden_and_restored_visible(
    fake_db: FakeFirestoreClient,
) -> None:
    _seed_user(fake_db, "uid-author")
    _seed_fcm_token(fake_db, "uid-author", "inst-1", token="tok_author_1")

    # 1. Admin hides post with reason in post_moderations/{postId}
    _seed_post(
        fake_db,
        post_id="post-mod-1",
        author_id="uid-author",
        title="Thẻ sinh viên UTH",
        moderation_status="HIDDEN",
        version=2,
    )
    fake_db.collection("post_moderations").document("post-mod-1").set(
        {
            "postId": "post-mod-1",
            "authorId": "uid-author",
            "moderationStatus": "HIDDEN",
            "reason": "Hình ảnh chứa thông tin nhạy cảm",
            "updatedAt": datetime.now(tz=timezone.utc),
        }
    )
    ev_hidden = _seed_event(
        fake_db,
        event_id="post-mod-1_v2",
        post_id="post-mod-1",
        author_id="uid-author",
        post_version=2,
        change_type=EventChangeType.MODERATION,
    )
    tok_hidden = claim_job(fake_db, "post-mod-1_v2", "notifyJob", "w1")  # type: ignore[arg-type]

    sent: List[messaging.Message] = []
    status_hidden = await handle_notify_job(
        fake_db,  # type: ignore[arg-type]
        "post-mod-1_v2",
        ev_hidden,
        tok_hidden,
        send_fn=lambda m: sent.append(m) or "msg-mod-1",
    )

    assert status_hidden == "DONE"
    assert len(sent) == 1
    assert sent[0].data["type"] == "POST_HIDDEN"
    assert sent[0].data["postId"] == "post-mod-1"
    assert sent[0].data["targetUid"] == "uid-author"
    assert "Hình ảnh chứa thông tin nhạy cảm" in sent[0].data["body"]

    # Re-claiming an already DONE event must fail with ClaimError (no duplicate send)
    with pytest.raises(ClaimError):
        claim_job(fake_db, "post-mod-1_v2", "notifyJob", "w2")  # type: ignore[arg-type]

    # 2. Admin restores post to VISIBLE
    _seed_post(
        fake_db,
        post_id="post-mod-1",
        author_id="uid-author",
        title="Thẻ sinh viên UTH",
        moderation_status="VISIBLE",
        version=3,
    )
    fake_db.collection("post_moderations").document("post-mod-1").set(
        {
            "postId": "post-mod-1",
            "authorId": "uid-author",
            "moderationStatus": "VISIBLE",
            "reason": None,
            "updatedAt": datetime.now(tz=timezone.utc),
        }
    )
    ev_vis = _seed_event(
        fake_db,
        event_id="post-mod-1_v3",
        post_id="post-mod-1",
        author_id="uid-author",
        post_version=3,
        change_type=EventChangeType.MODERATION,
    )
    tok_vis = claim_job(fake_db, "post-mod-1_v3", "notifyJob", "w1")  # type: ignore[arg-type]
    sent.clear()

    status_vis = await handle_notify_job(
        fake_db,  # type: ignore[arg-type]
        "post-mod-1_v3",
        ev_vis,
        tok_vis,
        send_fn=lambda m: sent.append(m) or "msg-mod-2",
    )
    assert status_vis == "DONE"
    assert len(sent) == 1
    assert sent[0].data["type"] == "POST_STATUS_UPDATED"
    assert sent[0].data["targetUid"] == "uid-author"


@pytest.mark.asyncio
async def test_handle_notify_job_status_update_forged_author_missing_post_and_stale_version(
    fake_db: FakeFirestoreClient,
) -> None:
    _seed_user(fake_db, "uid-owner")
    _seed_fcm_token(fake_db, "uid-owner", "inst-1", token="tok_owner_1")
    _seed_user(fake_db, "uid-attacker")
    _seed_fcm_token(fake_db, "uid-attacker", "inst-1", token="tok_attacker_1")

    # 1. Valid RESOLVED status update at version 2 -> notifies true owner
    _seed_post(
        fake_db,
        post_id="post-st-1",
        author_id="uid-owner",
        title="Chìa khóa xe",
        status="RESOLVED",
        version=2,
    )
    ev_resolved = _seed_event(
        fake_db,
        event_id="post-st-1_v2",
        post_id="post-st-1",
        author_id="uid-owner",
        post_version=2,
        change_type=EventChangeType.STATUS,
    )
    tok_res = claim_job(fake_db, "post-st-1_v2", "notifyJob", "w1")  # type: ignore[arg-type]
    sent: List[messaging.Message] = []

    res_status = await handle_notify_job(
        fake_db,  # type: ignore[arg-type]
        "post-st-1_v2",
        ev_resolved,
        tok_res,
        send_fn=lambda m: sent.append(m) or "msg-st-1",
    )
    assert res_status == "DONE"
    assert len(sent) == 1
    assert sent[0].data["type"] == "POST_STATUS_UPDATED"
    assert sent[0].data["targetUid"] == "uid-owner"

    # 2. Forged authorId in event -> refused & SKIPPED
    ev_forged = _seed_event(
        fake_db,
        event_id="post-st-1_forged",
        post_id="post-st-1",
        author_id="uid-attacker",
        post_version=2,
        change_type=EventChangeType.STATUS,
    )
    tok_forged = claim_job(fake_db, "post-st-1_forged", "notifyJob", "w1")  # type: ignore[arg-type]
    sent.clear()
    assert (
        await handle_notify_job(
            fake_db,  # type: ignore[arg-type]
            "post-st-1_forged",
            ev_forged,
            tok_forged,
            send_fn=lambda m: sent.append(m) or "msg",
        )
        == "SKIPPED"
    )
    assert sent == []

    # 3. Stale event version (event v1 < post v2) -> SKIPPED
    ev_stale = _seed_event(
        fake_db,
        event_id="post-st-1_v1",
        post_id="post-st-1",
        author_id="uid-owner",
        post_version=1,
        change_type=EventChangeType.STATUS,
    )
    tok_stale = claim_job(fake_db, "post-st-1_v1", "notifyJob", "w1")  # type: ignore[arg-type]
    assert (
        await handle_notify_job(
            fake_db,  # type: ignore[arg-type]
            "post-st-1_v1",
            ev_stale,
            tok_stale,
            send_fn=lambda m: sent.append(m) or "msg",
        )
        == "SKIPPED"
    )
    assert sent == []

    # 4. Non-existent post -> SKIPPED
    ev_missing = _seed_event(
        fake_db,
        event_id="post-missing_v1",
        post_id="post-missing",
        author_id="uid-owner",
        post_version=1,
        change_type=EventChangeType.CREATE,
    )
    tok_missing = claim_job(fake_db, "post-missing_v1", "notifyJob", "w1")  # type: ignore[arg-type]
    assert (
        await handle_notify_job(
            fake_db,  # type: ignore[arg-type]
            "post-missing_v1",
            ev_missing,
            tok_missing,
            send_fn=lambda m: sent.append(m) or "msg",
        )
        == "SKIPPED"
    )
    assert sent == []


@pytest.mark.asyncio
async def test_handle_notify_job_match_suggestion_valid_and_blocks_self_or_inactive(
    fake_db: FakeFirestoreClient,
) -> None:
    _seed_user(fake_db, "uid-finder")
    _seed_fcm_token(fake_db, "uid-finder", "inst-f1", token="tok_finder")

    _seed_user(fake_db, "uid-loser-active")
    _seed_fcm_token(fake_db, "uid-loser-active", "inst-l1", token="tok_loser_active")

    _seed_user(fake_db, "uid-loser-deleting", account_status="DELETING")
    _seed_fcm_token(fake_db, "uid-loser-deleting", "inst-d1", token="tok_loser_deleting")

    # Source post: FOUND by uid-finder
    _seed_post(
        fake_db,
        post_id="post-found-1",
        author_id="uid-finder",
        title="Nhặt được ví da đen",
        post_type="FOUND",
        status="OPEN",
        moderation_status="VISIBLE",
        version=1,
    )
    # Candidate 1: Own LOST post by uid-finder -> must NOT notify self
    _seed_post(
        fake_db,
        post_id="post-lost-self",
        author_id="uid-finder",
        post_type="LOST",
        status="OPEN",
        moderation_status="VISIBLE",
        version=1,
    )
    # Candidate 2: LOST post by DELETING user -> must NOT notify
    _seed_post(
        fake_db,
        post_id="post-lost-deleting",
        author_id="uid-loser-deleting",
        post_type="LOST",
        status="OPEN",
        moderation_status="VISIBLE",
        version=1,
    )
    # Candidate 3: Valid LOST post by ACTIVE user -> MUST notify
    _seed_post(
        fake_db,
        post_id="post-lost-valid",
        author_id="uid-loser-active",
        post_type="LOST",
        status="OPEN",
        moderation_status="VISIBLE",
        version=1,
    )

    ev = _seed_event(
        fake_db,
        event_id="post-found-1_v1",
        post_id="post-found-1",
        author_id="uid-finder",
        post_version=1,
        change_type=EventChangeType.CREATE,
    )
    claim_tok = claim_job(fake_db, "post-found-1_v1", "notifyJob", "w1")  # type: ignore[arg-type]

    sent: List[messaging.Message] = []
    status = await handle_notify_job(
        fake_db,  # type: ignore[arg-type]
        "post-found-1_v1",
        ev,
        claim_tok,
        send_fn=lambda m: sent.append(m) or "msg-match-1",
        match_provider=lambda _db, _pid, _pdata: [
            MatchCandidate("post-lost-self"),
            MatchCandidate("post-lost-deleting"),
            MatchCandidate("post-lost-valid"),
        ],
    )

    assert status == "DONE"
    assert len(sent) == 1
    assert sent[0].token == "tok_loser_active"
    assert sent[0].data["type"] == "MATCH_SUGGESTION"
    assert sent[0].data["postId"] == "post-found-1"
    assert sent[0].data["targetUid"] == "uid-loser-active"


@pytest.mark.asyncio
async def test_handle_notify_job_partial_retry_skips_already_succeeded_device(
    fake_db: FakeFirestoreClient,
) -> None:
    _seed_user(fake_db, "uid-1")
    _seed_fcm_token(fake_db, "uid-1", "inst-1", token="tok_dev_1")
    _seed_fcm_token(fake_db, "uid-1", "inst-2", token="tok_dev_2")

    _seed_post(
        fake_db,
        post_id="post-retry-1",
        author_id="uid-1",
        title="Balo laptop",
        status="RESOLVED",
        version=2,
    )
    ev = _seed_event(
        fake_db,
        event_id="post-retry-1_v2",
        post_id="post-retry-1",
        author_id="uid-1",
        post_version=2,
        change_type=EventChangeType.STATUS,
    )

    # Attempt 1: inst-1 succeeds, inst-2 fails transiently -> raises TransientNotificationError
    tok1 = claim_job(fake_db, "post-retry-1_v2", "notifyJob", "w1")  # type: ignore[arg-type]
    attempt1_tokens: List[str] = []

    def _send_attempt_1(msg: messaging.Message) -> str:
        attempt1_tokens.append(msg.token)
        if msg.token == "tok_dev_2":
            raise fb_exceptions.UnavailableError("Temporary outage on inst-2")
        return "msg-ok-dev1"

    with pytest.raises(TransientNotificationError):
        await handle_notify_job(
            fake_db,  # type: ignore[arg-type]
            "post-retry-1_v2",
            ev,
            tok1,
            send_fn=_send_attempt_1,
        )

    assert attempt1_tokens == ["tok_dev_1", "tok_dev_2"]

    # Simulate worker recording failure and advancing past backoff window
    fail_job(fake_db, "post-retry-1_v2", "notifyJob", tok1, "Temporary outage")  # type: ignore[arg-type]
    fake_db.collection("post_events").document("post-retry-1_v2").update(
        {"notifyJob.nextRetryAt": datetime.now(tz=timezone.utc) - timedelta(seconds=1)}
    )

    # Attempt 2: Re-claim and retry -> MUST skip inst-1 and only send to inst-2
    tok2 = claim_job(fake_db, "post-retry-1_v2", "notifyJob", "w2")  # type: ignore[arg-type]
    attempt2_tokens: List[str] = []

    status2 = await handle_notify_job(
        fake_db,  # type: ignore[arg-type]
        "post-retry-1_v2",
        ev,
        tok2,
        send_fn=lambda m: attempt2_tokens.append(m.token) or "msg-ok-dev2",
    )

    assert status2 == "DONE"
    assert attempt2_tokens == ["tok_dev_2"]

    # After DONE, temporary deliveredInstallations progress field is cleaned up
    final_event = fake_db.collection("post_events").document("post-retry-1_v2").get().to_dict()
    assert final_event is not None
    assert final_event["notifyJob"]["status"] == "DONE"
    assert "deliveredInstallations" not in final_event["notifyJob"]


@pytest.mark.asyncio
async def test_supports_email_and_legacy_e_mail_and_rejects_conflict(
    fake_db: FakeFirestoreClient,
) -> None:
    # 1. User document with only legacy "e-mail" field -> eligible
    fake_db.collection("users").document("uid-legacy-email").set(
        {
            "displayName": "Legacy Student",
            "e-mail": "legacy@ut.edu.vn",
            "isEmailVerified": True,
            "createdAt": datetime.now(tz=timezone.utc),
        }
    )
    _seed_fcm_token(fake_db, "uid-legacy-email", "inst-leg", token="tok_legacy_1")

    # 2. User document with both "email" and "e-mail" matching (case-insensitive) -> eligible
    fake_db.collection("users").document("uid-both-match").set(
        {
            "displayName": "Both Match Student",
            "email": "StudentMatch@ut.edu.vn",
            "e-mail": "studentmatch@ut.edu.vn",
            "isEmailVerified": True,
            "createdAt": datetime.now(tz=timezone.utc),
        }
    )
    _seed_fcm_token(fake_db, "uid-both-match", "inst-both", token="tok_both_1")

    # 3. User document with conflicting "email" and "e-mail" -> rejected (USER_INELIGIBLE)
    fake_db.collection("users").document("uid-conflict-email").set(
        {
            "displayName": "Conflict Student",
            "email": "alice@ut.edu.vn",
            "e-mail": "bob@ut.edu.vn",
            "isEmailVerified": True,
            "createdAt": datetime.now(tz=timezone.utc),
        }
    )
    _seed_fcm_token(fake_db, "uid-conflict-email", "inst-conf", token="tok_conflict_1")

    sent: List[str] = []

    res_leg = await send_notification_to_user(
        fake_db,  # type: ignore[arg-type]
        target_uid="uid-legacy-email",
        notification_type=NotificationType.POST_STATUS_UPDATED,
        post_id="p-1",
        title="Tiêu đề",
        body="Nội dung",
        send_fn=lambda m: sent.append(m.token) or "id-leg",
    )
    assert res_leg.skipped_reason is None
    assert res_leg.sent_count == 1

    res_both = await send_notification_to_user(
        fake_db,  # type: ignore[arg-type]
        target_uid="uid-both-match",
        notification_type=NotificationType.POST_STATUS_UPDATED,
        post_id="p-1",
        title="Tiêu đề",
        body="Nội dung",
        send_fn=lambda m: sent.append(m.token) or "id-both",
    )
    assert res_both.skipped_reason is None
    assert res_both.sent_count == 1

    res_conf = await send_notification_to_user(
        fake_db,  # type: ignore[arg-type]
        target_uid="uid-conflict-email",
        notification_type=NotificationType.POST_STATUS_UPDATED,
        post_id="p-1",
        title="Tiêu đề",
        body="Nội dung",
        send_fn=lambda m: sent.append(m.token) or "id-conf",
    )
    assert res_conf.skipped_reason == "USER_INELIGIBLE"
    assert res_conf.sent_count == 0
    assert sent == ["tok_legacy_1", "tok_both_1"]


@pytest.mark.asyncio
async def test_worker_integration_run_batch_claims_executes_retries_and_coexists_with_media_cleanup(
    monkeypatch: pytest.MonkeyPatch,
    fake_db: FakeFirestoreClient,
    test_settings_env: None,
) -> None:
    import cloudinary.uploader
    from app.worker import runner
    from app.worker.handlers import notify_handler

    runner.reset_worker_scheduler_for_tests()

    destroyed_assets: List[str] = []
    monkeypatch.setattr(
        cloudinary.uploader,
        "destroy",
        lambda public_id, **_kw: destroyed_assets.append(public_id) or {"result": "ok"},
    )

    _seed_user(fake_db, "uid-int-owner")
    _seed_fcm_token(fake_db, "uid-int-owner", "inst-1", token="tok_int_dev1")
    _seed_fcm_token(fake_db, "uid-int-owner", "inst-2", token="tok_int_dev2")

    # Post updated to RESOLVED at v2 with 1 removed media asset for mediaCleanupJob
    _seed_post(
        fake_db,
        post_id="post-int-1",
        author_id="uid-int-owner",
        title="Điện thoại iPhone",
        status="RESOLVED",
        version=2,
    )
    fake_db.collection("media_assets").document("asset-int-old").set(
        {
            "assetId": "asset-int-old",
            "ownerUid": "uid-int-owner",
            "postId": "post-int-1",
            "cloudinaryPublicId": "lostlink/uid-int-owner/asset-int-old",
            "status": "READY",
        }
    )
    _seed_event(
        fake_db,
        event_id="post-int-1_v2",
        post_id="post-int-1",
        author_id="uid-int-owner",
        post_version=2,
        change_type=EventChangeType.STATUS,
    )
    fake_db.collection("post_events").document("post-int-1_v2").update(
        {"imageAssetRefs": ["asset-int-old"]}
    )

    # First run_batch: inst-1 succeeds, inst-2 fails with network error -> notifyJob retries with backoff,
    # while mediaCleanupJob succeeds independently in the same batch!
    sent_attempt_1: List[str] = []

    def _fcm_attempt_1(msg: messaging.Message) -> str:
        sent_attempt_1.append(msg.token)
        if msg.token == "tok_int_dev2":
            raise fb_exceptions.UnavailableError("FCM network timeout on inst-2")
        return "fcm-id-1"

    monkeypatch.setattr(notify_handler, "_default_fcm_send", _fcm_attempt_1)

    processed_1 = await runner.run_batch(fake_db, batch_size=10, include_media_sweep=False)  # type: ignore[arg-type]
    assert processed_1 == 3  # searchJob + notifyJob + mediaCleanupJob
    assert sent_attempt_1 == ["tok_int_dev1", "tok_int_dev2"]
    assert destroyed_assets == ["lostlink/uid-int-owner/asset-int-old"]

    ev_after_1 = fake_db.collection("post_events").document("post-int-1_v2").get().to_dict()
    assert ev_after_1 is not None
    assert ev_after_1["searchJob"]["status"] == "DONE"
    assert ev_after_1["mediaCleanupJob"]["status"] == "DONE"
    assert ev_after_1["notifyJob"]["status"] == "PENDING"
    assert ev_after_1["notifyJob"]["attempts"] == 1
    assert ev_after_1["notifyJob"]["nextRetryAt"] is not None
    assert ev_after_1["notifyJob"]["deliveredInstallations"] == ["uid-int-owner:inst-1"]

    # Immediate run_batch before nextRetryAt skips the backoff event
    assert await runner.run_batch(fake_db, batch_size=10, include_media_sweep=False) == 0  # type: ignore[arg-type]

    # Advance nextRetryAt into the past and run_batch again -> inst-1 is skipped, inst-2 succeeds -> DONE!
    fake_db.collection("post_events").document("post-int-1_v2").update(
        {"notifyJob.nextRetryAt": datetime.now(tz=timezone.utc) - timedelta(seconds=1)}
    )
    sent_attempt_2: List[str] = []
    monkeypatch.setattr(
        notify_handler,
        "_default_fcm_send",
        lambda msg: sent_attempt_2.append(msg.token) or "fcm-id-2",
    )

    processed_2 = await runner.run_batch(fake_db, batch_size=10, include_media_sweep=False)  # type: ignore[arg-type]
    assert processed_2 == 1
    assert sent_attempt_2 == ["tok_int_dev2"]

    ev_after_2 = fake_db.collection("post_events").document("post-int-1_v2").get().to_dict()
    assert ev_after_2 is not None
    assert ev_after_2["notifyJob"]["status"] == "DONE"
    assert "deliveredInstallations" not in ev_after_2["notifyJob"]


@pytest.mark.asyncio
async def test_search_job_dependency_defers_without_consuming_attempts_until_search_completes(
    monkeypatch: pytest.MonkeyPatch,
    fake_db: FakeFirestoreClient,
    test_settings_env: None,
) -> None:
    from app.worker import runner
    from app.worker.handlers import notify_handler

    runner.reset_worker_scheduler_for_tests()

    _seed_user(fake_db, "uid-author-create")
    _seed_fcm_token(fake_db, "uid-author-create", "inst-a1", token="tok_author_create")

    _seed_user(fake_db, "uid-matched-student")
    _seed_fcm_token(fake_db, "uid-matched-student", "inst-m1", token="tok_matched_student")

    _seed_post(
        fake_db,
        post_id="post-new-found",
        author_id="uid-author-create",
        title="Nhặt được thẻ SV gần thư viện",
        post_type="FOUND",
        status="OPEN",
        moderation_status="VISIBLE",
        version=1,
    )
    _seed_post(
        fake_db,
        post_id="post-existing-lost",
        author_id="uid-matched-student",
        title="Mất thẻ SV",
        post_type="LOST",
        status="OPEN",
        moderation_status="VISIBLE",
        version=1,
    )
    ev = _seed_event(
        fake_db,
        event_id="post-new-found_v1",
        post_id="post-new-found",
        author_id="uid-author-create",
        post_version=1,
        change_type=EventChangeType.CREATE,
    )

    sent: List[messaging.Message] = []
    monkeypatch.setattr(
        notify_handler,
        "_default_fcm_send",
        lambda msg: sent.append(msg) or "fcm-match-id",
    )

    # 1. Direct handle_notify_job while searchJob is still PENDING -> returns DEFERRED (not SKIPPED!)
    # and keeps attempts == 0 with nextRetryAt set.
    tok1 = claim_job(fake_db, "post-new-found_v1", "notifyJob", "w1")  # type: ignore[arg-type]
    res1 = await handle_notify_job(fake_db, "post-new-found_v1", ev, tok1)  # type: ignore[arg-type]
    assert res1 == "DEFERRED"
    assert sent == []

    ev_deferred = fake_db.collection("post_events").document("post-new-found_v1").get().to_dict()
    assert ev_deferred is not None
    assert ev_deferred["notifyJob"]["status"] == "PENDING"
    assert ev_deferred["notifyJob"]["attempts"] == 0
    assert ev_deferred["notifyJob"]["nextRetryAt"] is not None
    assert ev_deferred["notifyJob"]["deferCount"] == 1

    # 2. Even if nextRetryAt expires, run_batch skips claiming CREATE notifyJob while searchJob is PROCESSING
    fake_db.collection("post_events").document("post-new-found_v1").update(
        {
            "notifyJob.nextRetryAt": datetime.now(tz=timezone.utc) - timedelta(seconds=1),
            "searchJob.status": "PROCESSING",
            "searchJob.lockExpiresAt": datetime.now(tz=timezone.utc) + timedelta(seconds=60),
            "mediaCleanupJob.status": "SKIPPED",
        }
    )
    assert await runner.run_batch(fake_db, batch_size=10, include_media_sweep=False) == 0  # type: ignore[arg-type]
    assert sent == []

    # 3. Once searchJob finishes (writes post_matches and marks searchJob.status = DONE),
    # run_batch claims notifyJob, sends MATCH_SUGGESTION, and cleans up deferCount!
    fake_db.collection("post_matches").document("post-new-found").set(
        {
            "postVersion": 1,
            "candidates": [{"postId": "post-existing-lost", "score": 0.92}],
        }
    )
    fake_db.collection("post_events").document("post-new-found_v1").update(
        {"searchJob.status": "DONE"}
    )

    processed = await runner.run_batch(fake_db, batch_size=10, include_media_sweep=False)  # type: ignore[arg-type]
    assert processed == 1
    assert len(sent) == 1
    assert sent[0].token == "tok_matched_student"
    assert sent[0].data["type"] == "MATCH_SUGGESTION"
    assert sent[0].data["postId"] == "post-new-found"
    assert sent[0].data["targetUid"] == "uid-matched-student"

    ev_done = fake_db.collection("post_events").document("post-new-found_v1").get().to_dict()
    assert ev_done is not None
    assert ev_done["notifyJob"]["status"] == "DONE"
    assert "deferCount" not in ev_done["notifyJob"]

    inbox_doc = (
        fake_db.collection("users/uid-matched-student/notifications")
        .document("post-new-found_v1_MATCH_SUGGESTION")
        .get()
        .to_dict()
    )
    assert inbox_doc is not None
    assert inbox_doc["postId"] == "post-new-found"
    assert inbox_doc["type"] == "MATCH_SUGGESTION"
    assert inbox_doc["read"] is False
