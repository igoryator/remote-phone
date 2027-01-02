#!/usr/bin/env python3
"""
Multi-Tenant TLS 1.3 Streaming Gateway for Remote Phone Cloud.

- Listens on a single TLS 1.3 port (:9443) using Caddy's auto-managed Let's Encrypt cert.
- Authenticates each incoming client via CH_CONTROL / CTRL_AUTH (0x19) pairing token
  against the shared portal SQLite DB (/data/portal.db).
- Routes each authenticated user to their isolated Redroid container (rp-phone-<user>:5555)
  and dedicated host v4l2loopback pair (/dev/video6X, /dev/video6Y), with unique ADB
  port-forward slots and zero cross-tenant device leakage.
- Preserves full low-latency backpressure, TIOCOUTQ ABR telemetry, audio priority,
  and direct zero-transcode camera passthrough.
"""

import array
import asyncio
import collections
import fcntl
import glob
import json
import logging
import os
import socket
import sqlite3
import ssl
import struct
import termios
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Deque, Dict, Optional, Tuple

try:
    import websockets
    from websockets.exceptions import ConnectionClosed as WsConnectionClosed
except ImportError:
    websockets = None  # type: ignore
    WsConnectionClosed = ConnectionError  # type: ignore

from v4l2_writer import V4l2CameraWriter

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
)
log = logging.getLogger("rp-gateway")

PROTO_VERSION = 0x01
HEADER_STRUCT = struct.Struct(">BBBBII")
HEADER_SIZE = HEADER_STRUCT.size

CH_CONTROL = 0x01
CH_VIDEO = 0x02
CH_TELEMETRY = 0x03
CH_AUDIO_DOWN = 0x04
CH_AUDIO_UP = 0x05
CH_CAMERA_UP = 0x07

CTRL_HELLO_ACK = 0x01
CTRL_STREAM_CONFIG = 0x02
CTRL_CAMERA_REQUEST = 0x03
CTRL_AUTH_RESULT = 0x04
CTRL_HELLO = 0x10
CTRL_SET_BITRATE = 0x14
CTRL_SET_STREAM_PROFILE = 0x15
CTRL_REQUEST_KEYFRAME = 0x16
CTRL_SET_AUDIO_STATE = 0x18
CTRL_AUTH = 0x19

AUTH_OK = 0
AUTH_INVALID = 1
AUTH_UNAVAILABLE = 2
AUTH_ERROR = 3

MAX_AUDIO_QUEUE_PACKETS = 8
VIDEO_FLAG_KEYFRAME = 0x01
VIDEO_FLAG_CONFIG = 0x02

TEL_PING = 0x01
TEL_PONG = 0x02
PING_STRUCT = struct.Struct(">QIHH")
PONG_STRUCT = struct.Struct(">QQIHHHIIHH")

MAX_PAYLOAD = 4 * 1024 * 1024
MAX_VIDEO_QUEUE_BYTES_FLOOR = 48 * 1024
MAX_VIDEO_QUEUE_BYTES_CEIL = 192 * 1024
MAX_VIDEO_QUEUE_AGE_MS = 90

DOMAIN = os.environ.get("DOMAIN", "remotephone.example.com")
LISTEN_HOST = os.environ.get("LISTEN_HOST", "0.0.0.0")
LISTEN_PORT = int(os.environ.get("LISTEN_PORT", "9443"))
WS_LISTEN_PORT = int(os.environ.get("WS_LISTEN_PORT", "9444"))
DB_PATH = os.environ.get("DB_PATH", "/data/portal.db")
CERTS_ROOT = os.environ.get("CERTS_ROOT", "/certs/caddy/certificates")
TLS_CERT_FILE = os.environ.get("TLS_CERT_FILE", "")
TLS_KEY_FILE = os.environ.get("TLS_KEY_FILE", "")
BASE_AGENT_PORT = int(os.environ.get("BASE_AGENT_PORT", "27200"))
PORTAL_INTERNAL_URL = os.environ.get("PORTAL_INTERNAL_URL", "http://rp-portal:8080").rstrip("/")
INTERNAL_API_SECRET = os.environ.get("INTERNAL_API_SECRET", "")
AGENT_SOCKET_NAME = os.environ.get("AGENT_SOCKET_NAME", "remote_phone_agent")
AGENT_JAR_SRC = "/app/remote-phone-agent.jar"
AGENT_JAR_DST = "/data/local/tmp/remote-phone-agent.jar"
X264_BIN_SRC = "/app/remote-x264-enc"
X264_BIN_DST = "/data/local/tmp/remote-x264-enc"


def now_ms() -> int:
    return int(time.monotonic() * 1000)


def get_kernel_tx_queue_bytes(sock: Optional[socket.socket]) -> int:
    if sock is None:
        return 0
    try:
        buf = array.array("i", [0])
        fcntl.ioctl(sock.fileno(), termios.TIOCOUTQ, buf)
        return max(0, int(buf[0]))
    except OSError:
        return 0


def configure_tcp_socket(sock: Optional[socket.socket]) -> None:
    if sock is None:
        return
    try:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    except OSError:
        pass
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
    except OSError:
        pass
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 64 * 1024)
    except OSError:
        pass


@dataclass
class DeviceTarget:
    user_id: int
    username: str
    container_name: str
    slot: int
    video_back: int
    video_front: int
    pairing_token: str

    @property
    def adb_addr(self) -> str:
        return f"{self.container_name}:5555"

    @property
    def local_agent_port(self) -> int:
        return BASE_AGENT_PORT + self.slot


def lookup_token(token: str) -> Optional[DeviceTarget]:
    if not token or not os.path.exists(DB_PATH):
        return None
    conn = sqlite3.connect(DB_PATH, timeout=10.0)
    conn.row_factory = sqlite3.Row
    try:
        row = conn.execute(
            """
            SELECT u.id AS user_id, u.username, u.is_active,
                   d.container_name, d.slot, d.video_back, d.video_front, d.pairing_token
            FROM devices d
            JOIN users u ON u.id = d.user_id
            WHERE d.pairing_token = ? AND u.is_active = 1
            """,
            (token,),
        ).fetchone()
        if row is None:
            return None
        conn.execute(
            "UPDATE devices SET last_connected_at = ? WHERE pairing_token = ?",
            (int(time.time()), token),
        )
        conn.commit()
        return DeviceTarget(
            user_id=row["user_id"],
            username=row["username"],
            container_name=row["container_name"],
            slot=row["slot"],
            video_back=row["video_back"],
            video_front=row["video_front"],
            pairing_token=row["pairing_token"],
        )
    finally:
        conn.close()


def reset_all_connected_flags() -> None:
    if not os.path.exists(DB_PATH):
        return
    try:
        conn = sqlite3.connect(DB_PATH, timeout=10.0)
        try:
            conn.execute("UPDATE devices SET is_connected = 0")
            conn.commit()
        finally:
            conn.close()
    except Exception as e:
        log.warning("Could not reset is_connected flags: %s", e)


def set_device_connected(user_id: int, connected: bool) -> None:
    if not os.path.exists(DB_PATH):
        return
    now = int(time.time())
    try:
        conn = sqlite3.connect(DB_PATH, timeout=10.0)
        try:
            if connected:
                conn.execute(
                    "UPDATE devices SET is_connected = 1, last_connected_at = ? WHERE user_id = ?",
                    (now, user_id),
                )
            else:
                conn.execute(
                    "UPDATE devices SET is_connected = 0, last_disconnected_at = ? WHERE user_id = ?",
                    (now, user_id),
                )
            conn.commit()
        finally:
            conn.close()
    except Exception as e:
        log.warning("Could not update is_connected for user %d: %s", user_id, e)


def wake_device_via_portal_sync(username: str) -> str:
    if not INTERNAL_API_SECRET:
        return "skipped"
    req = urllib.request.Request(
        f"{PORTAL_INTERNAL_URL}/internal/wake/{username}",
        method="POST",
        headers={"X-Internal-Secret": INTERNAL_API_SECRET},
        data=b"",
    )
    with urllib.request.urlopen(req, timeout=20) as resp:
        data = json.loads(resp.read().decode("utf-8", errors="ignore") or "{}")
        return str(data.get("action", "ok"))


class AdbAgentManager:
    """Manages ADB connection, agent JAR deployment, process lifecycle, and port forward for one device."""

    def __init__(self, target: DeviceTarget) -> None:
        self.target = target
        self._agent_proc: Optional[asyncio.subprocess.Process] = None
        self._lock = asyncio.Lock()

    async def _run_adb(self, *args: str, check: bool = False) -> Tuple[int, str, str]:
        proc = await asyncio.create_subprocess_exec(
            "adb", *args,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        out_b, err_b = await proc.communicate()
        out = out_b.decode("utf-8", errors="replace").strip()
        err = err_b.decode("utf-8", errors="replace").strip()
        if check and proc.returncode != 0:
            raise RuntimeError(f"adb {' '.join(args)} failed ({proc.returncode}): {err or out}")
        return proc.returncode or 0, out, err

    async def ensure_ready(self, force_restart: bool = False) -> None:
        addr = self.target.adb_addr
        local_port = self.target.local_agent_port
        async with self._lock:
            for attempt in range(6):
                rc, out, err = await self._run_adb("connect", addr)
                if rc == 0 and ("connected" in out.lower() or "already connected" in out.lower()):
                    rc_chk, out_chk, _ = await self._run_adb("-s", addr, "get-state")
                    if rc_chk == 0 and out_chk.strip() == "device":
                        break
                    await self._run_adb("disconnect", addr)
                log.warning("[%s] Waiting for ADB %s (%d/6): %s %s", self.target.username, addr, attempt + 1, out, err)
                await asyncio.sleep(1.0)
            else:
                raise RuntimeError("Your cloud phone is stopped or unreachable — start it in the web dashboard")

            # Wait for Android system_server boot_completed
            for attempt in range(30):
                rc, out, _ = await self._run_adb("-s", addr, "shell", "getprop", "sys.boot_completed")
                if rc == 0 and out.strip() == "1":
                    break
                if attempt % 5 == 0:
                    log.info("[%s] Waiting for Android boot_completed (%d/30)...", self.target.username, attempt + 1)
                await asyncio.sleep(1)
            else:
                raise RuntimeError("Your cloud phone is still booting — please retry in a few seconds")

            if not force_restart and self._agent_proc is not None and self._agent_proc.returncode is None:
                await self._run_adb(
                    "-s", addr, "forward",
                    f"tcp:{local_port}",
                    f"localabstract:{AGENT_SOCKET_NAME}",
                )
                return

            # Fast path after hibernation wake or gateway restart: verify abstract socket is actually listening
            if not force_restart:
                rc_sock, _, _ = await self._run_adb(
                    "-s", addr, "shell", f"grep -q '@{AGENT_SOCKET_NAME}' /proc/net/unix"
                )
                if rc_sock == 0:
                    await self._run_adb(
                        "-s", addr, "forward",
                        f"tcp:{local_port}",
                        f"localabstract:{AGENT_SOCKET_NAME}",
                        check=True,
                    )
                    log.info("[%s] Reused running agent on 127.0.0.1:%d -> %s", self.target.username, local_port, addr)
                    return

            await self._run_adb(
                "-s", addr, "shell",
                "pkill -f com.igoryator.remotephone.agent.Main || true; pkill -f remote-x264-enc || true",
            )

            await self._run_adb("-s", addr, "push", AGENT_JAR_SRC, AGENT_JAR_DST, check=True)
            await self._run_adb("-s", addr, "shell", f"chmod 644 {AGENT_JAR_DST}")
            if os.path.exists(X264_BIN_SRC):
                await self._run_adb("-s", addr, "push", X264_BIN_SRC, X264_BIN_DST, check=True)
                await self._run_adb("-s", addr, "shell", f"chmod 755 {X264_BIN_DST}")

            log.info("[%s] Starting remote-phone-agent inside %s...", self.target.username, addr)
            cmd = (
                f"CLASSPATH={AGENT_JAR_DST} exec app_process / "
                f"com.igoryator.remotephone.agent.Main {AGENT_SOCKET_NAME}"
            )
            self._agent_proc = await asyncio.create_subprocess_exec(
                "adb", "-s", addr, "shell", cmd,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
            asyncio.create_task(self._drain_agent_logs(self._agent_proc))

            # Wait until app_process actually binds localabstract:<AGENT_SOCKET_NAME> (up to 5s after NVMe wake)
            for _ in range(50):
                rc_up, _, _ = await self._run_adb(
                    "-s", addr, "shell", f"grep -q '@{AGENT_SOCKET_NAME}' /proc/net/unix"
                )
                if rc_up == 0:
                    break
                await asyncio.sleep(0.1)

            await self._run_adb(
                "-s", addr, "forward",
                f"tcp:{local_port}",
                f"localabstract:{AGENT_SOCKET_NAME}",
                check=True,
            )
            log.info("[%s] Agent ready on 127.0.0.1:%d -> %s", self.target.username, local_port, addr)

    async def _drain_agent_logs(self, proc: asyncio.subprocess.Process) -> None:
        tag = f"agent:{self.target.username}"
        async def _pipe(stream: Optional[asyncio.StreamReader]) -> None:
            if stream is None:
                return
            while True:
                line = await stream.readline()
                if not line:
                    break
                log.info("[%s] %s", tag, line.decode("utf-8", errors="replace").rstrip())

        await asyncio.gather(_pipe(proc.stdout), _pipe(proc.stderr))
        rc = await proc.wait()
        log.warning("[%s] Agent exited with code %s", tag, rc)

    async def connect_agent(self) -> Tuple[asyncio.StreamReader, asyncio.StreamWriter]:
        for force_restart in (False, True):
            await self.ensure_ready(force_restart=force_restart)
            last_err: Optional[Exception] = None
            for _ in range(6):
                try:
                    reader, writer = await asyncio.open_connection("127.0.0.1", self.target.local_agent_port)
                    configure_tcp_socket(writer.get_extra_info("socket"))
                    return reader, writer
                except OSError as e:
                    last_err = e
                    await asyncio.sleep(0.2)
            if self._agent_proc is not None and self._agent_proc.returncode is None:
                self._agent_proc.terminate()
            self._agent_proc = None
            if force_restart:
                raise RuntimeError(f"Could not connect to agent socket: {last_err}")
        raise RuntimeError("Could not connect to agent socket")


@dataclass
class QueuedPacket:
    raw: bytes
    enqueued_ms: int
    is_video: bool
    flags: int


class RollingRateTracker:
    def __init__(self, window_ms: int = 1000) -> None:
        self.window_ms = window_ms
        self._samples: Deque[Tuple[int, int]] = collections.deque()
        self._total = 0

    def add(self, amount: int, ts_ms: Optional[int] = None) -> None:
        t = now_ms() if ts_ms is None else ts_ms
        self._samples.append((t, amount))
        self._total += amount
        self._prune(t)

    def _prune(self, now: int) -> None:
        cutoff = now - self.window_ms
        while self._samples and self._samples[0][0] < cutoff:
            _, amt = self._samples.popleft()
            self._total -= amt

    def rate_per_sec(self) -> float:
        t = now_ms()
        self._prune(t)
        return self._total * (1000.0 / self.window_ms)

    def count_per_sec(self) -> float:
        t = now_ms()
        self._prune(t)
        return len(self._samples) * (1000.0 / self.window_ms)


async def read_packet(reader: asyncio.StreamReader) -> Tuple[int, int, int, int, bytes]:
    hdr = await reader.readexactly(HEADER_SIZE)
    version, channel, msg_type, flags, seq, payload_len = HEADER_STRUCT.unpack(hdr)
    if version != PROTO_VERSION:
        raise ValueError(f"Unsupported protocol version {version}")
    if payload_len > MAX_PAYLOAD:
        raise ValueError(f"Payload too large: {payload_len}")
    payload = await reader.readexactly(payload_len) if payload_len > 0 else b""
    return channel, msg_type, flags, seq, payload


def pack_packet(channel: int, msg_type: int, flags: int, seq: int, payload: bytes) -> bytes:
    return HEADER_STRUCT.pack(PROTO_VERSION, channel, msg_type, flags, seq, len(payload)) + payload


def pack_auth_result(status_code: int, message: str) -> bytes:
    payload = bytes([status_code]) + message.encode("utf-8")
    return pack_packet(CH_CONTROL, CTRL_AUTH_RESULT, 0, 0, payload)


class DeviceBridge:
    """Holds per-device ADB manager, V4L2 camera writer, and active client session."""

    def __init__(self, target: DeviceTarget, v4l2_writer: Optional[V4l2CameraWriter] = None) -> None:
        self.target = target
        self.agent_manager = AdbAgentManager(target)
        if v4l2_writer is not None:
            self.v4l2_writer = v4l2_writer
        else:
            self.v4l2_writer = V4l2CameraWriter(
                back_dev=f"/dev/video{target.video_back}",
                front_dev=f"/dev/video{target.video_front}",
            )
            self.v4l2_writer.open_all()
        self.active_session: Optional["ClientSession"] = None
        self.session_lock = asyncio.Lock()


class ClientSession:
    def __init__(
        self,
        user_id: int,
        username: str,
        client_reader: asyncio.StreamReader,
        client_writer: asyncio.StreamWriter,
        agent_manager: AdbAgentManager,
        v4l2_writer: V4l2CameraWriter,
    ) -> None:
        self.user_id = user_id
        self.username = username
        self.client_reader = client_reader
        self.client_writer = client_writer
        self.agent_manager = agent_manager
        self.v4l2_writer = v4l2_writer
        self.peer = client_writer.get_extra_info("peername")
        self.client_sock: Optional[socket.socket] = client_writer.get_extra_info("socket")
        configure_tcp_socket(self.client_sock)

        self.agent_reader: Optional[asyncio.StreamReader] = None
        self.agent_writer: Optional[asyncio.StreamWriter] = None

        self.closed = False
        self._send_wakeup = asyncio.Event()
        self._ctrl_queue: Deque[QueuedPacket] = collections.deque()
        self._audio_queue: Deque[QueuedPacket] = collections.deque()
        self._video_queue: Deque[QueuedPacket] = collections.deque()
        self._video_queue_bytes = 0

        self._pong_seq = 0
        self._ctrl_to_agent_seq = 0
        self._dropped_since_pong = 0
        self._need_keyframe_after_drop = False
        self._last_kf_req_ms = 0

        self._encode_rate = RollingRateTracker(1000)
        self._tx_rate = RollingRateTracker(1000)
        self._last_video_frame_ms = 0
        self._active_gap_ewma_ms = 0.0
        self._last_active_burst_ms = 0
        self._configured_bitrate_bps = 1_500_000
        self._current_width = 720
        self._current_height = 1280
        self._cam_up_frames = 0
        self._audio_up_pkts = 0
        self._tasks: list[asyncio.Task] = []

    async def run(self) -> None:
        log.info("[%s] Streaming session started for %s", self.username, self.peer)
        set_device_connected(self.user_id, True)
        try:
            self.agent_reader, self.agent_writer = await self.agent_manager.connect_agent()
            # Notify client that authentication & agent connection succeeded
            self.client_writer.write(pack_auth_result(AUTH_OK, "OK"))
            await self.client_writer.drain()

            self._tasks = [
                asyncio.create_task(self._client_to_agent_loop(), name="c2a"),
                asyncio.create_task(self._agent_to_client_loop(), name="a2c"),
                asyncio.create_task(self._client_writer_loop(), name="writer"),
            ]
            done, pending = await asyncio.wait(self._tasks, return_when=asyncio.FIRST_COMPLETED)
            for t in pending:
                t.cancel()
            for t in done:
                exc = t.exception()
                if exc and not isinstance(exc, (asyncio.IncompleteReadError, ConnectionError, asyncio.CancelledError)):
                    log.warning("[%s] Session task %s error: %s", self.username, t.get_name(), exc)
        except Exception as e:
            log.warning("[%s] Session setup failed for %s: %s", self.username, self.peer, e)
            try:
                self.client_writer.write(pack_auth_result(AUTH_UNAVAILABLE, str(e)))
                await self.client_writer.drain()
            except Exception:
                pass
        finally:
            await self.close()
            set_device_connected(self.user_id, False)
            log.info("[%s] Client disconnected: %s", self.username, self.peer)

    async def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        self._send_wakeup.set()
        for t in self._tasks:
            if not t.done():
                t.cancel()
        for w in (self.agent_writer, self.client_writer):
            if w is not None:
                try:
                    w.close()
                    await w.wait_closed()
                except Exception:
                    pass

    def _enqueue_ctrl(self, raw: bytes) -> None:
        self._ctrl_queue.append(QueuedPacket(raw=raw, enqueued_ms=now_ms(), is_video=False, flags=0))
        self._send_wakeup.set()

    def _enqueue_audio(self, raw: bytes) -> None:
        while len(self._audio_queue) >= MAX_AUDIO_QUEUE_PACKETS:
            self._audio_queue.popleft()
        self._audio_queue.append(QueuedPacket(raw=raw, enqueued_ms=now_ms(), is_video=False, flags=0))
        self._send_wakeup.set()

    def _dynamic_queue_byte_limit(self) -> int:
        budget = max(1, self._configured_bitrate_bps // 64)
        return max(MAX_VIDEO_QUEUE_BYTES_FLOOR, min(MAX_VIDEO_QUEUE_BYTES_CEIL, budget))

    def _enqueue_video(self, raw: bytes, flags: int) -> None:
        t = now_ms()
        is_important = bool(flags & (VIDEO_FLAG_CONFIG | VIDEO_FLAG_KEYFRAME))
        q_limit = self._dynamic_queue_byte_limit()

        if not is_important:
            while self._video_queue and (
                self._video_queue_bytes + len(raw) > q_limit
                or (t - self._video_queue[0].enqueued_ms) > MAX_VIDEO_QUEUE_AGE_MS
            ):
                head = self._video_queue[0]
                if head.flags & VIDEO_FLAG_CONFIG:
                    break
                popped = self._video_queue.popleft()
                self._video_queue_bytes -= len(popped.raw)
                self._dropped_since_pong += 1
                self._need_keyframe_after_drop = True

            if self._video_queue_bytes + len(raw) > q_limit:
                self._dropped_since_pong += 1
                self._need_keyframe_after_drop = True
                self._maybe_request_keyframe(t)
                return

        if self._need_keyframe_after_drop:
            if flags & VIDEO_FLAG_KEYFRAME:
                self._need_keyframe_after_drop = False
            elif not (flags & VIDEO_FLAG_CONFIG):
                self._dropped_since_pong += 1
                self._maybe_request_keyframe(t)
                return

        self._video_queue.append(QueuedPacket(raw=raw, enqueued_ms=t, is_video=True, flags=flags))
        self._video_queue_bytes += len(raw)
        self._send_wakeup.set()

    def _maybe_request_keyframe(self, t_ms: int) -> None:
        if t_ms - self._last_kf_req_ms < 400:
            return
        self._last_kf_req_ms = t_ms
        if self.agent_writer is not None and not self.agent_writer.is_closing():
            self._ctrl_to_agent_seq += 1
            pkt = pack_packet(CH_CONTROL, CTRL_REQUEST_KEYFRAME, 0, self._ctrl_to_agent_seq, b"")
            self.agent_writer.write(pkt)

    async def _client_to_agent_loop(self) -> None:
        assert self.agent_writer is not None
        while not self.closed:
            channel, msg_type, flags, seq, payload = await read_packet(self.client_reader)

            if channel == CH_TELEMETRY and msg_type == TEL_PING:
                if len(payload) >= PING_STRUCT.size:
                    client_ts_ms, _, _, _ = PING_STRUCT.unpack_from(payload, 0)
                    self._send_pong(client_ts_ms)
                continue

            if channel == CH_CONTROL:
                if msg_type == CTRL_HELLO and len(payload) >= 10:
                    w, h, _fps, br, _tier = struct.unpack_from(">HHBIB", payload, 0)
                    self._current_width = w
                    self._current_height = h
                    self._configured_bitrate_bps = br
                    log.info("[%s] HELLO: %dx%d @ %dfps, %d kbps (tier %d)", self.username, w, h, _fps, br // 1000, _tier)
                elif msg_type == CTRL_SET_BITRATE and len(payload) >= 4:
                    (br,) = struct.unpack_from(">I", payload, 0)
                    self._configured_bitrate_bps = br
                elif msg_type == CTRL_SET_STREAM_PROFILE and len(payload) >= 10:
                    w, h, fps, br, tier = struct.unpack_from(">HHBIB", payload, 0)
                    self._current_width = w
                    self._current_height = h
                    self._configured_bitrate_bps = br
                    log.info("[%s] ABR Profile -> %dx%d @ %dfps, %d kbps (tier %d)", self.username, w, h, fps, br // 1000, tier)
                elif msg_type == CTRL_SET_AUDIO_STATE and len(payload) >= 2:
                    log.info("[%s] Audio state -> speaker=%d mic=%d", self.username, payload[0], payload[1])

                raw = pack_packet(channel, msg_type, flags, seq, payload)
                self.agent_writer.write(raw)
                await self.agent_writer.drain()
            elif channel == CH_AUDIO_UP:
                self._audio_up_pkts += 1
                if self._audio_up_pkts == 1 or self._audio_up_pkts % 250 == 0:
                    peak = 0
                    if msg_type == 0x02 and len(payload) > 8:
                        samples = payload[8:]
                        for i in range(0, len(samples) - 1, 2):
                            v = abs(struct.unpack_from("<h", samples, i)[0])
                            if v > peak:
                                peak = v
                    log.info("[%s] Audio uplink: type=%d pkts=%d len=%d peak=%d",
                             self.username, msg_type, self._audio_up_pkts, len(payload), peak)
                raw = pack_packet(channel, msg_type, flags, seq, payload)
                self.agent_writer.write(raw)
                await self.agent_writer.drain()
            elif channel == CH_CAMERA_UP:
                if msg_type == 0x01 and len(payload) > 12:
                    facing = 1 if (flags & 0x01) else 0
                    jpeg = payload[12:]
                    ok = self.v4l2_writer.write_frame(facing, jpeg)
                    self._cam_up_frames += 1
                    if self._cam_up_frames == 1 or self._cam_up_frames % 150 == 0:
                        log.info("[%s] Camera uplink: facing=%d frames=%d len=%d ok=%s",
                                 self.username, facing, self._cam_up_frames, len(jpeg), ok)

    def _send_pong(self, client_ts_ms: int) -> None:
        t = now_ms()
        kernel_q = get_kernel_tx_queue_bytes(self.client_sock)
        total_q_bytes = self._video_queue_bytes + kernel_q
        app_q_ms = (t - self._video_queue[0].enqueued_ms) if self._video_queue else 0
        tx_bps = max(1.0, self._tx_rate.rate_per_sec() * 8.0)
        # Ignore a single in-flight frame (~16 KB) and use at least configured_bitrate_bps as
        # the drain-rate floor so idle->burst transitions don't report false 300ms queue spikes
        # on direct TLS sockets (which previously throttled native Android ABR to ~1.3 Mbps).
        effective_kernel_q = max(0, kernel_q - 16384)
        drain_bps = max(tx_bps, float(self._configured_bitrate_bps), 1_000_000.0)
        kernel_q_ms = int((effective_kernel_q * 8.0 * 1000.0) / drain_bps) if effective_kernel_q > 0 else 0
        send_q_ms = min(65535, max(app_q_ms, kernel_q_ms))

        dropped = min(65535, self._dropped_since_pong)
        self._dropped_since_pong = 0

        if self._active_gap_ewma_ms > 1.0 and (t - self._last_active_burst_ms) <= 2000:
            reported_fps = min(120.0, 1000.0 / self._active_gap_ewma_ms)
        else:
            reported_fps = self._encode_rate.count_per_sec()
        encode_fps_x10 = min(65535, int(reported_fps * 10.0))
        tx_bps_int = min(0xFFFFFFFF, int(self._tx_rate.rate_per_sec() * 8.0))

        payload = PONG_STRUCT.pack(
            client_ts_ms,
            t,
            min(0xFFFFFFFF, total_q_bytes),
            send_q_ms,
            dropped,
            encode_fps_x10,
            tx_bps_int,
            self._configured_bitrate_bps,
            self._current_width,
            self._current_height,
        )
        self._pong_seq += 1
        self._enqueue_ctrl(pack_packet(CH_TELEMETRY, TEL_PONG, 0, self._pong_seq, payload))

    async def _agent_to_client_loop(self) -> None:
        assert self.agent_reader is not None
        while not self.closed:
            channel, msg_type, flags, seq, payload = await read_packet(self.agent_reader)
            raw = pack_packet(channel, msg_type, flags, seq, payload)

            if channel == CH_VIDEO:
                if not (flags & VIDEO_FLAG_CONFIG):
                    t = now_ms()
                    self._encode_rate.add(len(payload), t)
                    if self._last_video_frame_ms > 0:
                        gap = t - self._last_video_frame_ms
                        if 5 <= gap <= 120:
                            if self._active_gap_ewma_ms <= 0.0:
                                self._active_gap_ewma_ms = float(gap)
                            else:
                                self._active_gap_ewma_ms = self._active_gap_ewma_ms * 0.75 + gap * 0.25
                            self._last_active_burst_ms = t
                    self._last_video_frame_ms = t
                self._enqueue_video(raw, flags)
            elif channel == CH_AUDIO_DOWN:
                self._enqueue_audio(raw)
            else:
                if channel == CH_CONTROL and msg_type == CTRL_STREAM_CONFIG and len(payload) >= 15:
                    _dw, _dh, _rot, vw, vh, fps, br, tier = struct.unpack_from(">HHBHHBIB", payload, 0)
                    self._current_width = vw
                    self._current_height = vh
                    self._configured_bitrate_bps = br
                    log.info("[%s] STREAM_CONFIG: %dx%d @ %dfps, %d kbps (tier %d)", self.username, vw, vh, fps, br // 1000, tier)
                elif channel == CH_CONTROL and msg_type == CTRL_CAMERA_REQUEST and len(payload) >= 7:
                    facing, active, cw, chh, cfps = struct.unpack_from(">BBHHB", payload, 0)
                    log.info("[%s] Camera HAL -> facing=%s active=%d (%dx%d@%d)",
                             self.username, "FRONT" if facing == 1 else "BACK", active, cw, chh, cfps)
                self._enqueue_ctrl(raw)

    async def _client_writer_loop(self) -> None:
        while not self.closed:
            if not self._ctrl_queue and not self._audio_queue and not self._video_queue:
                self._send_wakeup.clear()
                await self._send_wakeup.wait()
                continue

            while self._ctrl_queue:
                pkt = self._ctrl_queue.popleft()
                self.client_writer.write(pkt.raw)
                await self.client_writer.drain()

            while self._audio_queue:
                pkt = self._audio_queue.popleft()
                self.client_writer.write(pkt.raw)
                await self.client_writer.drain()
                self._tx_rate.add(len(pkt.raw))

            if self._video_queue:
                pkt = self._video_queue.popleft()
                self._video_queue_bytes -= len(pkt.raw)
                self.client_writer.write(pkt.raw)
                await self.client_writer.drain()
                self._tx_rate.add(len(pkt.raw))


class WebSocketReaderAdapter:
    """Adapts a binary WebSocket connection to asyncio.StreamReader.readexactly()."""

    def __init__(self, ws: Any) -> None:
        self._ws = ws
        self._buf = bytearray()

    async def readexactly(self, n: int) -> bytes:
        while len(self._buf) < n:
            try:
                msg = await self._ws.recv()
            except WsConnectionClosed:
                raise asyncio.IncompleteReadError(bytes(self._buf), n)
            if isinstance(msg, str):
                msg = msg.encode("utf-8")
            if not msg:
                raise asyncio.IncompleteReadError(bytes(self._buf), n)
            self._buf.extend(msg)
        out = bytes(self._buf[:n])
        del self._buf[:n]
        return out


class WebSocketWriterAdapter:
    """Adapts a binary WebSocket connection to asyncio.StreamWriter interface."""

    def __init__(self, ws: Any) -> None:
        self._ws = ws
        self._pending = bytearray()
        self._closed = False

    def get_extra_info(self, name: str, default: Any = None) -> Any:
        if name == "peername":
            return getattr(self._ws, "remote_address", default)
        if name == "socket":
            transport = getattr(self._ws, "transport", None)
            if transport is not None:
                return transport.get_extra_info("socket", default)
        return default

    def write(self, data: bytes) -> None:
        if not self._closed:
            self._pending.extend(data)

    async def drain(self) -> None:
        if self._closed or not self._pending:
            return
        chunk = bytes(self._pending)
        self._pending.clear()
        try:
            await self._ws.send(chunk)
        except WsConnectionClosed as e:
            self._closed = True
            raise ConnectionResetError(str(e))

    def close(self) -> None:
        self._closed = True

    async def wait_closed(self) -> None:
        try:
            await self._ws.close()
        except Exception:
            pass


def find_caddy_cert_pair(domain: str) -> Optional[Tuple[str, str]]:
    if TLS_CERT_FILE and TLS_KEY_FILE:
        if os.path.isfile(TLS_CERT_FILE) and os.path.isfile(TLS_KEY_FILE):
            return TLS_CERT_FILE, TLS_KEY_FILE
        return None
    pattern = os.path.join(CERTS_ROOT, "*", domain, f"{domain}.crt")
    matches = sorted(glob.glob(pattern))
    for crt in matches:
        key = crt[:-4] + ".key"
        if os.path.isfile(crt) and os.path.isfile(key):
            return crt, key
    return None


class CloudGateway:
    def __init__(self) -> None:
        self._bridges: Dict[str, DeviceBridge] = {}
        self._bridges_lock = asyncio.Lock()
        self._v4l2_writers: Dict[int, V4l2CameraWriter] = {}
        self._ssl_ctx: Optional[ssl.SSLContext] = None
        self._cert_paths: Optional[Tuple[str, str]] = None
        self._cert_mtime: float = 0.0

    def _preopen_all_v4l2_slots(self) -> None:
        max_slots = int(os.environ.get("MAX_SLOTS", "4"))
        video_start = int(os.environ.get("VIDEO_START", "60"))
        for slot in range(max_slots):
            back = f"/dev/video{video_start + slot * 2}"
            front = f"/dev/video{video_start + slot * 2 + 1}"
            if os.path.exists(back) or os.path.exists(front):
                w = V4l2CameraWriter(back_dev=back, front_dev=front)
                w.open_all()
                self._v4l2_writers[slot] = w

    async def _get_bridge(self, target: DeviceTarget) -> DeviceBridge:
        async with self._bridges_lock:
            bridge = self._bridges.get(target.container_name)
            if bridge is None or bridge.target.slot != target.slot:
                writer = self._v4l2_writers.get(target.slot)
                bridge = DeviceBridge(target, v4l2_writer=writer)
                self._bridges[target.container_name] = bridge
            else:
                bridge.target = target
            return bridge

    async def handle_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        peer = writer.get_extra_info("peername")
        try:
            # First frame MUST be CTRL_AUTH (0x19) within 10s
            channel, msg_type, _flags, _seq, payload = await asyncio.wait_for(read_packet(reader), timeout=10.0)
            if channel != CH_CONTROL or msg_type != CTRL_AUTH:
                log.warning("Rejected unauthenticated frame from %s (ch=%d msg=%d)", peer, channel, msg_type)
                writer.write(pack_auth_result(AUTH_INVALID, "Authentication required"))
                await writer.drain()
                return

            token = payload.decode("utf-8", errors="ignore").strip()
            target = lookup_token(token)
            if target is None:
                log.warning("Invalid/revoked pairing token from %s", peer)
                writer.write(pack_auth_result(AUTH_INVALID, "Invalid or revoked pairing token"))
                await writer.drain()
                return

            # Auto-wake hibernated (~0.2s) or stopped phone before connecting ADB
            try:
                t0 = time.monotonic()
                wake_action = await asyncio.to_thread(wake_device_via_portal_sync, target.username)
                if wake_action in ("woken", "started", "deployed"):
                    log.info("[%s] Auto-wake action=%s in %dms",
                             target.username, wake_action, int((time.monotonic() - t0) * 1000))
            except Exception as e:
                log.warning("[%s] Portal auto-wake check failed: %s", target.username, e)

            bridge = await self._get_bridge(target)
            async with bridge.session_lock:
                if bridge.active_session is not None and not bridge.active_session.closed:
                    log.info("[%s] Replacing previous session with %s", target.username, peer)
                    await bridge.active_session.close()
                session = ClientSession(
                    target.user_id, target.username, reader, writer, bridge.agent_manager, bridge.v4l2_writer
                )
                bridge.active_session = session

            await session.run()
        except asyncio.TimeoutError:
            log.warning("Auth handshake timeout from %s", peer)
        except (asyncio.IncompleteReadError, ConnectionError):
            pass
        except Exception as e:
            log.warning("Client error from %s: %s", peer, e)
        finally:
            try:
                writer.close()
                await writer.wait_closed()
            except Exception:
                pass

    async def handle_ws_client(self, ws: Any, *_args: Any) -> None:
        reader = WebSocketReaderAdapter(ws)
        writer = WebSocketWriterAdapter(ws)
        await self.handle_client(reader, writer)  # type: ignore[arg-type]

    async def _cert_reload_loop(self) -> None:
        while True:
            await asyncio.sleep(600)
            try:
                pair = find_caddy_cert_pair(DOMAIN)
                if pair and self._ssl_ctx is not None:
                    mtime = os.path.getmtime(pair[0])
                    if mtime != self._cert_mtime:
                        self._ssl_ctx.load_cert_chain(pair[0], pair[1])
                        self._cert_paths = pair
                        self._cert_mtime = mtime
                        log.info("Reloaded renewed TLS certificate from %s", pair[0])
            except Exception as e:
                log.warning("TLS cert reload check failed: %s", e)

    async def serve(self) -> None:
        reset_all_connected_flags()
        self._preopen_all_v4l2_slots()
        log.info("Waiting for Caddy Let's Encrypt certificate for %s under %s...", DOMAIN, CERTS_ROOT)
        while True:
            pair = find_caddy_cert_pair(DOMAIN)
            if pair:
                self._cert_paths = pair
                self._cert_mtime = os.path.getmtime(pair[0])
                break
            await asyncio.sleep(2)

        crt, key = self._cert_paths
        log.info("Loaded TLS certificate: %s", crt)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(crt, key)
        self._ssl_ctx = ctx

        asyncio.create_task(self._cert_reload_loop(), name="cert-reload")

        server = await asyncio.start_server(
            self.handle_client,
            LISTEN_HOST,
            LISTEN_PORT,
            ssl=ctx,
        )
        addrs = ", ".join(str(s.getsockname()) for s in (server.sockets or []))
        log.info("Remote Phone Cloud TLS Gateway listening on %s (domain=%s)", addrs, DOMAIN)

        ws_server = None
        if websockets is not None and WS_LISTEN_PORT > 0:
            ws_server = await websockets.serve(
                self.handle_ws_client,
                LISTEN_HOST,
                WS_LISTEN_PORT,
                max_size=MAX_PAYLOAD + HEADER_SIZE,
                ping_interval=20,
                ping_timeout=20,
                compression=None,  # H.264/Opus/JPEG are already compressed; disabling permessage-deflate cuts CPU & latency
            )
            log.info("Remote Phone Browser WebSocket endpoint listening on %s:%d", LISTEN_HOST, WS_LISTEN_PORT)

        try:
            async with server:
                await server.serve_forever()
        finally:
            if ws_server is not None:
                ws_server.close()
                await ws_server.wait_closed()


if __name__ == "__main__":
    try:
        asyncio.run(CloudGateway().serve())
    except KeyboardInterrupt:
        log.info("Shutting down gateway")
