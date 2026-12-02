"""Router quản trị /api/v1/admin/* (ADM-1)."""
from __future__ import annotations

from typing import Any, Dict, Optional
from fastapi import APIRouter, Depends, Path, Query, Request, status

from app.core.auth import require_admin
from app.core.firebase import get_firestore
from app.schemas.admin import (
    AdminCloseReportRequest, AdminLegacyMediaActionRequest, AdminLegacyMediaItem,
    AdminLegacyMediaListResponse, AdminModeratePostRequest, AdminModerationResponse,
    AdminPostsResponse, AdminReportItem, AdminReportsResponse, AdminStatsResponse,
    AdminUserItem, AdminUserStatusRequest, AdminUsersResponse,
)
from app.services.admin_service import (
    get_admin_stats, list_admin_posts, list_admin_reports, list_admin_users,
    list_legacy_media_audits, moderate_post, resolve_report,
    update_admin_user_status, update_legacy_media_audit,
)

router = APIRouter(prefix="/api/v1/admin", tags=["admin"])

def _wake_worker(request: Request) -> None:
    loop = getattr(request.app.state, "worker_loop", None)
    if loop is not None:
        loop.wake()

@router.get("/posts", response_model=AdminPostsResponse, status_code=status.HTTP_200_OK)
async def admin_list_posts(
    moderationStatus: Optional[str] = Query(default=None),
    limit: int = Query(default=50, ge=1, le=200),
    decoded: Dict[str, Any] = Depends(require_admin),
) -> AdminPostsResponse:
    return await list_admin_posts(get_firestore(), moderation_status=moderationStatus, limit=limit)

@router.patch("/posts/{post_id}/moderate", response_model=AdminModerationResponse, status_code=status.HTTP_200_OK)
async def admin_moderate_post(
    request: Request,
    body: AdminModeratePostRequest,
    post_id: str = Path(..., min_length=1, max_length=128),
    decoded: Dict[str, Any] = Depends(require_admin),
) -> AdminModerationResponse:
    res = await moderate_post(
        get_firestore(), post_id=post_id, action=body.action, reason=body.reason,
        internal_note=body.internal_note, admin_uid=decoded["uid"], report_id=body.report_id,
    )
    _wake_worker(request)
    return res

@router.get("/reports", response_model=AdminReportsResponse, status_code=status.HTTP_200_OK)
async def admin_list_reports(
    statusFilter: Optional[str] = Query(default=None, alias="status"),
    limit: int = Query(default=50, ge=1, le=200),
    decoded: Dict[str, Any] = Depends(require_admin),
) -> AdminReportsResponse:
    return await list_admin_reports(get_firestore(), status_filter=statusFilter, limit=limit)

@router.patch("/reports/{report_id}", response_model=AdminReportItem, status_code=status.HTTP_200_OK)
async def admin_resolve_report(
    request: Request,
    body: AdminCloseReportRequest,
    report_id: str = Path(..., min_length=1, max_length=260),
    decoded: Dict[str, Any] = Depends(require_admin),
) -> AdminReportItem:
    res = await resolve_report(
        get_firestore(), report_id=report_id, resolution=body.resolution, reason=body.reason,
        internal_note=body.internal_note, admin_uid=decoded["uid"],
    )
    _wake_worker(request)
    return res

@router.get("/legacy-media", response_model=AdminLegacyMediaListResponse, status_code=status.HTTP_200_OK)
async def admin_list_legacy_media(
    statusFilter: Optional[str] = Query(default=None, alias="status"),
    decoded: Dict[str, Any] = Depends(require_admin),
) -> AdminLegacyMediaListResponse:
    return await list_legacy_media_audits(get_firestore(), status_filter=statusFilter)

@router.patch("/legacy-media/{audit_id}", response_model=AdminLegacyMediaItem, status_code=status.HTTP_200_OK)
async def admin_update_legacy_media(
    body: AdminLegacyMediaActionRequest,
    audit_id: str = Path(..., min_length=1, max_length=260),
    decoded: Dict[str, Any] = Depends(require_admin),
) -> AdminLegacyMediaItem:
    return await update_legacy_media_audit(
        get_firestore(), audit_id=audit_id, status_val=body.status, note=body.note, admin_uid=decoded["uid"],
    )

@router.get("/stats", response_model=AdminStatsResponse, status_code=status.HTTP_200_OK)
async def admin_stats(decoded: Dict[str, Any] = Depends(require_admin)) -> AdminStatsResponse:
    return await get_admin_stats(get_firestore())

@router.get("/users", response_model=AdminUsersResponse, status_code=status.HTTP_200_OK)
async def admin_list_users(
    statusFilter: Optional[str] = Query(default=None, alias="status"),
    limit: int = Query(default=100, ge=1, le=200),
    decoded: Dict[str, Any] = Depends(require_admin),
) -> AdminUsersResponse:
    return await list_admin_users(get_firestore(), status_filter=statusFilter, limit=limit)

@router.patch("/users/{uid}/status", response_model=AdminUserItem, status_code=status.HTTP_200_OK)
async def admin_update_user_status(
    body: AdminUserStatusRequest,
    uid: str = Path(..., min_length=1, max_length=128),
    decoded: Dict[str, Any] = Depends(require_admin),
) -> AdminUserItem:
    return await update_admin_user_status(
        get_firestore(), target_uid=uid, disabled=body.disabled, reason=body.reason, admin_uid=decoded["uid"],
    )
