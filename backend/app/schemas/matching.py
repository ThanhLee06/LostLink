"""Schema ghép cặp tự động ST43-ST45."""
from __future__ import annotations

from datetime import datetime
from enum import Enum
from typing import List, Optional
from pydantic import Field

from app.schemas.common import StrictCamelModel
from app.schemas.post import PostStatus, PostType


class MatchStatus(str, Enum):
    PENDING = "PENDING"
    CONFIRMED = "CONFIRMED"
    DISMISSED = "DISMISSED"
    STALE = "STALE"


class MatchFeedbackAction(str, Enum):
    CONFIRM = "CONFIRM"
    DISMISS = "DISMISS"


class MatchScoreBreakdown(StrictCamelModel):
    semantic_score: float = Field(..., ge=0.0, le=1.0)
    category_score: float = Field(..., ge=0.0, le=1.0)
    area_score: float = Field(..., ge=0.0, le=1.0)
    time_score: float = Field(..., ge=0.0, le=1.0)
    rule_score: float = Field(..., ge=0.0, le=1.0)


class MatchCounterpartPost(StrictCamelModel):
    post_id: str = Field(..., min_length=1)
    title: str = Field(..., min_length=1)
    type: PostType
    status: PostStatus
    category_id: str = ""
    area_id: str = ""
    location: str = ""
    created_at: datetime
    image_url: Optional[str] = None
    author_name: str = ""
    allow_contact: bool = False
    contact_email: Optional[str] = None


class MatchSuggestionItem(StrictCamelModel):
    match_id: str = Field(..., min_length=1)
    pair_key: str = Field(..., min_length=1)
    post_id: str = Field(..., min_length=1)
    status: MatchStatus
    my_response: Optional[str] = None
    counterpart_response: Optional[str] = None
    score: float = Field(..., ge=0.0, le=1.0)
    breakdown: MatchScoreBreakdown
    counterpart: MatchCounterpartPost
    counterpart_active: bool = True
    counterpart_unavailable_reason: Optional[str] = None
    updated_at: datetime


class PostMatchesResponse(StrictCamelModel):
    post_id: str = Field(..., min_length=1)
    items: List[MatchSuggestionItem] = Field(default_factory=list)


class MatchFeedbackRequest(StrictCamelModel):
    post_id: str = Field(..., min_length=1, max_length=128)
    action: MatchFeedbackAction


class MatchFeedbackResponse(StrictCamelModel):
    match_id: str = Field(..., min_length=1)
    post_id: str = Field(..., min_length=1)
    status: MatchStatus
    my_response: str
    contact_email: Optional[str] = None
    allow_contact: bool = False
    updated_at: datetime
