"""Bộ dữ liệu mẫu & đánh giá độ chính xác ghép cặp ST46."""
from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Any, Dict, List, Set, Tuple

from app.services.matching_service import build_match_pair_key, sync_matches_for_post


@dataclass(frozen=True)
class MatchingEvalResult:
    precision: float
    recall: float
    f1: float
    true_positives: int
    false_positives: int
    false_negatives: int
    predicted_pairs: Set[str]
    expected_pairs: Set[str]


def seed_matching_evaluation_corpus(db: Any, *, now: datetime | None = None) -> Tuple[List[str], Set[str]]:
    base = now or datetime(2026, 11, 20, 10, 0, 0, tzinfo=timezone.utc)
    posts: List[Tuple[str, Dict[str, Any]]] = [
        ("m-lost-wallet", {"title": "Mất ví da nâu có thẻ ATM", "description": "Rơi ví da nâu gần căn tin cơ sở 1", "type": "LOST", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "wallet", "areaId": "canteen", "authorId": "u-l1", "timeMode": "EXACT", "exactAtMillis": int((base - timedelta(hours=10)).timestamp() * 1000), "createdAt": base - timedelta(hours=10), "version": 1}),
        ("m-found-wallet", {"title": "Nhặt được ví da màu nâu ở căn tin", "description": "Trong ví có thẻ ngân hàng và ít tiền mặt", "type": "FOUND", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "wallet", "areaId": "canteen", "authorId": "u-f1", "timeMode": "EXACT", "exactAtMillis": int((base - timedelta(hours=8)).timestamp() * 1000), "createdAt": base - timedelta(hours=8), "version": 1}),
        ("m-lost-card", {"title": "Mất thẻ sinh viên UTH ở thư viện", "description": "Thẻ sinh viên ngành CNTT để quên bàn đọc tầng 2", "type": "LOST", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "student_card", "areaId": "library", "authorId": "u-l2", "timeMode": "UNKNOWN", "createdAt": base - timedelta(days=1), "version": 1}),
        ("m-found-card", {"title": "Tìm thấy thẻ sinh viên UTH thư viện tầng 2", "description": "Nhặt được thẻ sv CNTT trên bàn học thư viện", "type": "FOUND", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "student_card", "areaId": "library", "authorId": "u-f2", "timeMode": "UNKNOWN", "createdAt": base - timedelta(hours=20), "version": 1}),
        ("m-lost-laptop", {"title": "Quên laptop Dell màu bạc ở phòng B204", "description": "Máy tính xách tay Dell Inspiron để quên sau giờ học", "type": "LOST", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "electronics", "areaId": "b", "authorId": "u-l3", "timeMode": "UNKNOWN", "createdAt": base - timedelta(days=2), "version": 1}),
        ("m-found-laptop", {"title": "Nhặt được máy tính xách tay Dell bạc B204", "description": "Laptop Dell để lại trên bàn giảng viên tòa B", "type": "FOUND", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "electronics", "areaId": "b", "authorId": "u-f3", "timeMode": "UNKNOWN", "createdAt": base - timedelta(days=1, hours=20), "version": 1}),
        ("m-lost-keys", {"title": "Rơi chùm chìa khóa xe máy Honda ở bãi xe", "description": "Chìa khóa Honda có móc hình gấu màu nâu", "type": "LOST", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "keys", "areaId": "parking", "authorId": "u-l4", "timeMode": "UNKNOWN", "createdAt": base - timedelta(days=3), "version": 1}),
        ("m-found-keys", {"title": "Nhặt được chìa khóa xe Honda móc gấu", "description": "Rơi gần cổng ra bãi giữ xe máy", "type": "FOUND", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "keys", "areaId": "parking", "authorId": "u-f4", "timeMode": "UNKNOWN", "createdAt": base - timedelta(days=2, hours=22), "version": 1}),
        ("m-lost-bag", {"title": "Mất balo đen đựng sách ở hội trường", "description": "Ba lô vải dù màu đen có bình nước bên hông", "type": "LOST", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "bag", "areaId": "auditorium", "authorId": "u-l5", "timeMode": "UNKNOWN", "createdAt": base - timedelta(hours=12), "version": 1}),
        ("m-found-bag", {"title": "Nhặt được ba lô màu đen tại hội trường", "description": "Balo đen bên trong có vở ghi chép và bình nước", "type": "FOUND", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "bag", "areaId": "auditorium", "authorId": "u-f5", "timeMode": "UNKNOWN", "createdAt": base - timedelta(hours=10), "version": 1}),
        # Cặp nhiễu để kiểm tra ngưỡng: cùng danh mục/khu vực nhưng khác món đồ, >14 ngày, RESOLVED, HIDDEN, DELETING
        ("neg-earbuds", {"title": "Nhặt được hộp sạc tai nghe AirPods trắng", "description": "Tai nghe không dây Apple rơi ở hành lang tòa B", "type": "FOUND", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "electronics", "areaId": "b", "authorId": "u-n1", "timeMode": "UNKNOWN", "createdAt": base - timedelta(days=1), "version": 1}),
        ("neg-old-wallet", {"title": "Nhặt được ví da nâu căn tin từ tháng trước", "description": "Ví da nâu cũ từ 25 ngày trước", "type": "FOUND", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "wallet", "areaId": "canteen", "authorId": "u-n2", "timeMode": "UNKNOWN", "createdAt": base - timedelta(days=25), "version": 1}),
        ("neg-resolved-wallet", {"title": "Nhặt được ví da nâu căn tin đã trả", "description": "Ví da nâu có thẻ ATM", "type": "FOUND", "status": "RESOLVED", "moderationStatus": "VISIBLE", "categoryId": "wallet", "areaId": "canteen", "authorId": "u-n3", "timeMode": "UNKNOWN", "createdAt": base - timedelta(hours=5), "version": 1}),
        ("neg-hidden-wallet", {"title": "Nhặt được ví da nâu căn tin bị ẩn", "description": "Ví da nâu có thẻ ATM", "type": "FOUND", "status": "OPEN", "moderationStatus": "HIDDEN", "categoryId": "wallet", "areaId": "canteen", "authorId": "u-n4", "timeMode": "UNKNOWN", "createdAt": base - timedelta(hours=5), "version": 1}),
        ("neg-del-wallet", {"title": "Nhặt được ví da nâu tác giả đang xóa", "description": "Ví da nâu có thẻ ATM", "type": "FOUND", "status": "OPEN", "moderationStatus": "VISIBLE", "categoryId": "wallet", "areaId": "canteen", "authorId": "u-deleting", "timeMode": "UNKNOWN", "createdAt": base - timedelta(hours=5), "version": 1}),
    ]
    for pid, data in posts:
        db.collection("posts").document(pid).set(data)
    db.collection("account_states").document("u-deleting").set({"status": "DELETING", "updatedAt": base})
    expected = {
        build_match_pair_key("m-lost-wallet", "m-found-wallet"),
        build_match_pair_key("m-lost-card", "m-found-card"),
        build_match_pair_key("m-lost-laptop", "m-found-laptop"),
        build_match_pair_key("m-lost-keys", "m-found-keys"),
        build_match_pair_key("m-lost-bag", "m-found-bag"),
    }
    return ["m-lost-wallet", "m-lost-card", "m-lost-laptop", "m-lost-keys", "m-lost-bag"], expected


def evaluate_matching_corpus(db: Any, *, now: datetime | None = None) -> MatchingEvalResult:
    eff_now = now or datetime(2026, 11, 20, 10, 0, 0, tzinfo=timezone.utc)
    lost_ids, expected = seed_matching_evaluation_corpus(db, now=eff_now)
    for pid in lost_ids:
        sync_matches_for_post(db, post_id=pid, post_data=db.collection("posts").document(pid).get().to_dict(), vector=None, now=eff_now)
    predicted = {s.id for s in db.collection("match_suggestions").stream() if (s.to_dict() or {}).get("status") != "STALE"}
    tp, fp, fn = len(predicted & expected), len(predicted - expected), len(expected - predicted)
    prec = tp / (tp + fp) if (tp + fp) else 0.0
    rec = tp / (tp + fn) if (tp + fn) else 0.0
    f1 = (2 * prec * rec / (prec + rec)) if (prec + rec) else 0.0
    return MatchingEvalResult(round(prec, 4), round(rec, 4), round(f1, 4), tp, fp, fn, predicted, expected)
