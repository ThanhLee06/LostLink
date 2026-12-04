"""
app/worker/handlers/notify_handler.py — FCM data-only dispatch, token lifecycle, and
handle_notify_job event handler for notifyJob.

Security & reliability invariants:
- Recipient UIDs are resolved strictly from server-side Firestore state, never from client input.
- Event integrity (`postId`, `authorId` matching `posts/{postId}.authorId`, `postVersion` matching
  `posts/{postId}.version`, and unexpired `claimToken` lease) is verified before any FCM dispatch.
- Recipient account must exist in `users/{uid}`, be eligible (`@ut.edu.vn`, `isEmailVerified is True`),
  and have `account_states/{uid}` == ACTIVE via `get_account_status(db, uid)`.
- Only `users/{uid}/fcmTokens/{installationId}` documents with `enabled is True`,
  `platform == "android"`, and non-empty string `token` are selected (deduplicated per token).
- Messages are strictly data-only (`messaging.Message(data=..., token=...)` with `notification=None`)
  containing exact 5 string keys (`type`, `postId`, `title`, `body`, `targetUid`) within 4096 bytes.
- Permanent token errors (`UnregisteredError`, `SenderIdMismatchError`, token-specific
  `InvalidArgumentError`) transactionally disable/remove the token iff the stored token still
  matches the failed token (protecting concurrent Android `onNewToken` refreshes).
- Transient FCM/network errors (`UnavailableError`, `InternalError`, `DeadlineExceededError`,
  `ResourceExhaustedError`, `QuotaExceededError`, timeouts) preserve the token, persist partial
  per-device delivery progress (`notifyJob.deliveredInstallations`), and raise a retryable error
  so the job is not prematurely marked DONE.
- Raw FCM tokens are NEVER written to logs.
"""
from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
from dataclasses import dataclass, field
from enum import Enum
import json
import logging
from typing import Any, Callable, Dict, Iterable, List, Optional, Set, Tuple
import warnings

from firebase_admin import exceptions as fb_exceptions
from firebase_admin import messaging
from google.cloud import firestore as _fs
from google.cloud.firestore import Client as FirestoreClient
from google.cloud.firestore_v1 import FieldFilter

from app.core.auth import get_account_status
from app.core.errors import redact_sensitive_text
from app.core.firebase import get_firebase_app
from app.schemas.account import AccountStateStatus
from app.worker.claim import TokenMismatchError, assert_lease_valid, complete_job

logger = logging.getLogger(__name__)

MAX_FCM_DATA_PAYLOAD_BYTES = 4096
ALLOWED_PLATFORM = "android"
_STUDENT_DOMAIN = "@ut.edu.vn"
_REQUIRED_PAYLOAD_KEYS = frozenset({"type", "postId", "title", "body", "targetUid"})
_VALID_EVENT_CHANGE_TYPES = frozenset(
    {"CREATE", "UPDATE", "STATUS", "DELETE", "MODERATION", "BACKFILL"}
)
_IMPORTANT_STATUS_TRANSITIONS = frozenset({"RESOLVED"})
_SEARCH_DEPENDENCY_DEFER_BASE_SECONDS = 30
_SEARCH_DEPENDENCY_DEFER_MAX_SECONDS = 300

_TOKEN_INVALID_ARG_MARKERS = (
    "registration token",
    "registration-token",
    "not a valid fcm registration token",
    "invalid registration",
    "invalid token",
    "malformed token",
    "recipient token",
    "token is not valid",
)

_PAYLOAD_INVALID_ARG_MARKERS = (
    "payload",
    "data must",
    "ttl",
    "priority",
    "collapse_key",
    "restricted_package_name",
)


class NotificationType(str, Enum):
    MATCH_SUGGESTION = "MATCH_SUGGESTION"
    POST_HIDDEN = "POST_HIDDEN"
    POST_STATUS_UPDATED = "POST_STATUS_UPDATED"


class DeliveryOutcome(str, Enum):
    SENT = "SENT"
    SKIPPED_ALREADY_SENT = "SKIPPED_ALREADY_SENT"
    INVALID_TOKEN_CLEANED = "INVALID_TOKEN_CLEANED"
    PAYLOAD_FAILURE = "PAYLOAD_FAILURE"
    TRANSIENT_FAILURE = "TRANSIENT_FAILURE"


@dataclass(frozen=True)
class RecipientDeviceToken:
    uid: str
    installation_id: str
    token: str


@dataclass(frozen=True)
class DeviceDeliveryResult:
    installation_id: str
    outcome: DeliveryOutcome
    message_id: Optional[str] = None
    token_invalidated: bool = False
    error_code: Optional[str] = None


@dataclass
class UserNotificationDispatchResult:
    target_uid: str
    skipped_reason: Optional[str] = None
    device_results: List[DeviceDeliveryResult] = field(default_factory=list)

    @property
    def sent_count(self) -> int:
        return sum(1 for r in self.device_results if r.outcome == DeliveryOutcome.SENT)

    @property
    def already_sent_count(self) -> int:
        return sum(
            1 for r in self.device_results if r.outcome == DeliveryOutcome.SKIPPED_ALREADY_SENT
        )

    @property
    def transient_failure_count(self) -> int:
        return sum(
            1 for r in self.device_results if r.outcome == DeliveryOutcome.TRANSIENT_FAILURE
        )

    @property
    def payload_failure_count(self) -> int:
        return sum(
            1 for r in self.device_results if r.outcome == DeliveryOutcome.PAYLOAD_FAILURE
        )

    @property
    def invalidated_token_count(self) -> int:
        return sum(1 for r in self.device_results if r.token_invalidated)

    @property
    def succeeded_installation_ids(self) -> Set[str]:
        return {
            r.installation_id
            for r in self.device_results
            if r.outcome in (DeliveryOutcome.SENT, DeliveryOutcome.SKIPPED_ALREADY_SENT)
        }

    @property
    def has_retryable_failure(self) -> bool:
        return self.transient_failure_count > 0


@dataclass(frozen=True)
class MatchCandidate:
    """Trusted backend match candidate pointing to an existing postId."""

    matched_post_id: str
    score: Optional[float] = None


@dataclass(frozen=True)
class _PlannedNotification:
    target_uid: str
    notification_type: NotificationType
    post_id: str
    title: str
    body: str


MatchSuggestionProvider = Callable[
    [FirestoreClient, str, Dict[str, Any]],
    Iterable[MatchCandidate],
]


class TransientNotificationError(RuntimeError):
    """Raised when one or more device deliveries failed transiently so the worker schedules a retry."""


def redact_fcm_token(token: Optional[str]) -> str:
    """Return a non-sensitive diagnostic representation of an FCM token without exposing characters."""
    if not isinstance(token, str) or not token.strip():
        return "token(empty)"
    return f"token(present, len={len(token.strip())})"


def _fcm_tokens_collection(db: FirestoreClient, uid: str) -> Any:
    """Resolve `users/{uid}/fcmTokens` collection reference compatibly across real and fake clients."""
    user_ref = db.collection("users").document(uid)
    if hasattr(user_ref, "collection"):
        return user_ref.collection("fcmTokens")
    return db.collection(f"users/{uid}/fcmTokens")


def _is_eligible_user_document(user_data: Optional[Dict[str, Any]]) -> bool:
    """
    Verify recipient user document exists and has mandatory UTH authentication fields:
    - `isEmailVerified` must be strictly `True`
    - Supports both `email` and legacy `e-mail` fields in `users/{uid}`:
      * At least one must be a non-empty string ending with `@ut.edu.vn`.
      * If both `email` and `e-mail` are present, they must both be valid strings and
        match case-insensitively after trimming; any conflict or malformed type rejects the user.
    """
    if not isinstance(user_data, dict):
        return False
    if user_data.get("isEmailVerified") is not True:
        return False

    has_email = "email" in user_data and user_data.get("email") is not None
    has_legacy_email = "e-mail" in user_data and user_data.get("e-mail") is not None

    if not has_email and not has_legacy_email:
        return False

    cleaned_email: Optional[str] = None
    if has_email:
        raw_email = user_data.get("email")
        if not isinstance(raw_email, str) or not raw_email.strip():
            return False
        cleaned_email = raw_email.strip().lower()

    cleaned_legacy: Optional[str] = None
    if has_legacy_email:
        raw_legacy = user_data.get("e-mail")
        if not isinstance(raw_legacy, str) or not raw_legacy.strip():
            return False
        cleaned_legacy = raw_legacy.strip().lower()

    if cleaned_email is not None and cleaned_legacy is not None:
        if cleaned_email != cleaned_legacy:
            return False

    effective_email = cleaned_email if cleaned_email is not None else cleaned_legacy
    if not effective_email:
        return False
    if not effective_email.endswith(_STUDENT_DOMAIN) or len(effective_email) <= len(_STUDENT_DOMAIN):
        return False
    return True


def fetch_active_recipient_tokens_sync(
    db: FirestoreClient,
    target_uid: str,
) -> Tuple[Optional[str], List[RecipientDeviceToken]]:
    """
    Fetch active, deduplicated Android FCM tokens for *target_uid* at
    `users/{target_uid}/fcmTokens/{installationId}`.

    Returns `(skip_reason, tokens)` where `skip_reason` is non-None if the recipient
    is missing, inactive (`DELETING`/`DELETED`), ineligible, or has no active tokens.
    """
    if not isinstance(target_uid, str) or not target_uid.strip():
        return "INVALID_UID", []

    clean_uid = target_uid.strip()

    account_status = get_account_status(db, clean_uid)
    if account_status != AccountStateStatus.ACTIVE:
        logger.info(
            "Skipping FCM token lookup for uid=%s (account_status=%s)",
            clean_uid,
            account_status.value,
        )
        return "ACCOUNT_INACTIVE", []

    user_snap = db.collection("users").document(clean_uid).get()
    if not getattr(user_snap, "exists", False):
        logger.info("Skipping FCM token lookup for uid=%s (user document missing)", clean_uid)
        return "USER_NOT_FOUND", []

    if not _is_eligible_user_document(user_snap.to_dict()):
        logger.info("Skipping FCM token lookup for uid=%s (user profile ineligible)", clean_uid)
        return "USER_INELIGIBLE", []

    col = _fcm_tokens_collection(db, clean_uid)
    snaps = list(col.where(filter=FieldFilter("enabled", "==", True)).stream())
    snaps.sort(key=lambda s: str(getattr(s, "id", "")))

    results: List[RecipientDeviceToken] = []
    seen_tokens: Set[str] = set()

    for snap in snaps:
        installation_id = str(getattr(snap, "id", "") or "").strip()
        if not installation_id:
            continue
        data = snap.to_dict() or {}
        if data.get("enabled") is not True:
            continue
        if data.get("platform") != ALLOWED_PLATFORM:
            continue
        raw_token = data.get("token")
        if not isinstance(raw_token, str):
            continue
        clean_token = raw_token.strip()
        if not clean_token:
            continue
        if clean_token in seen_tokens:
            continue
        seen_tokens.add(clean_token)
        results.append(
            RecipientDeviceToken(
                uid=clean_uid,
                installation_id=installation_id,
                token=clean_token,
            )
        )

    if not results:
        return "NO_ACTIVE_TOKENS", []

    return None, results


def build_fcm_data_payload(
    *,
    notification_type: NotificationType | str,
    post_id: str,
    title: str,
    body: str,
    target_uid: str,
) -> Dict[str, str]:
    """
    Build and validate the canonical 5-field data-only FCM payload dictionary.
    Raises ValueError if any field is invalid, blank, or total size exceeds 4096 bytes.
    """
    if isinstance(notification_type, NotificationType):
        type_str = notification_type.value
    elif isinstance(notification_type, str):
        try:
            type_str = NotificationType(notification_type.strip()).value
        except ValueError as exc:
            raise ValueError(f"Unsupported notification type: {notification_type!r}") from exc
    else:
        raise ValueError("notification_type must be a NotificationType or string.")

    raw_fields = {
        "type": type_str,
        "postId": post_id,
        "title": title,
        "body": body,
        "targetUid": target_uid,
    }

    cleaned: Dict[str, str] = {}
    for key, val in raw_fields.items():
        if not isinstance(val, str):
            raise ValueError(f"FCM payload field {key!r} must be a string.")
        stripped = val.strip()
        if not stripped:
            raise ValueError(f"FCM payload field {key!r} must not be empty.")
        cleaned[key] = stripped

    if set(cleaned.keys()) != _REQUIRED_PAYLOAD_KEYS:
        raise ValueError("FCM payload must contain exact keys: type, postId, title, body, targetUid.")

    encoded_bytes = len(json.dumps(cleaned, ensure_ascii=False).encode("utf-8"))
    if encoded_bytes > MAX_FCM_DATA_PAYLOAD_BYTES:
        raise ValueError(
            f"FCM data payload size ({encoded_bytes} bytes) exceeds {MAX_FCM_DATA_PAYLOAD_BYTES} bytes limit."
        )

    return cleaned


def build_fcm_data_message(
    *,
    token: str,
    notification_type: NotificationType | str,
    post_id: str,
    title: str,
    body: str,
    target_uid: str,
) -> messaging.Message:
    """
    Construct a data-only `firebase_admin.messaging.Message` (with `notification=None`)
    so Android always routes through `LostLinkMessagingService.onMessageReceived` for `targetUid` checks.

    Note: `firebase_admin.messaging.Message.__init__` emits a spurious DeprecationWarning on `token`
    suggesting `fid`, even though FCM HTTP v1 API requires `token` (the registration token, not the
    Firebase Installation ID). We preserve `token=` and suppress only that false-positive warning.
    """
    if not isinstance(token, str) or not token.strip():
        raise ValueError("FCM device token must be a non-empty string.")
    data_payload = build_fcm_data_payload(
        notification_type=notification_type,
        post_id=post_id,
        title=title,
        body=body,
        target_uid=target_uid,
    )
    with warnings.catch_warnings():
        warnings.filterwarnings(
            "ignore",
            message=r".*Message\.token is deprecated.*",
            category=DeprecationWarning,
        )
        return messaging.Message(data=data_payload, token=token.strip())


def _is_token_invalid_argument(exc: BaseException) -> bool:
    """
    Distinguish registration-token InvalidArgumentError from payload InvalidArgumentError.
    Only returns True when there is explicit evidence that the registration token is invalid.
    """
    msg = str(exc).lower()
    if any(marker in msg for marker in _PAYLOAD_INVALID_ARG_MARKERS):
        return False
    return any(marker in msg for marker in _TOKEN_INVALID_ARG_MARKERS)


def classify_fcm_send_error(exc: BaseException) -> Tuple[DeliveryOutcome, str, bool]:
    """
    Classify an exception raised by `firebase_admin.messaging.send`.

    Returns `(outcome, error_code, should_invalidate_token)`:
    - `UnregisteredError` -> (`INVALID_TOKEN_CLEANED`, `"UNREGISTERED"`, `True`)
    - `SenderIdMismatchError` -> (`INVALID_TOKEN_CLEANED`, `"SENDER_ID_MISMATCH"`, `True`)
    - `InvalidArgumentError` (token-related) -> (`INVALID_TOKEN_CLEANED`, `"INVALID_TOKEN_ARGUMENT"`, `True`)
    - `InvalidArgumentError` (payload-related) -> (`PAYLOAD_FAILURE`, `"INVALID_PAYLOAD_ARGUMENT"`, `False`)
    - Transient / network / quota / timeout -> (`TRANSIENT_FAILURE`, `<code_name>`, `False`)
    """
    if isinstance(exc, messaging.UnregisteredError):
        return DeliveryOutcome.INVALID_TOKEN_CLEANED, "UNREGISTERED", True

    if isinstance(exc, messaging.SenderIdMismatchError):
        return DeliveryOutcome.INVALID_TOKEN_CLEANED, "SENDER_ID_MISMATCH", True

    if isinstance(exc, fb_exceptions.InvalidArgumentError):
        if _is_token_invalid_argument(exc):
            return DeliveryOutcome.INVALID_TOKEN_CLEANED, "INVALID_TOKEN_ARGUMENT", True
        return DeliveryOutcome.PAYLOAD_FAILURE, "INVALID_PAYLOAD_ARGUMENT", False

    if isinstance(
        exc,
        (
            fb_exceptions.UnavailableError,
            fb_exceptions.InternalError,
            fb_exceptions.DeadlineExceededError,
            fb_exceptions.ResourceExhaustedError,
            messaging.QuotaExceededError,
            messaging.ThirdPartyAuthError,
            TimeoutError,
            ConnectionError,
        ),
    ):
        return DeliveryOutcome.TRANSIENT_FAILURE, type(exc).__name__.upper(), False

    return DeliveryOutcome.TRANSIENT_FAILURE, type(exc).__name__.upper(), False


def invalidate_stale_token_sync(
    db: FirestoreClient,
    *,
    uid: str,
    installation_id: str,
    failed_token: str,
    delete_document: bool = False,
) -> bool:
    """
    Transactionally disable (`enabled=False`) or delete `users/{uid}/fcmTokens/{installation_id}`
    iff the document still exists and its `token` field matches *failed_token*.

    Protects concurrent Android `onNewToken` refreshes from being overwritten or disabled.
    """
    clean_uid = uid.strip()
    clean_inst = installation_id.strip()
    clean_failed_token = failed_token.strip()
    if not clean_uid or not clean_inst or not clean_failed_token:
        return False

    token_ref = _fcm_tokens_collection(db, clean_uid).document(clean_inst)

    @_fs.transactional
    def _txn(transaction: _fs.Transaction) -> bool:
        snap = token_ref.get(transaction=transaction)
        if not getattr(snap, "exists", False):
            return False
        data = snap.to_dict() or {}
        current_token = data.get("token")
        if not isinstance(current_token, str) or current_token.strip() != clean_failed_token:
            logger.info(
                "Skipped token invalidation for uid=%s installation=%s (token concurrently refreshed)",
                clean_uid,
                clean_inst,
            )
            return False

        if delete_document:
            transaction.delete(token_ref)
        else:
            if data.get("enabled") is False:
                return False
            transaction.update(
                token_ref,
                {
                    "enabled": False,
                    "updatedAt": _fs.SERVER_TIMESTAMP,
                },
            )
        return True

    invalidated = _txn(db.transaction())
    if invalidated:
        logger.info(
            "Invalidated stale FCM token for uid=%s installation=%s (%s)",
            clean_uid,
            clean_inst,
            redact_fcm_token(clean_failed_token),
        )
    return invalidated


def verify_worker_notify_lease_sync(
    db: FirestoreClient,
    *,
    event_id: str,
    claim_token: str,
) -> Dict[str, Any]:
    """
    Verify that `post_events/{event_id}.notifyJob` still holds an active, unexpired lease
    for *claim_token* before performing external FCM sends.
    Returns the authoritative `post_events/{event_id}` dict or raises TokenMismatchError.
    """
    snap = db.collection("post_events").document(event_id).get()
    if not getattr(snap, "exists", False):
        raise TokenMismatchError(f"Event document {event_id} does not exist.")
    data = snap.to_dict() or {}
    job = data.get("notifyJob") or {}
    assert_lease_valid(job, claim_token, event_id=event_id, job_name="notifyJob")
    return data


def _record_partial_delivery_progress_sync(
    db: FirestoreClient,
    *,
    event_id: str,
    claim_token: str,
    delivered_keys: Set[str],
) -> None:
    """
    Persist delivered `uid:installationId` keys inside `post_events/{event_id}.notifyJob`
    under lease verification so retries skip devices that already succeeded.
    """
    if not delivered_keys:
        return
    event_ref = db.collection("post_events").document(event_id)

    @_fs.transactional
    def _txn(transaction: _fs.Transaction) -> None:
        snap = event_ref.get(transaction=transaction)
        if not getattr(snap, "exists", False):
            raise TokenMismatchError(f"Event document {event_id} does not exist.")
        data = snap.to_dict() or {}
        job = data.get("notifyJob") or {}
        assert_lease_valid(job, claim_token, event_id=event_id, job_name="notifyJob")
        existing = {
            str(k).strip()
            for k in (job.get("deliveredInstallations") or ())
            if isinstance(k, str) and str(k).strip()
        }
        merged = sorted(existing | delivered_keys)
        transaction.update(
            event_ref,
            {"notifyJob.deliveredInstallations": merged},
        )

    _txn(db.transaction())


def _finalize_notify_job_sync(
    db: FirestoreClient,
    *,
    event_id: str,
    claim_token: str,
    final_status: str,
) -> None:
    """
    Clean up any temporary `notifyJob.deliveredInstallations` or `notifyJob.deferCount`
    progress fields and atomically complete `notifyJob` as DONE or SKIPPED under lease verification.
    """
    event_ref = db.collection("post_events").document(event_id)

    @_fs.transactional
    def _txn(transaction: _fs.Transaction) -> None:
        snap = event_ref.get(transaction=transaction)
        if not getattr(snap, "exists", False):
            raise TokenMismatchError(f"Event document {event_id} does not exist.")
        data = snap.to_dict() or {}
        job = data.get("notifyJob") or {}
        cleanup_updates: Dict[str, Any] = {}
        if "deliveredInstallations" in job:
            cleanup_updates["notifyJob.deliveredInstallations"] = _fs.DELETE_FIELD
        if "deferCount" in job:
            cleanup_updates["notifyJob.deferCount"] = _fs.DELETE_FIELD
        if cleanup_updates:
            assert_lease_valid(job, claim_token, event_id=event_id, job_name="notifyJob")
            transaction.update(event_ref, cleanup_updates)

    _txn(db.transaction())
    complete_job(db, event_id, "notifyJob", claim_token, final_status)


def _defer_notify_job_waiting_for_search_sync(
    db: FirestoreClient,
    *,
    event_id: str,
    claim_token: str,
    defer_seconds: Optional[int] = None,
) -> datetime:
    """
    Return `notifyJob` from `PROCESSING` to `PENDING` with `nextRetryAt` without incrementing
    `notifyJob.attempts` when `searchJob` (ST32) has not yet completed for a `CREATE`/`UPDATE` event.

    Preserves all 3 retry attempts for actual FCM/network errors while preventing permanent
    `SKIPPED` loss of match notifications and preventing worker busy-loops.
    """
    event_ref = db.collection("post_events").document(event_id)

    @_fs.transactional
    def _txn(transaction: _fs.Transaction) -> datetime:
        snap = event_ref.get(transaction=transaction)
        if not getattr(snap, "exists", False):
            raise TokenMismatchError(f"Event document {event_id} does not exist.")
        data = snap.to_dict() or {}
        job = data.get("notifyJob") or {}
        now = datetime.now(tz=timezone.utc)
        assert_lease_valid(job, claim_token, now=now, event_id=event_id, job_name="notifyJob")

        defer_count = int(job.get("deferCount") or 0) + 1
        if defer_seconds is not None:
            delay = max(1, int(defer_seconds))
        else:
            delay = min(
                _SEARCH_DEPENDENCY_DEFER_BASE_SECONDS * (2 ** min(defer_count - 1, 4)),
                _SEARCH_DEPENDENCY_DEFER_MAX_SECONDS,
            )
        next_retry_at = now + timedelta(seconds=delay)
        transaction.update(
            event_ref,
            {
                "notifyJob.status": "PENDING",
                "notifyJob.claimToken": None,
                "notifyJob.lockOwner": None,
                "notifyJob.lockExpiresAt": None,
                "notifyJob.nextRetryAt": next_retry_at,
                "notifyJob.deferCount": defer_count,
            },
        )
        return next_retry_at

    next_retry = _txn(db.transaction())
    logger.info(
        "notifyJob deferred event=%s until %s (waiting for searchJob completion)",
        event_id,
        next_retry.isoformat(),
    )
    return next_retry


def _is_canonical_event_id(event_id: str, post_id: str, event_version: int) -> bool:
    """
    Verify that `event_id` conforms to the canonical outbox event key `{postId}_v{postVersion}`
    or moderation outbox key `{postId}_v{postVersion}_mod*` / `{postId}_mod*`.
    """
    clean_event_id = str(event_id or "").strip()
    if not clean_event_id or not post_id or event_version < 1:
        return False
    canonical_prefix = f"{post_id}_v{event_version}"
    if clean_event_id == canonical_prefix:
        return True
    if clean_event_id.startswith(f"{canonical_prefix}_"):
        return True
    return False


def _default_fcm_send(message: messaging.Message) -> str:
    """Send a single FCM message using the initialized Firebase Admin app."""
    return str(messaging.send(message, app=get_firebase_app()))


def _default_match_suggestion_provider(
    db: FirestoreClient,
    post_id: str,
    post_data: Dict[str, Any],
) -> List[MatchCandidate]:
    """
    Default match provider integration point for `searchJob` (ST32).

    Note: `searchJob` is currently deferred/unimplemented (`DEFAULT_HANDLERS["searchJob"] is None`).
    Per project rules, we do NOT fabricate a replacement matching algorithm in production.
    If `searchJob` later writes trusted match records to `post_matches/{postId}` (with
    `postVersion == post_data["version"]` and `candidates`), this provider reads them;
    otherwise it returns an empty list (`BLOCKED` on `searchJob`).
    """
    snap = db.collection("post_matches").document(post_id).get()
    if not getattr(snap, "exists", False):
        return []
    match_doc = snap.to_dict() or {}
    if match_doc.get("postVersion") != post_data.get("version"):
        return []
    raw_candidates = match_doc.get("candidates")
    if not isinstance(raw_candidates, list):
        return []
    results: List[MatchCandidate] = []
    for item in raw_candidates:
        if isinstance(item, str) and item.strip():
            results.append(MatchCandidate(matched_post_id=item.strip()))
        elif isinstance(item, dict):
            cand_id = str(item.get("postId") or item.get("matchedPostId") or "").strip()
            if cand_id:
                raw_score = item.get("score")
                score = float(raw_score) if isinstance(raw_score, (int, float)) else None
                results.append(MatchCandidate(matched_post_id=cand_id, score=score))
    return results


def _persist_user_notification_sync(
    db: FirestoreClient,
    *,
    target_uid: str,
    notification_type: NotificationType | str,
    post_id: str,
    title: str,
    body: str,
    event_id: str,
) -> bool:
    """Idempotently persist an in-app notification under users/{uid}/notifications/{event_id}_{type}."""
    type_str = (
        notification_type.value
        if isinstance(notification_type, NotificationType)
        else str(notification_type).strip()
    )
    doc_id = f"{event_id}_{type_str}"
    user_ref = db.collection("users").document(target_uid)
    notif_col = (
        user_ref.collection("notifications")
        if hasattr(user_ref, "collection")
        else db.collection(f"users/{target_uid}/notifications")
    )
    notif_ref = notif_col.document(doc_id)
    snap = notif_ref.get()
    if getattr(snap, "exists", False):
        return False
    notif_ref.set(
        {
            "notificationId": doc_id,
            "type": type_str,
            "postId": post_id,
            "title": title,
            "body": body,
            "eventId": event_id,
            "read": False,
            "createdAt": _fs.SERVER_TIMESTAMP,
        }
    )
    return True


async def send_notification_to_user(
    db: FirestoreClient,
    *,
    target_uid: str,
    notification_type: NotificationType | str,
    post_id: str,
    title: str,
    body: str,
    event_id: Optional[str] = None,
    claim_token: Optional[str] = None,
    already_succeeded_installations: Optional[Iterable[str]] = None,
    send_fn: Optional[Callable[[messaging.Message], str]] = None,
) -> UserNotificationDispatchResult:
    """
    Resolve active Android FCM tokens for *target_uid* and dispatch a data-only notification
    to each eligible device installation.
    """
    if event_id is not None or claim_token is not None:
        if not event_id or not claim_token:
            raise ValueError("Both event_id and claim_token must be provided when checking lease.")
        await asyncio.to_thread(
            verify_worker_notify_lease_sync,
            db,
            event_id=event_id,
            claim_token=claim_token,
        )

    build_fcm_data_payload(
        notification_type=notification_type,
        post_id=post_id,
        title=title,
        body=body,
        target_uid=target_uid,
    )

    skip_reason, device_tokens = await asyncio.to_thread(
        fetch_active_recipient_tokens_sync,
        db,
        target_uid,
    )
    if skip_reason is not None:
        return UserNotificationDispatchResult(
            target_uid=target_uid.strip() if isinstance(target_uid, str) else "",
            skipped_reason=skip_reason,
        )

    effective_send = send_fn or _default_fcm_send
    already_sent_set: Set[str] = {
        inst.strip() for inst in (already_succeeded_installations or ()) if inst and inst.strip()
    }
    results: List[DeviceDeliveryResult] = []

    for device in device_tokens:
        if device.installation_id in already_sent_set:
            results.append(
                DeviceDeliveryResult(
                    installation_id=device.installation_id,
                    outcome=DeliveryOutcome.SKIPPED_ALREADY_SENT,
                )
            )
            continue

        if event_id is not None and claim_token is not None:
            await asyncio.to_thread(
                verify_worker_notify_lease_sync,
                db,
                event_id=event_id,
                claim_token=claim_token,
            )

        msg = build_fcm_data_message(
            token=device.token,
            notification_type=notification_type,
            post_id=post_id,
            title=title,
            body=body,
            target_uid=device.uid,
        )

        try:
            msg_id = await asyncio.to_thread(effective_send, msg)
            results.append(
                DeviceDeliveryResult(
                    installation_id=device.installation_id,
                    outcome=DeliveryOutcome.SENT,
                    message_id=msg_id,
                )
            )
        except Exception as exc:
            outcome, err_code, should_invalidate = classify_fcm_send_error(exc)
            safe_err = redact_sensitive_text(str(exc), max_length=200)
            logger.warning(
                "FCM send failed for uid=%s installation=%s outcome=%s code=%s (%s): %s",
                device.uid,
                device.installation_id,
                outcome.value,
                err_code,
                redact_fcm_token(device.token),
                safe_err,
            )
            invalidated = False
            if should_invalidate:
                invalidated = await asyncio.to_thread(
                    invalidate_stale_token_sync,
                    db,
                    uid=device.uid,
                    installation_id=device.installation_id,
                    failed_token=device.token,
                )
            results.append(
                DeviceDeliveryResult(
                    installation_id=device.installation_id,
                    outcome=outcome,
                    token_invalidated=invalidated,
                    error_code=err_code,
                )
            )

    return UserNotificationDispatchResult(
        target_uid=target_uid.strip(),
        device_results=results,
    )


def _plan_moderation_notification_sync(
    db: FirestoreClient,
    *,
    post_id: str,
    actual_author_id: str,
    post_data: Dict[str, Any],
) -> List[_PlannedNotification]:
    """
    Build notification plan for `changeType == "MODERATION"` by cross-checking
    `posts/{post_id}.moderationStatus` against authoritative `post_moderations/{post_id}`.
    """
    post_mod_status = str(post_data.get("moderationStatus") or "").strip().upper()
    if post_mod_status not in ("HIDDEN", "VISIBLE"):
        return []

    mod_snap = db.collection("post_moderations").document(post_id).get()
    if not getattr(mod_snap, "exists", False):
        logger.warning(
            "notifyJob skipping unverified MODERATION event for post=%s (post_moderations doc missing)",
            post_id,
        )
        return []

    mod_data = mod_snap.to_dict() or {}
    mod_doc_post_id = str(mod_data.get("postId") or post_id).strip()
    mod_doc_author_id = str(mod_data.get("authorId") or "").strip()
    mod_doc_status = str(mod_data.get("moderationStatus") or "").strip().upper()

    if (
        mod_doc_post_id != post_id
        or mod_doc_author_id != actual_author_id
        or mod_doc_status != post_mod_status
    ):
        logger.warning(
            "notifyJob skipping mismatched MODERATION record for post=%s",
            post_id,
        )
        return []

    post_title = str(post_data.get("title") or "Bài viết của bạn").strip() or "Bài viết của bạn"

    if post_mod_status == "HIDDEN":
        reason = str(mod_data.get("reason") or "").strip()
        if not reason:
            logger.warning(
                "notifyJob skipping HIDDEN moderation for post=%s (missing moderation reason)",
                post_id,
            )
            return []
        return [
            _PlannedNotification(
                target_uid=actual_author_id,
                notification_type=NotificationType.POST_HIDDEN,
                post_id=post_id,
                title="Bài viết đã bị ẩn",
                body=f'Bài viết "{post_title}" đã bị ẩn bởi quản trị viên. Lý do: {reason}',
            )
        ]

    return [
        _PlannedNotification(
            target_uid=actual_author_id,
            notification_type=NotificationType.POST_STATUS_UPDATED,
            post_id=post_id,
            title="Bài viết đã được hiển thị lại",
            body=f'Bài viết "{post_title}" của bạn đã được quản trị viên khôi phục hiển thị.',
        )
    ]


def _plan_status_update_notification_sync(
    *,
    post_id: str,
    actual_author_id: str,
    event_version: int,
    event_data: Dict[str, Any],
    post_data: Dict[str, Any],
) -> List[_PlannedNotification]:
    """
    Build notification plan for `changeType == "STATUS"` on important lifecycle transitions.
    """
    if event_version < 2:
        return []

    post_mod_status = str(post_data.get("moderationStatus") or "VISIBLE").strip().upper()
    if post_mod_status != "VISIBLE":
        return []

    current_status = str(post_data.get("status") or "").strip().upper()
    if current_status not in _IMPORTANT_STATUS_TRANSITIONS:
        return []

    prev_status = str(event_data.get("previousStatus") or "").strip().upper()
    if prev_status and prev_status == current_status:
        return []

    post_title = str(post_data.get("title") or "Bài viết của bạn").strip() or "Bài viết của bạn"
    return [
        _PlannedNotification(
            target_uid=actual_author_id,
            notification_type=NotificationType.POST_STATUS_UPDATED,
            post_id=post_id,
            title="Cập nhật trạng thái bài viết",
            body=f'Bài viết "{post_title}" đã được cập nhật sang trạng thái Đã giải quyết.',
        )
    ]


def _plan_match_suggestion_notifications_sync(
    db: FirestoreClient,
    *,
    post_id: str,
    actual_author_id: str,
    post_data: Dict[str, Any],
    match_provider: MatchSuggestionProvider,
) -> List[_PlannedNotification]:
    """
    Build notification plan for `changeType in ("CREATE", "UPDATE")` using trusted backend match
    candidates while verifying source and target post eligibility (`OPEN`, `VISIBLE`, `ACTIVE`,
    distinct owners, complementary types).
    """
    source_status = str(post_data.get("status") or "").strip().upper()
    source_mod = str(post_data.get("moderationStatus") or "").strip().upper()
    if source_status != "OPEN" or source_mod != "VISIBLE":
        return []

    if get_account_status(db, actual_author_id) != AccountStateStatus.ACTIVE:
        return []

    source_type = str(post_data.get("type") or "").strip().upper()
    post_title = str(post_data.get("title") or "Bài viết mới").strip() or "Bài viết mới"

    candidates = list(match_provider(db, post_id, post_data) or ())
    if not candidates:
        return []

    planned: List[_PlannedNotification] = []
    seen_recipients: Set[str] = set()

    for cand in candidates:
        matched_id = str(getattr(cand, "matched_post_id", "") or "").strip()
        if not matched_id or matched_id == post_id:
            continue

        matched_snap = db.collection("posts").document(matched_id).get()
        if not getattr(matched_snap, "exists", False):
            continue

        matched_data = matched_snap.to_dict() or {}
        if str(matched_data.get("status") or "").strip().upper() != "OPEN":
            continue
        if str(matched_data.get("moderationStatus") or "").strip().upper() != "VISIBLE":
            continue

        matched_type = str(matched_data.get("type") or "").strip().upper()
        if source_type in ("LOST", "FOUND") and matched_type in ("LOST", "FOUND"):
            if source_type == matched_type:
                continue

        recipient_uid = str(matched_data.get("authorId") or "").strip()
        if not recipient_uid or recipient_uid == actual_author_id:
            continue
        if recipient_uid in seen_recipients:
            continue

        if get_account_status(db, recipient_uid) != AccountStateStatus.ACTIVE:
            continue

        seen_recipients.add(recipient_uid)
        planned.append(
            _PlannedNotification(
                target_uid=recipient_uid,
                notification_type=NotificationType.MATCH_SUGGESTION,
                post_id=post_id,
                title="Có gợi ý ghép cặp bài viết mới",
                body=f'Tìm thấy bài viết "{post_title}" có thể phù hợp với tin đăng của bạn.',
            )
        )

    return planned


async def handle_notify_job(
    db: FirestoreClient,
    event_id: str,
    event_data: Dict[str, Any],
    claim_token: str,
    *,
    send_fn: Optional[Callable[[messaging.Message], str]] = None,
    match_provider: Optional[MatchSuggestionProvider] = None,
) -> str:
    """
    Worker JobHandler for `notifyJob` inside `post_events/{event_id}`.

    Verifies worker lease, event integrity, post ownership, and version freshness before
    resolving recipients from authoritative Firestore documents and dispatching data-only FCM
    messages.
    """
    persisted_event = await asyncio.to_thread(
        verify_worker_notify_lease_sync,
        db,
        event_id=event_id,
        claim_token=claim_token,
    )

    post_id = str(persisted_event.get("postId") or "").strip()
    event_author_id = str(persisted_event.get("authorId") or "").strip()
    change_type = str(persisted_event.get("changeType") or "").strip().upper()
    raw_event_ver = persisted_event.get("postVersion")
    event_version = (
        raw_event_ver
        if isinstance(raw_event_ver, int)
        and not isinstance(raw_event_ver, bool)
        and raw_event_ver >= 1
        else None
    )

    notify_sub = persisted_event.get("notifyJob") or {}
    delivered_keys: Set[str] = {
        str(k).strip()
        for k in (notify_sub.get("deliveredInstallations") or ())
        if isinstance(k, str) and ":" in str(k)
    }

    if (
        not post_id
        or not event_author_id
        or event_version is None
        or not _is_canonical_event_id(event_id, post_id, event_version)
        or change_type not in _VALID_EVENT_CHANGE_TYPES
        or change_type in ("DELETE", "BACKFILL")
    ):
        await asyncio.to_thread(
            _finalize_notify_job_sync,
            db,
            event_id=event_id,
            claim_token=claim_token,
            final_status="SKIPPED",
        )
        return "SKIPPED"

    post_snap = await asyncio.to_thread(
        lambda: db.collection("posts").document(post_id).get()
    )
    if not getattr(post_snap, "exists", False):
        await asyncio.to_thread(
            _finalize_notify_job_sync,
            db,
            event_id=event_id,
            claim_token=claim_token,
            final_status="SKIPPED",
        )
        return "SKIPPED"

    post_data = post_snap.to_dict() or {}
    actual_author_id = str(post_data.get("authorId") or "").strip()
    if not actual_author_id or actual_author_id != event_author_id:
        logger.warning(
            "notifyJob refused forged/mismatched authorId for event=%s post=%s (event=%s actual=%s)",
            event_id,
            post_id,
            event_author_id,
            actual_author_id,
        )
        await asyncio.to_thread(
            _finalize_notify_job_sync,
            db,
            event_id=event_id,
            claim_token=claim_token,
            final_status="SKIPPED",
        )
        return "SKIPPED"

    raw_post_ver = post_data.get("version")
    actual_version = (
        raw_post_ver
        if isinstance(raw_post_ver, int)
        and not isinstance(raw_post_ver, bool)
        and raw_post_ver >= 1
        else None
    )
    if actual_version is None or event_version != actual_version:
        logger.info(
            "notifyJob skipping stale/mismatched version for event=%s post=%s (event_v=%s post_v=%s)",
            event_id,
            post_id,
            event_version,
            actual_version,
        )
        await asyncio.to_thread(
            _finalize_notify_job_sync,
            db,
            event_id=event_id,
            claim_token=claim_token,
            final_status="SKIPPED",
        )
        return "SKIPPED"

    effective_match_provider = match_provider or _default_match_suggestion_provider

    if change_type == "MODERATION":
        planned = await asyncio.to_thread(
            _plan_moderation_notification_sync,
            db,
            post_id=post_id,
            actual_author_id=actual_author_id,
            post_data=post_data,
        )
    elif change_type == "STATUS":
        planned = await asyncio.to_thread(
            _plan_status_update_notification_sync,
            post_id=post_id,
            actual_author_id=actual_author_id,
            event_version=event_version,
            event_data=persisted_event,
            post_data=post_data,
        )
    elif change_type in ("CREATE", "UPDATE"):
        search_sub = persisted_event.get("searchJob")
        search_status = (
            str(search_sub.get("status") or "").strip().upper()
            if isinstance(search_sub, dict)
            else ""
        )
        if match_provider is None and search_status in ("PENDING", "PROCESSING"):
            source_status = str(post_data.get("status") or "").strip().upper()
            source_mod = str(post_data.get("moderationStatus") or "").strip().upper()
            if (
                source_status == "OPEN"
                and source_mod == "VISIBLE"
                and await asyncio.to_thread(get_account_status, db, actual_author_id)
                == AccountStateStatus.ACTIVE
            ):
                match_snap = await asyncio.to_thread(
                    lambda: db.collection("post_matches").document(post_id).get()
                )
                has_ready_matches = (
                    getattr(match_snap, "exists", False)
                    and (match_snap.to_dict() or {}).get("postVersion") == actual_version
                )
                if not has_ready_matches:
                    await asyncio.to_thread(
                        _defer_notify_job_waiting_for_search_sync,
                        db,
                        event_id=event_id,
                        claim_token=claim_token,
                    )
                    return "DEFERRED"

        planned = await asyncio.to_thread(
            _plan_match_suggestion_notifications_sync,
            db,
            post_id=post_id,
            actual_author_id=actual_author_id,
            post_data=post_data,
            match_provider=effective_match_provider,
        )
    else:
        planned = []

    if not planned:
        await asyncio.to_thread(
            _finalize_notify_job_sync,
            db,
            event_id=event_id,
            claim_token=claim_token,
            final_status="SKIPPED",
        )
        return "SKIPPED"

    sent_or_already_delivered = False
    has_transient_error = False

    for item in planned:
        already_for_uid = {
            key.split(":", 1)[1]
            for key in delivered_keys
            if key.startswith(f"{item.target_uid}:")
        }
        dispatch_res = await send_notification_to_user(
            db,
            target_uid=item.target_uid,
            notification_type=item.notification_type,
            post_id=item.post_id,
            title=item.title,
            body=item.body,
            event_id=event_id,
            claim_token=claim_token,
            already_succeeded_installations=already_for_uid,
            send_fn=send_fn,
        )
        if dispatch_res.skipped_reason in (None, "NO_ACTIVE_TOKENS"):
            await asyncio.to_thread(
                _persist_user_notification_sync,
                db,
                target_uid=item.target_uid,
                notification_type=item.notification_type,
                post_id=item.post_id,
                title=item.title,
                body=item.body,
                event_id=event_id,
            )

        new_keys = {
            f"{item.target_uid}:{inst_id}"
            for inst_id in dispatch_res.succeeded_installation_ids
        }
        if new_keys - delivered_keys:
            delivered_keys |= new_keys
            await asyncio.to_thread(
                _record_partial_delivery_progress_sync,
                db,
                event_id=event_id,
                claim_token=claim_token,
                delivered_keys=delivered_keys,
            )

        if dispatch_res.sent_count > 0 or dispatch_res.already_sent_count > 0:
            sent_or_already_delivered = True
        if dispatch_res.has_retryable_failure:
            has_transient_error = True

    if has_transient_error:
        raise TransientNotificationError(
            f"Transient FCM delivery failure while processing {event_id}; retry required."
        )

    final_status = "DONE" if sent_or_already_delivered else "SKIPPED"
    await asyncio.to_thread(
        _finalize_notify_job_sync,
        db,
        event_id=event_id,
        claim_token=claim_token,
        final_status=final_status,
    )
    return final_status
