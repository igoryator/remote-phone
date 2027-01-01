"""Docker SDK lifecycle manager for multi-tenant Redroid 14 virtual phone containers."""

from __future__ import annotations

import logging
import os
import shutil
from pathlib import Path
from typing import Any, Dict, Optional

import docker
from docker.errors import NotFound

log = logging.getLogger("docker-mgr")

REDROID_IMAGE = os.environ.get("REDROID_IMAGE", "redroid:custom-cam")
DOCKER_NETWORK = os.environ.get("DOCKER_NETWORK", "phone-net")
HOST_USERS_DATA_ROOT = os.environ.get("HOST_USERS_DATA_ROOT", "/opt/remote-phone/users")
CONTAINER_USERS_DATA_ROOT = Path(os.environ.get("CONTAINER_USERS_DATA_ROOT", "/user-data"))
REDROID_GPU_MODE = os.environ.get("REDROID_GPU_MODE", "guest")
REDROID_WIDTH = os.environ.get("REDROID_WIDTH", "1080")
REDROID_HEIGHT = os.environ.get("REDROID_HEIGHT", "1920")
REDROID_FPS = os.environ.get("REDROID_FPS", "60")
REDROID_MEM_LIMIT = os.environ.get("REDROID_MEM_LIMIT", "3g")


def _client() -> docker.DockerClient:
    return docker.from_env()


def ensure_network() -> None:
    client = _client()
    try:
        client.networks.get(DOCKER_NETWORK)
    except NotFound:
        client.networks.create(DOCKER_NETWORK, driver="bridge")


def _user_host_data_dir(username: str) -> str:
    return f"{HOST_USERS_DATA_ROOT}/{username}/data"


def _user_container_data_dir(username: str) -> Path:
    return CONTAINER_USERS_DATA_ROOT / username / "data"


def deploy_device(username: str, container_name: str, video_back: int, video_front: int) -> None:
    """Create (or start if already existing) an isolated Redroid container for a user."""
    client = _client()
    ensure_network()

    local_dir = _user_container_data_dir(username)
    local_dir.mkdir(parents=True, exist_ok=True)

    try:
        existing = client.containers.get(container_name)
        existing.reload()
        if existing.status != "running":
            existing.start()
        return
    except NotFound:
        pass

    host_data = _user_host_data_dir(username)
    volumes = {
        host_data: {"bind": "/data", "mode": "rw"},
        f"/dev/video{video_back}": {"bind": "/dev/video50", "mode": "rw"},
        f"/dev/video{video_front}": {"bind": "/dev/video51", "mode": "rw"},
    }
    cmd = [
        f"androidboot.redroid_width={REDROID_WIDTH}",
        f"androidboot.redroid_height={REDROID_HEIGHT}",
        f"androidboot.redroid_fps={REDROID_FPS}",
        f"androidboot.redroid_gpu_mode={REDROID_GPU_MODE}",
        "androidboot.selinux=permissive",
        "ro.debuggable=1",
        "ro.secure=0",
    ]
    log.info(
        "Deploying %s (image=%s, cams=/dev/video%d,/dev/video%d, data=%s)",
        container_name, REDROID_IMAGE, video_back, video_front, host_data,
    )
    client.containers.run(
        REDROID_IMAGE,
        name=container_name,
        command=cmd,
        detach=True,
        tty=True,
        stdin_open=True,
        privileged=True,
        security_opt=["seccomp:unconfined", "apparmor:unconfined"],
        network=DOCKER_NETWORK,
        volumes=volumes,
        mem_limit=REDROID_MEM_LIMIT,
        restart_policy={"Name": "unless-stopped"},
        labels={
            "app": "remote-phone",
            "rp.username": username,
        },
    )


def start_device(container_name: str, username: str, video_back: int, video_front: int) -> None:
    client = _client()
    try:
        c = client.containers.get(container_name)
        c.reload()
        if c.status != "running":
            c.start()
    except NotFound:
        deploy_device(username, container_name, video_back, video_front)


def stop_device(container_name: str) -> None:
    client = _client()
    try:
        c = client.containers.get(container_name)
        c.reload()
        if c.status == "running":
            c.stop(timeout=15)
    except NotFound:
        pass


def restart_device(container_name: str) -> None:
    client = _client()
    try:
        c = client.containers.get(container_name)
        c.restart(timeout=15)
    except NotFound:
        pass


def factory_reset_device(username: str, container_name: str, video_back: int, video_front: int) -> None:
    """Stop & remove container, wipe persistent /data, and redeploy clean Android 14."""
    client = _client()
    try:
        c = client.containers.get(container_name)
        c.remove(force=True)
    except NotFound:
        pass

    local_dir = _user_container_data_dir(username)
    if local_dir.exists():
        shutil.rmtree(local_dir, ignore_errors=True)
    local_dir.mkdir(parents=True, exist_ok=True)
    deploy_device(username, container_name, video_back, video_front)


def destroy_device(username: str, container_name: str, wipe_data: bool = True) -> None:
    client = _client()
    try:
        c = client.containers.get(container_name)
        c.remove(force=True)
    except NotFound:
        pass
    if wipe_data:
        local_dir = CONTAINER_USERS_DATA_ROOT / username
        if local_dir.exists():
            shutil.rmtree(local_dir, ignore_errors=True)


def get_device_runtime_info(container_name: str, include_stats: bool = False) -> Dict[str, Any]:
    client = _client()
    try:
        c = client.containers.get(container_name)
        c.reload()
    except NotFound:
        return {
            "container_exists": False,
            "state": "not_created",
            "boot_completed": False,
            "cameras_ready": False,
            "started_at": None,
            "cpu_percent": None,
            "mem_mb": None,
        }

    running = c.status == "running"
    boot_completed = False
    cameras_ready = False
    if running:
        try:
            rc, out = c.exec_run(["getprop", "sys.boot_completed"], demux=False)
            boot_completed = (rc == 0 and out.decode("utf-8", errors="ignore").strip() == "1")
            if boot_completed:
                rc2, out2 = c.exec_run(["pidof", "android.hardware.camera.provider-V1-external-service"], demux=False)
                cameras_ready = (rc2 == 0 and bool(out2.strip()))
        except Exception:
            pass

    state = "stopped"
    if running:
        state = "ready" if boot_completed else "booting"

    cpu_percent: Optional[float] = None
    mem_mb: Optional[int] = None
    if running and include_stats:
        try:
            st = c.stats(stream=False)
            mem_usage = st.get("memory_stats", {}).get("usage", 0)
            mem_cache = st.get("memory_stats", {}).get("stats", {}).get("file", 0)
            mem_mb = max(0, int((mem_usage - mem_cache) / (1024 * 1024)))
            cpu_delta = (
                st.get("cpu_stats", {}).get("cpu_usage", {}).get("total_usage", 0)
                - st.get("precpu_stats", {}).get("cpu_usage", {}).get("total_usage", 0)
            )
            sys_delta = (
                st.get("cpu_stats", {}).get("system_cpu_usage", 0)
                - st.get("precpu_stats", {}).get("system_cpu_usage", 0)
            )
            online_cpus = st.get("cpu_stats", {}).get("online_cpus") or 1
            if sys_delta > 0 and cpu_delta >= 0:
                cpu_percent = round((cpu_delta / sys_delta) * online_cpus * 100.0, 1)
        except Exception:
            pass

    return {
        "container_exists": True,
        "state": state,
        "boot_completed": boot_completed,
        "cameras_ready": cameras_ready,
        "started_at": c.attrs.get("State", {}).get("StartedAt"),
        "cpu_percent": cpu_percent,
        "mem_mb": mem_mb,
    }
