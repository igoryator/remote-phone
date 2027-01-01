"""Remote Phone Cloud Control Plane API & Web Portal."""

from __future__ import annotations

import io
import logging
import os
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, Dict, Optional

import segno
from fastapi import Cookie, Depends, FastAPI, HTTPException, Response, status
from fastapi.responses import FileResponse, HTMLResponse, Response as RawResponse
from pydantic import BaseModel

import db
import docker_mgr

logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(message)s")
log = logging.getLogger("rp-portal")

DOMAIN = os.environ.get("DOMAIN", "remotephone.example.com")
STREAM_PORT = int(os.environ.get("STREAM_PORT", "9443"))
MAX_SLOTS = int(os.environ.get("MAX_SLOTS", "4"))
VIDEO_START = int(os.environ.get("VIDEO_START", "60"))
ADMIN_USER = os.environ.get("ADMIN_USER", "admin")
ADMIN_PASS = os.environ.get("ADMIN_PASS", "")
APK_PATH = Path(os.environ.get("APK_PATH", "/downloads/remote-phone.apk"))
STATIC_DIR = Path(__file__).resolve().parent / "static"
SESSION_COOKIE = "rp_session"


@asynccontextmanager
async def lifespan(_app: FastAPI):
    db.init_db()
    if ADMIN_PASS:
        db.ensure_admin(ADMIN_USER, ADMIN_PASS)
        log.info("Ensured admin user '%s'", ADMIN_USER)
    try:
        docker_mgr.ensure_network()
    except Exception as e:
        log.warning("Could not pre-check Docker network: %s", e)
    yield


app = FastAPI(title="Remote Phone Cloud", lifespan=lifespan)


# ---- Pydantic models ----

class LoginRequest(BaseModel):
    username: str
    password: str


class CreateUserRequest(BaseModel):
    username: str
    password: str
    is_admin: bool = False
    note: str = ""


class ResetPasswordRequest(BaseModel):
    password: str


class ToggleUserRequest(BaseModel):
    is_active: bool


# ---- Auth dependencies ----

def get_current_user(rp_session: Optional[str] = Cookie(default=None)) -> Dict[str, Any]:
    user = db.get_user_by_session(rp_session)
    if not user:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="Not authenticated")
    return user


def get_admin_user(user: Dict[str, Any] = Depends(get_current_user)) -> Dict[str, Any]:
    if not user.get("is_admin"):
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="Admin access required")
    return user


def _pairing_uri(token: str) -> str:
    return f"rp://{DOMAIN}:{STREAM_PORT}/{token}"


def _serialize_device(dev: Optional[Dict[str, Any]], include_stats: bool = False) -> Optional[Dict[str, Any]]:
    if not dev:
        return None
    runtime = docker_mgr.get_device_runtime_info(dev["container_name"], include_stats=include_stats)
    db.update_device_status(dev["user_id"], runtime["state"])
    return {
        "container_name": dev["container_name"],
        "slot": dev["slot"],
        "state": runtime["state"],
        "boot_completed": runtime["boot_completed"],
        "cameras_ready": runtime["cameras_ready"],
        "started_at": runtime["started_at"],
        "cpu_percent": runtime["cpu_percent"],
        "mem_mb": runtime["mem_mb"],
        "pairing_uri": _pairing_uri(dev["pairing_token"]),
        "pairing_token": dev["pairing_token"],
        "stream_host": DOMAIN,
        "stream_port": STREAM_PORT,
        "created_at": dev["created_at"],
        "last_connected_at": dev["last_connected_at"],
    }


# ---- Public & Static Routes ----

@app.get("/", response_class=HTMLResponse)
def index() -> HTMLResponse:
    return HTMLResponse((STATIC_DIR / "index.html").read_text(encoding="utf-8"))


@app.get("/api/public/info")
def public_info() -> Dict[str, Any]:
    apk_exists = APK_PATH.is_file()
    apk_size_mb = round(APK_PATH.stat().st_size / (1024 * 1024), 2) if apk_exists else None
    return {
        "service": "Remote Phone Cloud",
        "domain": DOMAIN,
        "stream_port": STREAM_PORT,
        "apk_available": apk_exists,
        "apk_url": "/downloads/remote-phone.apk" if apk_exists else None,
        "apk_size_mb": apk_size_mb,
        "max_slots": MAX_SLOTS,
    }


@app.get("/downloads/remote-phone.apk")
def download_apk():
    if not APK_PATH.is_file():
        raise HTTPException(status_code=404, detail="APK not yet uploaded")
    return FileResponse(
        path=str(APK_PATH),
        media_type="application/vnd.android.package-archive",
        filename="remote-phone.apk",
    )


# ---- Auth Routes ----

@app.post("/api/auth/login")
def login(body: LoginRequest, response: Response) -> Dict[str, Any]:
    user = db.authenticate_user(body.username, body.password)
    if not user:
        raise HTTPException(status_code=401, detail="Invalid username or password")
    token = db.create_session(user["id"])
    response.set_cookie(
        key=SESSION_COOKIE,
        value=token,
        httponly=True,
        samesite="lax",
        secure=True,
        max_age=db.SESSION_TTL_SEC,
        path="/",
    )
    return {
        "user": {
            "id": user["id"],
            "username": user["username"],
            "is_admin": bool(user["is_admin"]),
        }
    }


@app.post("/api/auth/logout")
def logout(response: Response, rp_session: Optional[str] = Cookie(default=None)) -> Dict[str, Any]:
    db.delete_session(rp_session)
    response.delete_cookie(SESSION_COOKIE, path="/")
    return {"ok": True}


@app.get("/api/me")
def me(user: Dict[str, Any] = Depends(get_current_user)) -> Dict[str, Any]:
    dev = db.get_device_for_user(user["id"])
    return {
        "user": {
            "id": user["id"],
            "username": user["username"],
            "is_admin": bool(user["is_admin"]),
        },
        "device": _serialize_device(dev, include_stats=True),
    }


# ---- User Device Lifecycle Routes ----

@app.get("/api/device")
def get_device(user: Dict[str, Any] = Depends(get_current_user)) -> Dict[str, Any]:
    dev = db.get_device_for_user(user["id"])
    return {"device": _serialize_device(dev, include_stats=True)}


@app.post("/api/device/deploy")
def deploy_device(user: Dict[str, Any] = Depends(get_current_user)) -> Dict[str, Any]:
    try:
        dev = db.allocate_device_record(
            user_id=user["id"],
            username=user["username"],
            max_slots=MAX_SLOTS,
            video_start=VIDEO_START,
        )
        docker_mgr.deploy_device(
            username=user["username"],
            container_name=dev["container_name"],
            video_back=dev["video_back"],
            video_front=dev["video_front"],
        )
    except RuntimeError as e:
        raise HTTPException(status_code=409, detail=str(e))
    except Exception as e:
        log.exception("Deploy failed for %s", user["username"])
        raise HTTPException(status_code=500, detail=f"Deploy failed: {e}")
    return {"device": _serialize_device(dev, include_stats=False)}


@app.post("/api/device/start")
def start_device(user: Dict[str, Any] = Depends(get_current_user)) -> Dict[str, Any]:
    dev = db.get_device_for_user(user["id"])
    if not dev:
        raise HTTPException(status_code=404, detail="No device deployed yet")
    docker_mgr.start_device(dev["container_name"], user["username"], dev["video_back"], dev["video_front"])
    return {"device": _serialize_device(dev, include_stats=False)}


@app.post("/api/device/stop")
def stop_device(user: Dict[str, Any] = Depends(get_current_user)) -> Dict[str, Any]:
    dev = db.get_device_for_user(user["id"])
    if not dev:
        raise HTTPException(status_code=404, detail="No device deployed yet")
    docker_mgr.stop_device(dev["container_name"])
    return {"device": _serialize_device(dev, include_stats=False)}


@app.post("/api/device/restart")
def restart_device(user: Dict[str, Any] = Depends(get_current_user)) -> Dict[str, Any]:
    dev = db.get_device_for_user(user["id"])
    if not dev:
        raise HTTPException(status_code=404, detail="No device deployed yet")
    docker_mgr.restart_device(dev["container_name"])
    return {"device": _serialize_device(dev, include_stats=False)}


@app.post("/api/device/reset")
def reset_device(user: Dict[str, Any] = Depends(get_current_user)) -> Dict[str, Any]:
    dev = db.get_device_for_user(user["id"])
    if not dev:
        raise HTTPException(status_code=404, detail="No device deployed yet")
    docker_mgr.factory_reset_device(user["username"], dev["container_name"], dev["video_back"], dev["video_front"])
    return {"device": _serialize_device(dev, include_stats=False)}


@app.delete("/api/device")
def delete_device(user: Dict[str, Any] = Depends(get_current_user)) -> Dict[str, Any]:
    dev = db.get_device_for_user(user["id"])
    if not dev:
        return {"ok": True}
    docker_mgr.destroy_device(user["username"], dev["container_name"], wipe_data=True)
    db.delete_device_record(user["id"])
    return {"ok": True}


@app.post("/api/device/rotate-token")
def rotate_token(user: Dict[str, Any] = Depends(get_current_user)) -> Dict[str, Any]:
    new_tok = db.rotate_device_token(user["id"])
    if not new_tok:
        raise HTTPException(status_code=404, detail="No device deployed yet")
    dev = db.get_device_for_user(user["id"])
    return {"device": _serialize_device(dev, include_stats=False)}


@app.get("/api/device/qr.svg")
def device_qr_svg(user: Dict[str, Any] = Depends(get_current_user)) -> RawResponse:
    dev = db.get_device_for_user(user["id"])
    if not dev:
        raise HTTPException(status_code=404, detail="No device deployed yet")
    uri = _pairing_uri(dev["pairing_token"])
    qr = segno.make(uri, error="M")
    buf = io.BytesIO()
    qr.save(buf, kind="svg", scale=6, border=2, dark="#0f172a", light="#ffffff")
    return RawResponse(
        content=buf.getvalue(),
        media_type="image/svg+xml",
        headers={"Cache-Control": "no-store"},
    )


# ---- Admin Routes (Manual User Management) ----

@app.get("/api/admin/users")
def admin_list_users(_admin: Dict[str, Any] = Depends(get_admin_user)) -> Dict[str, Any]:
    users = db.list_users()
    return {"users": users, "max_slots": MAX_SLOTS}


@app.post("/api/admin/users")
def admin_create_user(body: CreateUserRequest, _admin: Dict[str, Any] = Depends(get_admin_user)) -> Dict[str, Any]:
    try:
        u = db.create_user(body.username, body.password, is_admin=body.is_admin, note=body.note)
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    except Exception as e:
        if "UNIQUE" in str(e):
            raise HTTPException(status_code=409, detail="Username already exists")
        raise HTTPException(status_code=500, detail=str(e))
    return {"user": {"id": u["id"], "username": u["username"], "is_admin": bool(u["is_admin"])}}


@app.post("/api/admin/users/{user_id}/active")
def admin_toggle_user(
    user_id: int,
    body: ToggleUserRequest,
    admin: Dict[str, Any] = Depends(get_admin_user),
) -> Dict[str, Any]:
    if user_id == admin["id"] and not body.is_active:
        raise HTTPException(status_code=400, detail="Cannot disable your own admin account")
    db.set_user_active(user_id, body.is_active)
    if not body.is_active:
        dev = db.get_device_for_user(user_id)
        if dev:
            docker_mgr.stop_device(dev["container_name"])
    return {"ok": True}


@app.post("/api/admin/users/{user_id}/password")
def admin_reset_password(
    user_id: int,
    body: ResetPasswordRequest,
    _admin: Dict[str, Any] = Depends(get_admin_user),
) -> Dict[str, Any]:
    try:
        db.set_user_password(user_id, body.password)
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    return {"ok": True}


@app.delete("/api/admin/users/{user_id}")
def admin_delete_user(user_id: int, admin: Dict[str, Any] = Depends(get_admin_user)) -> Dict[str, Any]:
    if user_id == admin["id"]:
        raise HTTPException(status_code=400, detail="Cannot delete your own admin account")
    target = db.get_user_by_id(user_id)
    if not target:
        raise HTTPException(status_code=404, detail="User not found")
    dev = db.get_device_for_user(user_id)
    if dev:
        docker_mgr.destroy_device(target["username"], dev["container_name"], wipe_data=True)
    db.delete_user(user_id)
    return {"ok": True}
