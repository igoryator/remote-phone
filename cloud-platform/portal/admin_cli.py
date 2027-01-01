#!/usr/bin/env python3
"""CLI helper for manual user administration inside the rp-portal container.

Examples:
  docker exec rp-portal python3 /app/admin_cli.py create-user alice StrongPass123 --note "Beta tester"
  docker exec rp-portal python3 /app/admin_cli.py list-users
  docker exec rp-portal python3 /app/admin_cli.py reset-pass alice NewPass456
"""

import argparse
import sys

import db


def main() -> int:
    db.init_db()
    parser = argparse.ArgumentParser(description="Remote Phone Cloud Admin CLI")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_create = sub.add_parser("create-user", help="Create a new user")
    p_create.add_argument("username")
    p_create.add_argument("password")
    p_create.add_argument("--admin", action="store_true")
    p_create.add_argument("--note", default="")

    sub.add_parser("list-users", help="List all users and their devices")

    p_pass = sub.add_parser("reset-pass", help="Reset a user's password")
    p_pass.add_argument("username")
    p_pass.add_argument("password")

    args = parser.parse_args()
    if args.cmd == "create-user":
        u = db.create_user(args.username, args.password, is_admin=args.admin, note=args.note)
        print(f"Created user id={u['id']} username={u['username']} admin={bool(u['is_admin'])}")
    elif args.cmd == "list-users":
        for u in db.list_users():
            dev = f"{u['container_name']} (slot {u['slot']}, {u['device_status']})" if u["container_name"] else "none"
            role = "ADMIN" if u["is_admin"] else "USER"
            active = "active" if u["is_active"] else "disabled"
            print(f"#{u['id']:2d}  {u['username']:16s}  [{role:5s} / {active:8s}]  device={dev}  note={u['note']}")
    elif args.cmd == "reset-pass":
        users = [u for u in db.list_users() if u["username"] == args.username.lower()]
        if not users:
            print(f"User not found: {args.username}", file=sys.stderr)
            return 1
        db.set_user_password(users[0]["id"], args.password)
        print(f"Updated password for {args.username}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
