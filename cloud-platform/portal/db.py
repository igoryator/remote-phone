"""SQLite storage, scrypt password hashing, session tokens, and device pairing tokens."""

from __future__ import annotations

import hashlib
import hmac
import os
import secrets
import sqlite3
import time
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Dict, Iterator, List, Optional

DB_PATH = Path(os.environ.get("DB_PATH", "/data/portal.db"))
SESSION_TTL_SEC = int(os.environ.get("SESSION_TTL_SEC", str(14 * 24 * 3600)))


def _now() -> int:
    return int(time.time())


def hash_password(password: str) -> str:
    salt = secrets.token_bytes(16)
    dk = hashlib.scrypt(password.encode("utf-8"), salt=salt, n=2**14, r=8, p=1, dklen=32)
    return f"scrypt${salt.hex()}${dk.hex()}"


def verify_password(password: str, stored: str) -> bool:
    try:
        scheme, salt_hex, dk_hex = stored.split("$", 2)
        if scheme != "scrypt":
            return False
        salt = bytes.fromhex(salt_hex)
        expected = bytes.fromhex(dk_hex)
        actual = hashlib.scrypt(password.encode("utf-8"), salt=salt, n=2**14, r=8, p=1, dklen=32)
        return hmac.compare_digest(actual, expected)
    except Exception:
        return False


def generate_token(prefix: str = "rp_") -> str:
    return prefix + secrets.token_urlsafe(24)


@contextmanager
def get_conn() -> Iterator[sqlite3.Connection]:
    DB_PATH.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(DB_PATH), timeout=15.0)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA foreign_keys=ON")
    try:
        yield conn
        conn.commit()
    except Exception:
        conn.rollback()
        raise
    finally:
        conn.close()


def init_db() -> None:
    with get_conn() as conn:
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS users (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                username TEXT UNIQUE NOT NULL,
                password_hash TEXT NOT NULL,
                is_admin INTEGER NOT NULL DEFAULT 0,
                is_active INTEGER NOT NULL DEFAULT 1,
                note TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS sessions (
                token TEXT PRIMARY KEY,
                user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                created_at INTEGER NOT NULL,
                expires_at INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS devices (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id INTEGER UNIQUE NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                container_name TEXT UNIQUE NOT NULL,
                slot INTEGER UNIQUE NOT NULL,
                video_back INTEGER NOT NULL,
                video_front INTEGER NOT NULL,
                pairing_token TEXT UNIQUE NOT NULL,
                status TEXT NOT NULL DEFAULT 'stopped',
                created_at INTEGER NOT NULL,
                last_connected_at INTEGER NOT NULL DEFAULT 0,
                last_disconnected_at INTEGER NOT NULL DEFAULT 0,
                is_connected INTEGER NOT NULL DEFAULT 0
            );

            CREATE INDEX IF NOT EXISTS idx_devices_token ON devices(pairing_token);
            CREATE INDEX IF NOT EXISTS idx_sessions_user ON sessions(user_id);
            """
        )
        # Idempotent migrations for existing databases
        cols = {r["name"] for r in conn.execute("PRAGMA table_info(devices)").fetchall()}
        if "last_disconnected_at" not in cols:
            conn.execute("ALTER TABLE devices ADD COLUMN last_disconnected_at INTEGER NOT NULL DEFAULT 0")
        if "is_connected" not in cols:
            conn.execute("ALTER TABLE devices ADD COLUMN is_connected INTEGER NOT NULL DEFAULT 0")


def ensure_admin(username: str, password: str) -> None:
    if not username or not password:
        return
    with get_conn() as conn:
        row = conn.execute("SELECT id FROM users WHERE username = ?", (username,)).fetchone()
        if row is None:
            conn.execute(
                "INSERT INTO users (username, password_hash, is_admin, is_active, note, created_at) "
                "VALUES (?, ?, 1, 1, 'Initial admin', ?)",
                (username, hash_password(password), _now()),
            )


def create_user(username: str, password: str, is_admin: bool = False, note: str = "") -> Dict[str, Any]:
    username = username.strip().lower()
    if not username or not all(c.isalnum() or c in "-_" for c in username) or len(username) > 24:
        raise ValueError("Username must be 1-24 chars: lowercase letters, digits, '-' or '_'")
    if len(password) < 6:
        raise ValueError("Password must be at least 6 characters")
    with get_conn() as conn:
        cur = conn.execute(
            "INSERT INTO users (username, password_hash, is_admin, is_active, note, created_at) "
            "VALUES (?, ?, ?, 1, ?, ?)",
            (username, hash_password(password), 1 if is_admin else 0, note.strip(), _now()),
        )
        row = conn.execute("SELECT * FROM users WHERE id = ?", (cur.lastrowid,)).fetchone()
        return dict(row)


def authenticate_user(username: str, password: str) -> Optional[Dict[str, Any]]:
    username = username.strip().lower()
    with get_conn() as conn:
        row = conn.execute("SELECT * FROM users WHERE username = ?", (username,)).fetchone()
        if row is None or not row["is_active"]:
            return None
        if not verify_password(password, row["password_hash"]):
            return None
        return dict(row)


def create_session(user_id: int) -> str:
    tok = generate_token("sess_")
    now = _now()
    with get_conn() as conn:
        conn.execute("DELETE FROM sessions WHERE expires_at < ?", (now,))
        conn.execute(
            "INSERT INTO sessions (token, user_id, created_at, expires_at) VALUES (?, ?, ?, ?)",
            (tok, user_id, now, now + SESSION_TTL_SEC),
        )
    return tok


def get_user_by_session(token: Optional[str]) -> Optional[Dict[str, Any]]:
    if not token:
        return None
    now = _now()
    with get_conn() as conn:
        row = conn.execute(
            """
            SELECT u.* FROM sessions s
            JOIN users u ON u.id = s.user_id
            WHERE s.token = ? AND s.expires_at > ? AND u.is_active = 1
            """,
            (token, now),
        ).fetchone()
        return dict(row) if row else None


def delete_session(token: Optional[str]) -> None:
    if not token:
        return
    with get_conn() as conn:
        conn.execute("DELETE FROM sessions WHERE token = ?", (token,))


def list_users() -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT u.id, u.username, u.is_admin, u.is_active, u.note, u.created_at,
                   d.container_name, d.slot, d.status AS device_status, d.last_connected_at
            FROM users u
            LEFT JOIN devices d ON d.user_id = u.id
            ORDER BY u.id ASC
            """
        ).fetchall()
        return [dict(r) for r in rows]


def set_user_active(user_id: int, active: bool) -> None:
    with get_conn() as conn:
        conn.execute("UPDATE users SET is_active = ? WHERE id = ?", (1 if active else 0, user_id))
        if not active:
            conn.execute("DELETE FROM sessions WHERE user_id = ?", (user_id,))


def set_user_password(user_id: int, new_password: str) -> None:
    if len(new_password) < 6:
        raise ValueError("Password must be at least 6 characters")
    with get_conn() as conn:
        conn.execute("UPDATE users SET password_hash = ? WHERE id = ?", (hash_password(new_password), user_id))


def delete_user(user_id: int) -> None:
    with get_conn() as conn:
        conn.execute("DELETE FROM users WHERE id = ?", (user_id,))


def get_device_for_user(user_id: int) -> Optional[Dict[str, Any]]:
    with get_conn() as conn:
        row = conn.execute("SELECT * FROM devices WHERE user_id = ?", (user_id,)).fetchone()
        return dict(row) if row else None


def get_device_by_username(username: str) -> Optional[Dict[str, Any]]:
    with get_conn() as conn:
        row = conn.execute(
            """
            SELECT d.*, u.username, u.is_active
            FROM devices d
            JOIN users u ON u.id = d.user_id
            WHERE u.username = ?
            """,
            (username.strip().lower(),),
        ).fetchone()
        return dict(row) if row else None


def get_all_devices() -> List[Dict[str, Any]]:
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT d.*, u.username, u.is_active
            FROM devices d
            JOIN users u ON u.id = d.user_id
            """
        ).fetchall()
        return [dict(r) for r in rows]


def get_idle_devices_for_hibernation(idle_sec: int) -> List[Dict[str, Any]]:
    cutoff = _now() - idle_sec
    with get_conn() as conn:
        rows = conn.execute(
            """
            SELECT d.*, u.username
            FROM devices d
            JOIN users u ON u.id = d.user_id
            WHERE d.is_connected = 0
              AND d.status IN ('ready', 'running')
              AND MAX(d.last_disconnected_at, d.last_connected_at, d.created_at) <= ?
            """,
            (cutoff,),
        ).fetchall()
        return [dict(r) for r in rows]


def mark_device_activity_now(user_id: int) -> None:
    now = _now()
    with get_conn() as conn:
        conn.execute("UPDATE devices SET last_disconnected_at = ? WHERE user_id = ?", (now, user_id))


def get_user_by_id(user_id: int) -> Optional[Dict[str, Any]]:
    with get_conn() as conn:
        row = conn.execute("SELECT * FROM users WHERE id = ?", (user_id,)).fetchone()
        return dict(row) if row else None


def allocate_device_record(
    user_id: int,
    username: str,
    max_slots: int,
    video_start: int = 60,
) -> Dict[str, Any]:
    with get_conn() as conn:
        existing = conn.execute("SELECT * FROM devices WHERE user_id = ?", (user_id,)).fetchone()
        if existing:
            return dict(existing)

        used_slots = {r["slot"] for r in conn.execute("SELECT slot FROM devices").fetchall()}
        free_slot = None
        for s in range(max_slots):
            if s not in used_slots:
                free_slot = s
                break
        if free_slot is None:
            raise RuntimeError(f"All {max_slots} cloud phone slots on this server are currently allocated")

        container_name = f"rp-phone-{username}"
        video_back = video_start + free_slot * 2
        video_front = video_back + 1
        token = generate_token("rp_")
        conn.execute(
            """
            INSERT INTO devices (user_id, container_name, slot, video_back, video_front, pairing_token, status, created_at)
            VALUES (?, ?, ?, ?, ?, ?, 'deploying', ?)
            """,
            (user_id, container_name, free_slot, video_back, video_front, token, _now()),
        )
        row = conn.execute("SELECT * FROM devices WHERE user_id = ?", (user_id,)).fetchone()
        return dict(row)


def update_device_status(user_id: int, status: str) -> None:
    with get_conn() as conn:
        conn.execute("UPDATE devices SET status = ? WHERE user_id = ?", (status, user_id))


def rotate_device_token(user_id: int) -> Optional[str]:
    new_tok = generate_token("rp_")
    with get_conn() as conn:
        cur = conn.execute("UPDATE devices SET pairing_token = ? WHERE user_id = ?", (new_tok, user_id))
        return new_tok if cur.rowcount else None


def delete_device_record(user_id: int) -> None:
    with get_conn() as conn:
        conn.execute("DELETE FROM devices WHERE user_id = ?", (user_id,))
