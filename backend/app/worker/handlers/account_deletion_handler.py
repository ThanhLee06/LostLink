from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
import logging
from typing import Any, Dict, List, Optional, Set, Tuple
import uuid

import firebase_admin.auth as fb_auth
from google.cloud import firestore as _fs
from google.cloud.firestore import Client as FirestoreClient
from google.cloud.firestore_v1 import FieldFilter

from app.core.config import Settings, get_settings
from app.core.errors import redact_sensitive_text
from app.schemas.account import (
    AccountStateStatus,
    DeletionRequestStatus,
    DeletionStepStatus,
)
from app.schemas.media import MediaAssetStatus
from app.services import media_service as _media_service
from app.services.account_deletion_service import (
    STEP_POSTS_HIDDEN,
    STEP_SESSIONS_REVOKED,
    _step_done,
)
from app.services.media_service import delete_cloudinary_asset
from app.worker.claim import (
    MAX_ATTEMPTS,
    ClaimError,
    TokenMismatchError,
    assert_lease_valid,
)

logger = logging.getLogger(__name__)

STEP_MEDIA_CLEANED = "mediaCleaned"
STEP_LEGACY_MEDIA_AUDIT = "legacyMediaAudit"
STEP_POSTS_PURGED = "postsPurged"
STEP_USER_DATA_PURGED = "userDataPurged"
STEP_AUTH_DELETED = "authDeleted"

_BACKOFF_BASE_SECONDS = 30
_MAX_ERROR_LENGTH = 500
_ELIGIBLE_REQUEST_STATUSES = frozenset(
    {
        DeletionRequestStatus.QUEUED.value,
        DeletionRequestStatus.CLEANING.value,
    }
)
_IMPORTED_DELETE_CLOUDINARY_ASSET = delete_cloudinary_asset


def _now_utc() -> datetime:
    return datetime.now(tz=timezone.utc)


def _to_utc(value: Any) -> Optional[datetime]:
    if not isinstance(value, datetime):
        return None
    if value.tzinfo is None:
        return value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc)


def _doc_subcollection(
    db: FirestoreClient, parent_collection: str, doc_id: str, subcollection: str
) -> Any:
    parent_ref = db.collection(parent_collection).document(doc_id)
    if hasattr(parent_ref, "collection"):
        return parent_ref.collection(subcollection)
    return db.collection(f"{parent_collection}/{doc_id}/{subcollection}")


async def _call_delete_cloudinary_asset(public_id: str, settings: Settings) -> bool:
    if delete_cloudinary_asset is not _IMPORTED_DELETE_CLOUDINARY_ASSET:
        return await delete_cloudinary_asset(public_id, settings)
    return await _media_service.delete_cloudinary_asset(public_id, settings)


def _lock_steps_ready(data: Dict[str, Any]) -> bool:
    steps = data.get("steps") or {}
    return _step_done(steps, STEP_POSTS_HIDDEN) and _step_done(
        steps, STEP_SESSIONS_REVOKED
    )


def _is_recoverable_cloudinary_config_failure(data: Dict[str, Any]) -> bool:
    if str(data.get("status") or "") != DeletionRequestStatus.FAILED.value:
        return False
    if not _lock_steps_ready(data):
        return False
    steps = data.get("steps") or {}
    if _step_done(steps, STEP_AUTH_DELETED):
        return False
    media_step = steps.get(STEP_MEDIA_CLEANED)
    if not isinstance(media_step, dict):
        return False
    if media_step.get("status") != DeletionStepStatus.FAILED.value:
        return False
    job = data.get("cleanupJob") or {}
    combined_err = (
        f"{media_step.get('lastError') or ''} {job.get('lastError') or ''}".lower()
    )
    return "cloudinary" in combined_err and "credentials" in combined_err


def query_candidate_deletion_uids(
    db: FirestoreClient,
    *,
    limit: int,
    now: Optional[datetime] = None,
) -> List[str]:
    if limit <= 0:
        return []

    eff_now = now or _now_utc()
    col = db.collection("deletion_requests")
    max_scan = max(limit * 20, 100)

    pending_candidates: List[Tuple[datetime, str]] = []
    seen: Set[str] = set()
    pending_snaps = list(
        col.where(filter=FieldFilter("cleanupJob.status", "==", "PENDING"))
        .limit(max_scan)
        .stream()
    )
    for snap in pending_snaps:
        data = snap.to_dict() or {}
        if str(data.get("status") or "") not in _ELIGIBLE_REQUEST_STATUSES:
            continue
        if not _lock_steps_ready(data):
            continue
        job = data.get("cleanupJob")
        if not isinstance(job, dict):
            continue
        next_retry_at = _to_utc(job.get("nextRetryAt"))
        if next_retry_at is not None and next_retry_at > eff_now:
            continue
        created_at = _to_utc(data.get("createdAt")) or datetime.min.replace(
            tzinfo=timezone.utc
        )
        pending_candidates.append((created_at, snap.id))
        seen.add(snap.id)

    pending_candidates.sort(key=lambda item: (item[0], item[1]))
    results: List[str] = [uid for _, uid in pending_candidates[:limit]]
    if len(results) >= limit:
        return results

    expired_candidates: List[Tuple[datetime, str]] = []
    processing_snaps = list(
        col.where(filter=FieldFilter("cleanupJob.status", "==", "PROCESSING"))
        .limit(max_scan)
        .stream()
    )
    for snap in processing_snaps:
        if snap.id in seen:
            continue
        data = snap.to_dict() or {}
        if str(data.get("status") or "") not in _ELIGIBLE_REQUEST_STATUSES:
            continue
        if not _lock_steps_ready(data):
            continue
        job = data.get("cleanupJob")
        if not isinstance(job, dict):
            continue
        lock_expires_at = _to_utc(job.get("lockExpiresAt"))
        if lock_expires_at is None or lock_expires_at > eff_now:
            continue
        expired_candidates.append((lock_expires_at, snap.id))
        seen.add(snap.id)

    expired_candidates.sort(key=lambda item: (item[0], item[1]))
    remaining = limit - len(results)
    results.extend(uid for _, uid in expired_candidates[:remaining])
    if len(results) >= limit:
        return results

    recoverable_failed: List[Tuple[datetime, str]] = []
    failed_snaps = list(
        col.where(filter=FieldFilter("cleanupJob.status", "==", "FAILED"))
        .limit(max_scan)
        .stream()
    )
    for snap in failed_snaps:
        if snap.id in seen:
            continue
        data = snap.to_dict() or {}
        if not _is_recoverable_cloudinary_config_failure(data):
            continue
        created_at = _to_utc(data.get("createdAt")) or datetime.min.replace(
            tzinfo=timezone.utc
        )
        recoverable_failed.append((created_at, snap.id))
        seen.add(snap.id)

    recoverable_failed.sort(key=lambda item: (item[0], item[1]))
    remaining = limit - len(results)
    results.extend(uid for _, uid in recoverable_failed[:remaining])
    return results


def claim_deletion_cleanup_job(
    db: FirestoreClient,
    uid: str,
    worker_id: str,
    lease_seconds: int = 60,
    max_attempts: int = MAX_ATTEMPTS,
) -> str:
    req_ref = db.collection("deletion_requests").document(uid)

    @_fs.transactional
    def _txn(transaction: _fs.Transaction) -> Tuple[bool, str]:
        snap = req_ref.get(transaction=transaction)
        if not snap.exists:
            raise ClaimError(f"Deletion request {uid} does not exist.")

        data = snap.to_dict() or {}
        req_status = str(data.get("status") or "")
        recoverable_failed = _is_recoverable_cloudinary_config_failure(data)
        if req_status not in _ELIGIBLE_REQUEST_STATUSES and not recoverable_failed:
            raise ClaimError(
                f"Deletion request {uid} is not claimable (status={req_status})."
            )
        if not _lock_steps_ready(data):
            raise ClaimError(f"Deletion request {uid} lock phase is incomplete.")

        job = data.get("cleanupJob")
        if not isinstance(job, dict):
            raise ClaimError(f"Deletion request {uid} is missing cleanupJob map.")

        job_status = str(job.get("status") or "")
        attempts = int(job.get("attempts") or 0)
        now = _now_utc()

        if job_status == "PENDING":
            if attempts >= max_attempts:
                transaction.update(
                    req_ref,
                    {
                        "status": DeletionRequestStatus.FAILED.value,
                        "cleanupJob.status": "FAILED",
                        "cleanupJob.claimToken": None,
                        "cleanupJob.lockOwner": None,
                        "cleanupJob.lockExpiresAt": None,
                        "cleanupJob.nextRetryAt": None,
                        "cleanupJob.lastError": job.get("lastError")
                        or "Max attempts reached.",
                        "updatedAt": _fs.SERVER_TIMESTAMP,
                    },
                )
                return False, f"cleanupJob for {uid} reached max attempts."

            next_retry_at = _to_utc(job.get("nextRetryAt"))
            if next_retry_at is not None and now < next_retry_at:
                raise ClaimError(
                    f"cleanupJob for {uid} is PENDING until {next_retry_at.isoformat()}."
                )
            new_attempts = attempts

        elif job_status == "PROCESSING":
            lock_expires_at = _to_utc(job.get("lockExpiresAt"))
            if lock_expires_at is None or now < lock_expires_at:
                raise ClaimError(
                    f"cleanupJob for {uid} is actively PROCESSING."
                )
            new_attempts = attempts + 1
            if new_attempts >= max_attempts:
                transaction.update(
                    req_ref,
                    {
                        "status": DeletionRequestStatus.FAILED.value,
                        "cleanupJob.status": "FAILED",
                        "cleanupJob.attempts": new_attempts,
                        "cleanupJob.claimToken": None,
                        "cleanupJob.lockOwner": None,
                        "cleanupJob.lockExpiresAt": None,
                        "cleanupJob.nextRetryAt": None,
                        "cleanupJob.lastError": "Max attempts reached after expired worker lease.",
                        "updatedAt": _fs.SERVER_TIMESTAMP,
                    },
                )
                return (
                    False,
                    f"cleanupJob for {uid} exceeded max attempts after expired lease.",
                )
        elif (
            req_status == DeletionRequestStatus.FAILED.value
            and job_status == "FAILED"
            and recoverable_failed
        ):
            new_attempts = 0
        else:
            raise ClaimError(
                f"cleanupJob for {uid} is not claimable (status={job_status})."
            )

        claim_token = str(uuid.uuid4())
        new_expires = now + timedelta(seconds=lease_seconds)

        transaction.update(
            req_ref,
            {
                "status": DeletionRequestStatus.CLEANING.value,
                "cleanupJob.status": "PROCESSING",
                "cleanupJob.attempts": new_attempts,
                "cleanupJob.claimToken": claim_token,
                "cleanupJob.lockOwner": worker_id,
                "cleanupJob.lockExpiresAt": new_expires,
                "cleanupJob.nextRetryAt": None,
                "updatedAt": _fs.SERVER_TIMESTAMP,
            },
        )
        return True, claim_token

    claimed, payload = _txn(db.transaction())
    if not claimed:
        raise ClaimError(payload)
    return payload


def complete_deletion_cleanup_job(
    db: FirestoreClient,
    uid: str,
    claim_token: str,
) -> None:
    req_ref = db.collection("deletion_requests").document(uid)
    acct_ref = db.collection("account_states").document(uid)

    @_fs.transactional
    def _txn(transaction: _fs.Transaction) -> None:
        snap = req_ref.get(transaction=transaction)
        if not snap.exists:
            raise TokenMismatchError(f"Deletion request {uid} does not exist.")
        data = snap.to_dict() or {}
        job = data.get("cleanupJob") or {}
        assert_lease_valid(
            job, claim_token, now=_now_utc(), event_id=uid, job_name="cleanupJob"
        )

        now_marker = _fs.SERVER_TIMESTAMP
        transaction.set(
            acct_ref,
            {
                "status": AccountStateStatus.DELETED.value,
                "deletedAt": now_marker,
                "updatedAt": now_marker,
            },
            merge=True,
        )
        transaction.update(
            req_ref,
            {
                "status": DeletionRequestStatus.COMPLETED.value,
                "cleanupJob.status": "DONE",
                "cleanupJob.claimToken": None,
                "cleanupJob.lockOwner": None,
                "cleanupJob.lockExpiresAt": None,
                "cleanupJob.nextRetryAt": None,
                "cleanupJob.lastError": None,
                "completedAt": now_marker,
                "updatedAt": now_marker,
            },
        )

    _txn(db.transaction())


def defer_deletion_media_reconciliation(
    db: FirestoreClient,
    uid: str,
    claim_token: str,
    *,
    pending_count: int,
    error_message: str,
    retry_delay_seconds: int = 60,
) -> None:
    """Defer final deletion completion while tracked Cloudinary assets await retry."""
    req_ref = db.collection("deletion_requests").document(uid)

    @_fs.transactional
    def _txn(transaction: _fs.Transaction) -> None:
        snap = req_ref.get(transaction=transaction)
        if not snap.exists:
            raise TokenMismatchError(f"Deletion request {uid} does not exist.")
        data = snap.to_dict() or {}
        job = data.get("cleanupJob") or {}
        now = _now_utc()
        assert_lease_valid(
            job, claim_token, now=now, event_id=uid, job_name="cleanupJob"
        )
        msg = redact_sensitive_text(
            f"Deferred media cleanup ({pending_count} asset(s) pending): {error_message}",
            max_length=_MAX_ERROR_LENGTH,
        )
        transaction.update(
            req_ref,
            {
                "status": DeletionRequestStatus.CLEANING.value,
                "cleanupJob.status": "PENDING",
                "cleanupJob.claimToken": None,
                "cleanupJob.lockOwner": None,
                "cleanupJob.lockExpiresAt": None,
                "cleanupJob.nextRetryAt": now + timedelta(seconds=retry_delay_seconds),
                "cleanupJob.lastError": msg,
                "updatedAt": _fs.SERVER_TIMESTAMP,
            },
        )

    _txn(db.transaction())


def fail_deletion_cleanup_job(
    db: FirestoreClient,
    uid: str,
    claim_token: str,
    error_message: str,
    max_attempts: int = MAX_ATTEMPTS,
) -> None:
    req_ref = db.collection("deletion_requests").document(uid)

    @_fs.transactional
    def _txn(transaction: _fs.Transaction) -> None:
        snap = req_ref.get(transaction=transaction)
        if not snap.exists:
            logger.warning("fail_deletion_cleanup_job: request %s not found", uid)
            return

        data = snap.to_dict() or {}
        job = data.get("cleanupJob") or {}
        now = _now_utc()
        try:
            assert_lease_valid(
                job, claim_token, now=now, event_id=uid, job_name="cleanupJob"
            )
        except TokenMismatchError:
            logger.warning(
                "fail_deletion_cleanup_job: stale/expired lease for %s — ignoring",
                uid,
            )
            return

        attempts = int(job.get("attempts") or 0) + 1
        truncated_error = (
            redact_sensitive_text(error_message, max_length=_MAX_ERROR_LENGTH)
            or "Unknown cleanup worker error"
        )

        updates: Dict[str, Any] = {
            "cleanupJob.attempts": attempts,
            "cleanupJob.lastError": truncated_error,
            "cleanupJob.claimToken": None,
            "cleanupJob.lockOwner": None,
            "cleanupJob.lockExpiresAt": None,
            "updatedAt": _fs.SERVER_TIMESTAMP,
        }
        if attempts >= max_attempts:
            updates["status"] = DeletionRequestStatus.FAILED.value
            updates["cleanupJob.status"] = "FAILED"
            updates["cleanupJob.nextRetryAt"] = None
        else:
            backoff_seconds = _BACKOFF_BASE_SECONDS * (2 ** (attempts - 1))
            updates["status"] = DeletionRequestStatus.QUEUED.value
            updates["cleanupJob.status"] = "PENDING"
            updates["cleanupJob.nextRetryAt"] = now + timedelta(seconds=backoff_seconds)

        transaction.update(req_ref, updates)

    _txn(db.transaction())


def _record_cleanup_step(
    db: FirestoreClient,
    uid: str,
    step: str,
    *,
    ok: bool,
    error: Optional[str] = None,
    extra: Optional[Dict[str, Any]] = None,
) -> None:
    updates: Dict[str, Any] = {
        f"steps.{step}.status": (
            DeletionStepStatus.DONE if ok else DeletionStepStatus.FAILED
        ).value,
        f"steps.{step}.completedAt": _fs.SERVER_TIMESTAMP if ok else None,
        f"steps.{step}.lastError": None
        if ok
        else redact_sensitive_text(error or "", max_length=300),
        "updatedAt": _fs.SERVER_TIMESTAMP,
    }
    for key, value in (extra or {}).items():
        updates[f"steps.{step}.{key}"] = value
    db.collection("deletion_requests").document(uid).update(updates)


def _extract_legacy_urls(
    post_snaps: List[Any],
    tracked_urls: Set[str],
) -> List[Dict[str, str]]:
    legacy_urls: List[Dict[str, str]] = []
    seen_pairs: Set[Tuple[str, str]] = set()
    for snap in post_snaps:
        data = snap.to_dict() or {}
        candidates: List[str] = []
        raw_url = data.get("imageUrl")
        if isinstance(raw_url, str) and raw_url.strip():
            candidates.append(raw_url.strip())
        raw_images = data.get("images")
        if isinstance(raw_images, list):
            for entry in raw_images:
                if isinstance(entry, str) and entry.strip():
                    candidates.append(entry.strip())
        for url in candidates:
            if not url.startswith(("https://", "http://")):
                continue
            if url in tracked_urls:
                continue
            pair = (snap.id, url)
            if pair in seen_pairs:
                continue
            seen_pairs.add(pair)
            legacy_urls.append({"postId": snap.id, "url": url})
    return legacy_urls


async def _run_media_cleanup_step(
    db: FirestoreClient,
    uid: str,
    settings: Settings,
    existing_steps: Optional[Dict[str, Any]] = None,
) -> Tuple[int, List[Dict[str, str]], Optional[str]]:
    def _load_media_and_posts() -> Tuple[List[Any], List[Any]]:
        post_snaps = list(
            db.collection("posts")
            .where(filter=FieldFilter("authorId", "==", uid))
            .stream()
        )
        asset_snaps = list(
            db.collection("media_assets")
            .where(filter=FieldFilter("ownerUid", "==", uid))
            .stream()
        )
        return post_snaps, asset_snaps

    post_snaps, asset_snaps = await asyncio.to_thread(_load_media_and_posts)
    audit_already_done = _step_done(existing_steps or {}, STEP_LEGACY_MEDIA_AUDIT)
    legacy_urls: List[Dict[str, str]] = []
    if not audit_already_done:
        tracked_urls: Set[str] = set()
        for snap in asset_snaps:
            secure_url = str((snap.to_dict() or {}).get("secureUrl") or "").strip()
            if secure_url:
                tracked_urls.add(secure_url)
        legacy_urls = _extract_legacy_urls(post_snaps, tracked_urls)

    deleted_count = 0
    pending_assets: List[Dict[str, str]] = []
    last_error: Optional[str] = None
    now = _now_utc()

    for snap in asset_snaps:
        asset_data = snap.to_dict() or {}
        if asset_data.get("status") == MediaAssetStatus.DELETED.value:
            deleted_count += 1
            continue

        public_id = str(asset_data.get("cloudinaryPublicId") or "").strip()
        if not public_id:
            await asyncio.to_thread(
                snap.reference.update,
                {
                    "status": MediaAssetStatus.DELETED.value,
                    "cleanupPending": False,
                    "nextCleanupAt": None,
                    "lastCleanupError": None,
                    "deletedAt": _fs.SERVER_TIMESTAMP,
                },
            )
            deleted_count += 1
            continue

        try:
            await _call_delete_cloudinary_asset(public_id, settings)
        except Exception as exc:
            redacted = redact_sensitive_text(
                f"{type(exc).__name__}: {exc}", max_length=300
            )
            last_error = redacted
            next_attempts = int(asset_data.get("cleanupAttempts") or 0) + 1
            await asyncio.to_thread(
                snap.reference.update,
                {
                    "status": MediaAssetStatus.DELETING.value,
                    "cleanupPending": True,
                    "cleanupReason": "ACCOUNT_DELETED",
                    "deletionRequestUid": uid,
                    "cleanupAttempts": next_attempts,
                    "nextCleanupAt": now + timedelta(seconds=60),
                    "lastCleanupError": redacted,
                    "updatedAt": _fs.SERVER_TIMESTAMP,
                },
            )
            pending_assets.append(
                {
                    "assetId": snap.id,
                    "postId": str(asset_data.get("postId") or ""),
                    "cloudinaryPublicId": public_id,
                    "secureUrl": str(asset_data.get("secureUrl") or ""),
                    "ownerUid": uid,
                }
            )
            logger.warning(
                "Deferred account-deletion media cleanup for uid=%s asset=%s (%s)",
                uid,
                snap.id,
                redacted,
            )
        else:
            await asyncio.to_thread(
                snap.reference.update,
                {
                    "status": MediaAssetStatus.DELETED.value,
                    "cleanupPending": False,
                    "nextCleanupAt": None,
                    "lastCleanupError": None,
                    "deletedAt": _fs.SERVER_TIMESTAMP,
                },
            )
            deleted_count += 1

    def _save_media_steps() -> None:
        if not audit_already_done:
            _record_cleanup_step(
                db,
                uid,
                STEP_LEGACY_MEDIA_AUDIT,
                ok=True,
                extra={"count": len(legacy_urls), "legacyUrls": legacy_urls},
            )
        if pending_assets:
            db.collection("deletion_requests").document(uid).update(
                {
                    f"steps.{STEP_MEDIA_CLEANED}.status": DeletionStepStatus.PENDING.value,
                    f"steps.{STEP_MEDIA_CLEANED}.deletedCount": deleted_count,
                    f"steps.{STEP_MEDIA_CLEANED}.pendingCount": len(pending_assets),
                    f"steps.{STEP_MEDIA_CLEANED}.pendingAssets": pending_assets,
                    f"steps.{STEP_MEDIA_CLEANED}.completedAt": None,
                    f"steps.{STEP_MEDIA_CLEANED}.lastError": redact_sensitive_text(
                        last_error or "", max_length=300
                    ),
                    "updatedAt": _fs.SERVER_TIMESTAMP,
                }
            )
        else:
            _record_cleanup_step(
                db,
                uid,
                STEP_MEDIA_CLEANED,
                ok=True,
                extra={
                    "deletedCount": deleted_count,
                    "pendingCount": 0,
                    "pendingAssets": [],
                },
            )

    await asyncio.to_thread(_save_media_steps)
    return deleted_count, pending_assets, last_error


def _purge_posts_sync(db: FirestoreClient, uid: str) -> int:
    post_snaps = list(
        db.collection("posts")
        .where(filter=FieldFilter("authorId", "==", uid))
        .stream()
    )
    purged = 0
    for snap in post_snaps:
        post_id = snap.id
        db.collection("post_tombstones").document(post_id).set(
            {
                "postId": post_id,
                "authorId": uid,
                "reason": "ACCOUNT_DELETED",
                "deletedAt": _fs.SERVER_TIMESTAMP,
            },
            merge=True,
        )
        for col_name in ("post_embeddings", "post_moderations", "post_matches"):
            ref = db.collection(col_name).document(post_id)
            if getattr(ref.get(), "exists", False):
                ref.delete()
        for field in ("lostPostId", "foundPostId"):
            match_snaps = list(
                db.collection("match_suggestions")
                .where(filter=FieldFilter(field, "==", post_id))
                .stream()
            )
            for match_snap in match_snaps:
                if (match_snap.to_dict() or {}).get("status") != "STALE":
                    match_snap.reference.update(
                        {"status": "STALE", "updatedAt": _fs.SERVER_TIMESTAMP}
                    )
        snap.reference.delete()
        purged += 1

    res_snaps = list(
        db.collection("post_reservations")
        .where(filter=FieldFilter("ownerUid", "==", uid))
        .stream()
    )
    for res_snap in res_snaps:
        res_snap.reference.delete()

    _record_cleanup_step(
        db,
        uid,
        STEP_POSTS_PURGED,
        ok=True,
        extra={"deletedCount": purged},
    )
    return purged


def _purge_user_data_sync(db: FirestoreClient, uid: str) -> None:
    for sub in ("fcmTokens", "savedPosts", "notifications"):
        sub_col = _doc_subcollection(db, "users", uid, sub)
        for doc in list(sub_col.stream()):
            doc.reference.delete()

    saved_items_col = _doc_subcollection(db, "saved_posts", uid, "items")
    for doc in list(saved_items_col.stream()):
        doc.reference.delete()

    saved_root = db.collection("saved_posts").document(uid)
    if getattr(saved_root.get(), "exists", False):
        saved_root.delete()

    user_ref = db.collection("users").document(uid)
    if getattr(user_ref.get(), "exists", False):
        user_ref.delete()

    _record_cleanup_step(db, uid, STEP_USER_DATA_PURGED, ok=True)


def _delete_auth_user_sync(uid: str) -> None:
    try:
        fb_auth.delete_user(uid)
    except fb_auth.UserNotFoundError:
        logger.info("delete_user: auth user already removed for uid=%s", uid)


async def handle_account_deletion_job(
    db: FirestoreClient,
    uid: str,
    claim_token: str,
) -> str:
    """Execute Phase 2 cleanup steps for a claimed `deletion_requests/{uid}` job."""
    settings = get_settings()

    def _read_and_assert() -> Dict[str, Any]:
        snap = db.collection("deletion_requests").document(uid).get()
        if not snap.exists:
            raise TokenMismatchError(f"Deletion request {uid} does not exist.")
        data = snap.to_dict() or {}
        job = data.get("cleanupJob") or {}
        assert_lease_valid(
            job, claim_token, now=_now_utc(), event_id=uid, job_name="cleanupJob"
        )
        return data

    data = await asyncio.to_thread(_read_and_assert)
    steps = dict(data.get("steps") or {})

    pending_assets: List[Dict[str, str]] = []
    media_error: Optional[str] = None
    if not _step_done(steps, STEP_MEDIA_CLEANED):
        _, pending_assets, media_error = await _run_media_cleanup_step(
            db, uid, settings, steps
        )

    if not _step_done(steps, STEP_POSTS_PURGED):
        try:
            await asyncio.to_thread(_purge_posts_sync, db, uid)
        except Exception as exc:
            await asyncio.to_thread(
                _record_cleanup_step,
                db,
                uid,
                STEP_POSTS_PURGED,
                ok=False,
                error=f"{type(exc).__name__}: {exc}",
            )
            raise

    if not _step_done(steps, STEP_USER_DATA_PURGED):
        try:
            await asyncio.to_thread(_purge_user_data_sync, db, uid)
        except Exception as exc:
            await asyncio.to_thread(
                _record_cleanup_step,
                db,
                uid,
                STEP_USER_DATA_PURGED,
                ok=False,
                error=f"{type(exc).__name__}: {exc}",
            )
            raise

    if not _step_done(steps, STEP_AUTH_DELETED):
        try:
            await asyncio.to_thread(_delete_auth_user_sync, uid)
            await asyncio.to_thread(
                _record_cleanup_step, db, uid, STEP_AUTH_DELETED, ok=True
            )
        except Exception as exc:
            await asyncio.to_thread(
                _record_cleanup_step,
                db,
                uid,
                STEP_AUTH_DELETED,
                ok=False,
                error=f"{type(exc).__name__}: {exc}",
            )
            raise

    if pending_assets:
        await asyncio.to_thread(
            defer_deletion_media_reconciliation,
            db,
            uid,
            claim_token,
            pending_count=len(pending_assets),
            error_message=media_error or "Pending Cloudinary cleanup",
        )
        logger.info(
            "Deferred final completion for uid=%s (%d Cloudinary asset(s) pending)",
            uid,
            len(pending_assets),
        )
        return "DEFERRED"

    await asyncio.to_thread(complete_deletion_cleanup_job, db, uid, claim_token)
    logger.info("Completed async account deletion for uid=%s", uid)
    return "DONE"

