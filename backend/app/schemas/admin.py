"""Schema quản trị ADM-1."""
from __future__ import annotations

from datetime import datetime
from enum import Enum
from typing import List, Optional
from pydantic import Field, model_validator

from app.schemas.common import StrictCamelModel
from app.schemas.post import ModerationStatus, PostStatus, PostType

class AdminModerationAction(str, Enum):
    HIDE = "HIDE"
    RESTORE = "RESTORE"

class AdminReportResolution(str, Enum):
    DISMISS = "DISMISS"
    HIDE_POST = "HIDE_POST"
    RESTORE_POST = "RESTORE_POST"

class AdminLegacyMediaStatus(str, Enum):
    PENDING = "PENDING"
    REVIEWED = "REVIEWED"
    DELETED = "DELETED"
    IGNORED = "IGNORED"

class AdminModeratePostRequest(StrictCamelModel):
    action: AdminModerationAction
    reason: Optional[str] = Field(default=None, max_length=500)
    internal_note: Optional[str] = Field(default=None, max_length=2000)
    report_id: Optional[str] = Field(default=None, max_length=260)

    @model_validator(mode="after")
    def _validate_hide_reason(self) -> "AdminModeratePostRequest":
        if self.action == AdminModerationAction.HIDE and (not self.reason or not self.reason.strip()):
            raise ValueError("Bắt buộc nhập lý do khi ẩn bài đăng.")
        return self

class AdminCloseReportRequest(StrictCamelModel):
    resolution: AdminReportResolution
    reason: Optional[str] = Field(default=None, max_length=500)
    internal_note: Optional[str] = Field(default=None, max_length=2000)

    @model_validator(mode="after")
    def _validate_hide_reason(self) -> "AdminCloseReportRequest":
        if self.resolution == AdminReportResolution.HIDE_POST and (not self.reason or not self.reason.strip()):
            raise ValueError("Bắt buộc nhập lý do khi ẩn bài đăng từ báo cáo.")
        return self

class AdminLegacyMediaActionRequest(StrictCamelModel):
    status: AdminLegacyMediaStatus
    note: Optional[str] = Field(default=None, max_length=500)

class AdminPostSummary(StrictCamelModel):
    post_id: str
    title: str
    type: PostType
    status: PostStatus
    moderation_status: ModerationStatus
    moderation_reason: Optional[str] = None
    internal_note: Optional[str] = None
    author_id: str
    author_name: str = ""
    category_id: str = ""
    area_id: str = ""
    location: str = ""
    image_url: Optional[str] = None
    version: int = 1
    created_at: datetime
    updated_at: Optional[datetime] = None

class AdminPostsResponse(StrictCamelModel):
    items: List[AdminPostSummary] = Field(default_factory=list)

class AdminModerationResponse(StrictCamelModel):
    post_id: str
    moderation_status: ModerationStatus
    reason: Optional[str] = None
    version: int
    event_id: str
    updated_at: datetime

class AdminReportItem(StrictCamelModel):
    report_id: str
    post_id: str
    reporter_uid: str
    reason: str
    description: Optional[str] = None
    status: str
    public_note: Optional[str] = None
    resolved_by: Optional[str] = None
    resolved_at: Optional[datetime] = None
    created_at: datetime
    post: Optional[AdminPostSummary] = None

class AdminReportsResponse(StrictCamelModel):
    items: List[AdminReportItem] = Field(default_factory=list)

class AdminLegacyMediaItem(StrictCamelModel):
    audit_id: str
    uid: str
    post_id: str
    image_url: str
    status: AdminLegacyMediaStatus
    note: Optional[str] = None
    reviewed_by: Optional[str] = None
    updated_at: datetime

class AdminLegacyMediaListResponse(StrictCamelModel):
    items: List[AdminLegacyMediaItem] = Field(default_factory=list)

class AdminCountItem(StrictCamelModel):
    key: str
    label: str
    count: int

class AdminStatsResponse(StrictCamelModel):
    total_posts: int = 0
    lost_posts: int = 0
    found_posts: int = 0
    open_posts: int = 0
    resolved_posts: int = 0
    hidden_posts: int = 0
    resolved_rate: float = 0.0
    total_matches: int = 0
    confirmed_matches: int = 0
    pending_matches: int = 0
    total_reports: int = 0
    pending_reports: int = 0
    total_users: int = 0
    disabled_users: int = 0
    deleting_users: int = 0
    pending_legacy_media: int = 0
    pending_search_jobs: int = 0
    failed_search_jobs: int = 0
    top_areas: List[AdminCountItem] = Field(default_factory=list)
    top_categories: List[AdminCountItem] = Field(default_factory=list)
    posts_by_day: List[AdminCountItem] = Field(default_factory=list)

class AdminUserItem(StrictCamelModel):
    uid: str
    email: str = ""
    display_name: str = ""
    email_verified: bool = False
    disabled: bool = False
    is_admin: bool = False
    account_state: str = "ACTIVE"
    post_count: int = 0
    hidden_post_count: int = 0
    created_at: Optional[datetime] = None

class AdminUsersResponse(StrictCamelModel):
    items: List[AdminUserItem] = Field(default_factory=list)

class AdminUserStatusRequest(StrictCamelModel):
    disabled: bool
    reason: Optional[str] = Field(default=None, max_length=500)
