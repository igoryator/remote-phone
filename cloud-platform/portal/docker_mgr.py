"""Docker SDK lifecycle manager for multi-tenant Redroid 14 virtual phone containers."""

from __future__ import annotations

import errno
import logging
import os
import shutil
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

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
REDROID_CPUS = float(os.environ.get("REDROID_CPUS", "0"))  # 0 = uncapped burst with equal cpu_shares (avoids CFS quota stalls)
CGROUP_ROOT = Path(os.environ.get("CGROUP_ROOT", "/sys/fs/cgroup"))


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


def _cgroup_dir(container_id: str) -> Optional[Path]:
    candidates = [
        CGROUP_ROOT / "system.slice" / f"docker-{container_id}.scope",
        CGROUP_ROOT / "docker" / container_id,
    ]
    for p in candidates:
        if p.is_dir():
            return p
    return None


def _read_cgroup_mem_swap_mb(container_id: str) -> Tuple[Optional[int], Optional[int]]:
    cg = _cgroup_dir(container_id)
    if cg is None:
        return None, None
    mem_mb: Optional[int] = None
    swap_mb: Optional[int] = None
    try:
        cur = int((cg / "memory.current").read_text().strip())
        mem_mb = max(0, cur // (1024 * 1024))
    except Exception:
        pass
    try:
        sw = int((cg / "memory.swap.current").read_text().strip())
        swap_mb = max(0, sw // (1024 * 1024))
    except Exception:
        pass
    return mem_mb, swap_mb


def _fallback_container_pss_mb(c: Any) -> Optional[int]:
    """Sum Proportional Set Size (PSS) inside container when host memory cgroup is disabled (e.g. Raspberry Pi OS)."""
    try:
        rc, out = c.exec_run(
            ["sh", "-c", "grep -h '^Pss:' /proc/[0-9]*/smaps_rollup 2>/dev/null"],
            demux=False,
        )
        if rc != 0 or not out:
            return None
        total_kb = 0
        for line in out.decode("utf-8", errors="ignore").splitlines():
            parts = line.split()
            if len(parts) >= 2 and parts[1].isdigit():
                total_kb += int(parts[1])
        return total_kb // 1024 if total_kb > 0 else None
    except Exception:
        return None


def _reclaim_cgroup_memory(container_id: str, target_bytes: int = 2 * 1024 * 1024 * 1024) -> None:
    """Ask Linux cgroup v2 to proactively page out a frozen container's memory to NVMe swap."""
    cg = _cgroup_dir(container_id)
    if cg is None:
        log.warning("Cgroup v2 dir not found for %s; skipping memory.reclaim", container_id[:12])
        return
    reclaim_file = cg / "memory.reclaim"
    if not reclaim_file.exists():
        return
    try:
        with open(reclaim_file, "w", encoding="utf-8") as f:
            f.write(f"{target_bytes}\n")
    except OSError as e:
        # Kernel returns EAGAIN when it reclaimed as much as possible short of target_bytes — that's normal!
        if e.errno != errno.EAGAIN:
            log.warning("memory.reclaim on %s raised %s", container_id[:12], e)


def apply_cpu_limits_to_existing() -> None:
    """Apply proportional cpu_shares fairness (and optional hard quota only if REDROID_CPUS > 0)."""
    try:
        client = _client()
        for c in client.containers.list(all=True, filters={"label": "app=remote-phone"}):
            hc = c.attrs.get("HostConfig", {})
            if REDROID_CPUS <= 0:
                if (hc.get("CpuQuota") or 0) > 0:
                    log.info("Removing hard CPU quota on %s (switching to proportional cpu_shares)", c.name)
                    c.update(cpu_quota=-1, cpu_shares=1024)
            else:
                cpu_period = 100_000
                cpu_quota = int(REDROID_CPUS * cpu_period)
                if (hc.get("NanoCpus") or 0) == 0 and (hc.get("CpuQuota") or 0) != cpu_quota:
                    log.info("Applying CPU cap %.2f vCPU to existing container %s", REDROID_CPUS, c.name)
                    c.update(cpu_period=cpu_period, cpu_quota=cpu_quota, cpu_shares=1024)
    except Exception as e:
        log.warning("Could not apply CPU limits to existing containers: %s", e)


def deploy_device(username: str, container_name: str, video_back: int, video_front: int) -> None:
    """Create (or start/unpause if already existing) an isolated Redroid container for a user."""
    client = _client()
    ensure_network()

    local_dir = _user_container_data_dir(username)
    local_dir.mkdir(parents=True, exist_ok=True)

    try:
        existing = client.containers.get(container_name)
        existing.reload()
        if existing.status == "paused":
            existing.unpause()
        elif existing.status != "running":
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
    nano_cpus = int(REDROID_CPUS * 1_000_000_000) if REDROID_CPUS > 0 else None
    log.info(
        "Deploying %s (image=%s, cpus=%.1f, mem=%s, cams=/dev/video%d,/dev/video%d)",
        container_name, REDROID_IMAGE, REDROID_CPUS, REDROID_MEM_LIMIT, video_back, video_front,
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
        cpu_shares=1024,
        nano_cpus=nano_cpus,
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
        if c.status == "paused":
            c.unpause()
        elif c.status != "running":
            c.start()
    except NotFound:
        deploy_device(username, container_name, video_back, video_front)


def hibernate_device(container_name: str) -> Dict[str, Optional[int]]:
    """Freeze container (0% CPU) and page out anonymous RAM to NVMe swap via cgroup v2 memory.reclaim."""
    client = _client()
    try:
        c = client.containers.get(container_name)
        c.reload()
    except NotFound:
        raise RuntimeError(f"Container {container_name} does not exist")

    if c.status == "running":
        # Ensure screen is asleep & locked before freezing
        try:
            c.exec_run(["input", "keyevent", "KEYCODE_SLEEP"], demux=False)
        except Exception:
            pass
        c.pause()
    elif c.status != "paused":
        raise RuntimeError(f"Cannot hibernate container in state '{c.status}'")

    _reclaim_cgroup_memory(c.id, target_bytes=2 * 1024 * 1024 * 1024)
    mem_mb, swap_mb = _read_cgroup_mem_swap_mb(c.id)
    log.info("Hibernated %s -> RAM=%s MiB, NVMe swap=%s MiB", container_name, mem_mb, swap_mb)
    return {"mem_mb": mem_mb, "swap_mb": swap_mb}


def wake_device(container_name: str, username: str, video_back: int, video_front: int) -> str:
    """Instantly unpause a hibernated container (~0.2s) or start a stopped one."""
    client = _client()
    try:
        c = client.containers.get(container_name)
        c.reload()
    except NotFound:
        deploy_device(username, container_name, video_back, video_front)
        return "deployed"

    if c.status == "paused":
        c.unpause()
        log.info("Woke hibernated container %s", container_name)
        return "woken"
    if c.status != "running":
        c.start()
        log.info("Started stopped container %s", container_name)
        return "started"
    return "already_running"


def stop_device(container_name: str) -> None:
    client = _client()
    try:
        c = client.containers.get(container_name)
        c.reload()
        if c.status == "paused":
            c.unpause()
        if c.status in ("running", "paused"):
            c.stop(timeout=15)
    except NotFound:
        pass


def restart_device(container_name: str) -> None:
    client = _client()
    try:
        c = client.containers.get(container_name)
        c.reload()
        if c.status == "paused":
            c.unpause()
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
            "swap_mb": None,
        }

    if c.status == "paused":
        mem_mb, swap_mb = _read_cgroup_mem_swap_mb(c.id)
        return {
            "container_exists": True,
            "state": "hibernated",
            "boot_completed": True,
            "cameras_ready": True,
            "started_at": c.attrs.get("State", {}).get("StartedAt"),
            "cpu_percent": 0.0,
            "mem_mb": mem_mb,
            "swap_mb": swap_mb,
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
    swap_mb: Optional[int] = None
    if running:
        _, swap_mb = _read_cgroup_mem_swap_mb(c.id)
    if running and include_stats:
        try:
            st = c.stats(stream=False)
            mem_usage = st.get("memory_stats", {}).get("usage", 0)
            mem_cache = st.get("memory_stats", {}).get("stats", {}).get("file", 0)
            if mem_usage > 0:
                mem_mb = max(0, int((mem_usage - mem_cache) / (1024 * 1024)))
            else:
                mem_mb = _fallback_container_pss_mb(c)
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
        "swap_mb": swap_mb,
    }
