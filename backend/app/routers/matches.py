"""Router gợi ý ghép cặp & phản hồi (ST44-ST45)."""
from __future__ import annotations

from typing import Any, Dict
from fastapi import APIRouter, Depends, Path, Query, status

from app.core.auth import require_active_student
from app.core.firebase import get_firestore
from app.schemas.matching import MatchFeedbackRequest, MatchFeedbackResponse, PostMatchesResponse
from app.services.matching_service import get_matches_for_post, submit_match_feedback

router = APIRouter(prefix="/api/v1", tags=["matches"])


@router.get("/posts/{post_id}/matches", response_model=PostMatchesResponse, status_code=status.HTTP_200_OK)
async def list_post_matches(
    post_id: str = Path(..., min_length=1, max_length=128),
    includeDismissed: bool = Query(default=False),
    refresh: bool = Query(default=False),
    decoded: Dict[str, Any] = Depends(require_active_student),
) -> PostMatchesResponse:
    return await get_matches_for_post(
        get_firestore(), post_id=post_id, caller_uid=decoded["uid"],
        include_dismissed=includeDismissed, refresh=refresh,
    )


@router.post("/matches/{match_id}/feedback", response_model=MatchFeedbackResponse, status_code=status.HTTP_200_OK)
async def feedback_match(
    body: MatchFeedbackRequest,
    match_id: str = Path(..., min_length=1, max_length=260),
    decoded: Dict[str, Any] = Depends(require_active_student),
) -> MatchFeedbackResponse:
    return await submit_match_feedback(
        get_firestore(), match_id=match_id, post_id=body.post_id, action=body.action, caller_uid=decoded["uid"],
    )
