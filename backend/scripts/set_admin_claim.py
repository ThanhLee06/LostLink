"""Cấp/thu hồi custom claim admin=True cho tài khoản Admin demo (ADM-2)."""
from __future__ import annotations

import argparse
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import firebase_admin.auth as fb_auth
from app.core.firebase import init_firebase

def main() -> int:
    parser = argparse.ArgumentParser(description="Cấp quyền Admin trên Firebase Auth.")
    parser.add_argument("--email", required=True)
    parser.add_argument("--password", default="")
    parser.add_argument("--create", action="store_true")
    parser.add_argument("--revoke", action="store_true")
    args = parser.parse_args()

    init_firebase()
    try:
        user = fb_auth.get_user_by_email(args.email)
    except fb_auth.UserNotFoundError:
        if not args.create or len(args.password) < 6:
            print("Không tìm thấy user (hoặc thiếu --create --password >= 6 ký tự).")
            return 1
        user = fb_auth.create_user(email=args.email, password=args.password, email_verified=True, display_name="LostLink Admin")

    claims = dict(user.custom_claims or {})
    claims.pop("admin", None) if args.revoke else claims.__setitem__("admin", True)
    fb_auth.set_custom_user_claims(user.uid, claims)
    fb_auth.revoke_refresh_tokens(user.uid)
    print(f"OK uid={user.uid} claims={claims}")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
