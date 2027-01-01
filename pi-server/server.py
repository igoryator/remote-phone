#!/usr/bin/env python3
"""
Remote Phone Companion Server (Raspberry Pi).

- Connects to redroid via ADB (redroid-1:5555 on Docker phone-net).
- Pushes & manages remote-phone-agent.jar (app_process) inside redroid.
- Relays Remote Phone Binary Protocol v1 between Android client (:9000) and agent.
- Performs low-latency backpressure frame dropping (never drops CSD/keyframes/control).
- Measures real-time kernel TCP send queue (TIOCOUTQ), app queue delay, tx_bps, and encode_fps,
  feeding accurate TELEMETRY PONG metrics back to the client's ABR controller.
"""

import array
import asyncio
import collections
import fcntl
import logging
import os
import socket
import struct
import subprocess
import termios
import time
from dataclasses import dataclass
from typing import Deque, Optional, Tuple

from v4l2_writer import V4l2CameraWriter

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
)
log = logging.getLogger("remote-phone-server")

PROTO_VERSION = 0x01
HEADER_STRUCT = struct.Struct(">BBBBII")  # version, channel, msg_type, flags, seq, payload_len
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
CTRL_HELLO = 0x10
CTRL_SET_BITRATE = 0x14
CTRL_SET_STREAM_PROFILE = 0x15
CTRL_REQUEST_KEYFRAME = 0x16
CTRL_SET_AUDIO_STATE = 0x18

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

REDROID_ADDR = os.environ.get("REDROID_ADDR", "redroid-1:5555")
LISTEN_HOST = os.environ.get("LISTEN_HOST", "0.0.0.0")
LISTEN_PORT = int(os.environ.get("LISTEN_PORT", "9000"))
AGENT_LOCAL_PORT = int(os.environ.get("AGENT_LOCAL_PORT", "27183"))
AGENT_SOCKET_NAME = os.environ.get("AGENT_SOCKET_NAME", "remote_phone_agent")
V4L2_BACK_DEV = os.environ.get("V4L2_BACK_DEV", "/dev/video50")
V4L2_FRONT_DEV = os.environ.get("V4L2_FRONT_DEV", "/dev/video51")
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
        # Keep kernel send buffer compact so Wi-Fi congestion reflects promptly in TIOCOUTQ
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 64 * 1024)
    except OSError:
        pass


class AdbAgentManager:
    """Manages ADB connection, agent JAR deployment, process lifecycle, and port forward."""

    def __init__(self) -> None:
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

    async def ensure_ready(self) -> None:
        async with self._lock:
            # 1. Connect to redroid via ADB
            for attempt in range(10):
                rc, out, err = await self._run_adb("connect", REDROID_ADDR)
                if rc == 0 and ("connected" in out.lower() or "already connected" in out.lower()):
                    break
                log.warning("Waiting for ADB %s (%d/10): %s %s", REDROID_ADDR, attempt + 1, out, err)
                await asyncio.sleep(2)
            else:
                raise RuntimeError(f"Failed to connect to redroid at {REDROID_ADDR}")

            # 1b. Wait for Android system_server boot completion (avoids InputManagerGlobal NPE on cold start)
            for attempt in range(45):
                rc, out, _ = await self._run_adb("-s", REDROID_ADDR, "shell", "getprop", "sys.boot_completed")
                if rc == 0 and out.strip() == "1":
                    break
                if attempt % 5 == 0:
                    log.info("Waiting for Android boot_completed on %s (%d/45)...", REDROID_ADDR, attempt + 1)
                await asyncio.sleep(1)

            # 2. Check if existing agent process is still alive
            if self._agent_proc is not None and self._agent_proc.returncode is None:
                # Verify port forward still exists
                await self._run_adb(
                    "-s", REDROID_ADDR, "forward",
                    f"tcp:{AGENT_LOCAL_PORT}",
                    f"localabstract:{AGENT_SOCKET_NAME}",
                )
                return

            # 3. Clean up any stale remote-phone-agent or x264 helper process inside redroid
            await self._run_adb(
                "-s", REDROID_ADDR, "shell",
                "pkill -f com.igoryator.remotephone.agent.Main || true; pkill -f remote-x264-enc || true",
            )

            # 4. Push agent JAR and static ARM64 NEON libx264 encoder helper
            log.info("Pushing %s -> %s", AGENT_JAR_SRC, AGENT_JAR_DST)
            await self._run_adb("-s", REDROID_ADDR, "push", AGENT_JAR_SRC, AGENT_JAR_DST, check=True)
            await self._run_adb("-s", REDROID_ADDR, "shell", f"chmod 644 {AGENT_JAR_DST}")
            if os.path.exists(X264_BIN_SRC):
                log.info("Pushing %s -> %s", X264_BIN_SRC, X264_BIN_DST)
                await self._run_adb("-s", REDROID_ADDR, "push", X264_BIN_SRC, X264_BIN_DST, check=True)
                await self._run_adb("-s", REDROID_ADDR, "shell", f"chmod 755 {X264_BIN_DST}")

            # 5. Start app_process in background
            log.info("Starting remote-phone-agent inside %s...", REDROID_ADDR)
            cmd = (
                f"CLASSPATH={AGENT_JAR_DST} exec app_process / "
                f"com.igoryator.remotephone.agent.Main {AGENT_SOCKET_NAME}"
            )
            self._agent_proc = await asyncio.create_subprocess_exec(
                "adb", "-s", REDROID_ADDR, "shell", cmd,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
            asyncio.create_task(self._drain_agent_logs(self._agent_proc))

            # 6. Forward local TCP port to abstract socket
            await asyncio.sleep(0.4)
            await self._run_adb(
                "-s", REDROID_ADDR, "forward",
                f"tcp:{AGENT_LOCAL_PORT}",
                f"localabstract:{AGENT_SOCKET_NAME}",
                check=True,
            )
            log.info("Agent ready on 127.0.0.1:%d -> localabstract:%s", AGENT_LOCAL_PORT, AGENT_SOCKET_NAME)

    async def _drain_agent_logs(self, proc: asyncio.subprocess.Process) -> None:
        async def _pipe(stream: Optional[asyncio.StreamReader], prefix: str) -> None:
            if stream is None:
                return
            while True:
                line = await stream.readline()
                if not line:
                    break
                log.info("[%s] %s", prefix, line.decode("utf-8", errors="replace").rstrip())

        await asyncio.gather(
            _pipe(proc.stdout, "agent"),
            _pipe(proc.stderr, "agent"),
        )
        rc = await proc.wait()
        log.warning("Agent process exited with code %s", rc)

    async def connect_agent(self) -> Tuple[asyncio.StreamReader, asyncio.StreamWriter]:
        await self.ensure_ready()
        last_err: Optional[Exception] = None
        for _ in range(10):
            try:
                reader, writer = await asyncio.open_connection("127.0.0.1", AGENT_LOCAL_PORT)
                configure_tcp_socket(writer.get_extra_info("socket"))
                return reader, writer
            except OSError as e:
                last_err = e
                await asyncio.sleep(0.25)
        # Restart agent on next attempt
        if self._agent_proc is not None and self._agent_proc.returncode is None:
            self._agent_proc.terminate()
        self._agent_proc = None
        raise RuntimeError(f"Could not connect to agent socket: {last_err}")


@dataclass
class QueuedPacket:
    raw: bytes
    enqueued_ms: int
    is_video: bool
    flags: int


class RollingRateTracker:
    """Tracks rolling 1-second byte rate and event count."""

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


class ClientSession:
    def __init__(
        self,
        client_reader: asyncio.StreamReader,
        client_writer: asyncio.StreamWriter,
        agent_manager: AdbAgentManager,
        v4l2_writer: V4l2CameraWriter,
    ) -> None:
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
        self._current_width = 432
        self._current_height = 768
        self._tasks: list[asyncio.Task] = []

    async def run(self) -> None:
        log.info("Client connected from %s", self.peer)
        try:
            self.agent_reader, self.agent_writer = await self.agent_manager.connect_agent()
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
                    log.warning("Session task %s error: %s", t.get_name(), exc)
        except Exception as e:
            log.error("Session setup/run failed for %s: %s", self.peer, e)
        finally:
            await self.close()
            log.info("Client disconnected: %s", self.peer)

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
        # ~125ms of video at current bitrate, clamped between 48 KiB and 192 KiB
        budget = max(1, self._configured_bitrate_bps // 64)
        return max(MAX_VIDEO_QUEUE_BYTES_FLOOR, min(MAX_VIDEO_QUEUE_BYTES_CEIL, budget))

    def _enqueue_video(self, raw: bytes, flags: int) -> None:
        t = now_ms()
        is_important = bool(flags & (VIDEO_FLAG_CONFIG | VIDEO_FLAG_KEYFRAME))
        q_limit = self._dynamic_queue_byte_limit()

        # Backpressure shedding: drop non-keyframe P-frames when queue grows too deep or old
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

            # If still over limit, drop incoming delta frame too
            if self._video_queue_bytes + len(raw) > q_limit:
                self._dropped_since_pong += 1
                self._need_keyframe_after_drop = True
                self._maybe_request_keyframe(t)
                return

        # If we recently dropped delta frames, skip further delta frames until next keyframe arrives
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
                    client_ts_ms, _client_rx_bps, _client_fps_x10, _client_dropped = PING_STRUCT.unpack_from(payload, 0)
                    self._send_pong(client_ts_ms)
                continue

            if channel == CH_CONTROL:
                # Track configured stream parameters for telemetry reporting
                if msg_type == CTRL_HELLO and len(payload) >= 10:
                    w, h, _fps, br, _tier = struct.unpack_from(">HHBIB", payload, 0)
                    self._current_width = w
                    self._current_height = h
                    self._configured_bitrate_bps = br
                    log.info("Client HELLO: %dx%d @ %dfps, %d kbps (tier %d)", w, h, _fps, br // 1000, _tier)
                elif msg_type == CTRL_SET_BITRATE and len(payload) >= 4:
                    (br,) = struct.unpack_from(">I", payload, 0)
                    self._configured_bitrate_bps = br
                elif msg_type == CTRL_SET_STREAM_PROFILE and len(payload) >= 10:
                    w, h, fps, br, tier = struct.unpack_from(">HHBIB", payload, 0)
                    self._current_width = w
                    self._current_height = h
                    self._configured_bitrate_bps = br
                    log.info("ABR Profile Switch -> %dx%d @ %dfps, %d kbps (tier %d)", w, h, fps, br // 1000, tier)
                elif msg_type == CTRL_SET_AUDIO_STATE and len(payload) >= 2:
                    spk, mic = payload[0], payload[1]
                    log.info("Audio state -> speaker=%d mic=%d", spk, mic)

                raw = pack_packet(channel, msg_type, flags, seq, payload)
                self.agent_writer.write(raw)
                await self.agent_writer.drain()
            elif channel == CH_AUDIO_UP:
                raw = pack_packet(channel, msg_type, flags, seq, payload)
                self.agent_writer.write(raw)
                await self.agent_writer.drain()
            elif channel == CH_CAMERA_UP:
                # Direct zero-transcode write of JPEG frame into Pi v4l2loopback (/dev/video50 or /dev/video51)
                if msg_type == 0x01 and len(payload) > 12:
                    facing = 1 if (flags & 0x01) else 0
                    jpeg_bytes = payload[12:]
                    self.v4l2_writer.write_frame(facing, jpeg_bytes)

    def _send_pong(self, client_ts_ms: int) -> None:
        t = now_ms()
        kernel_q = get_kernel_tx_queue_bytes(self.client_sock)
        total_q_bytes = self._video_queue_bytes + kernel_q

        app_q_ms = (t - self._video_queue[0].enqueued_ms) if self._video_queue else 0
        tx_bps = max(1.0, self._tx_rate.rate_per_sec() * 8.0)
        # Estimate drain time of kernel TCP send buffer
        kernel_q_ms = int((kernel_q * 8.0 * 1000.0) / max(tx_bps, 250_000.0)) if kernel_q > 0 else 0
        send_q_ms = min(65535, max(app_q_ms, kernel_q_ms))

        dropped = min(65535, self._dropped_since_pong)
        self._dropped_since_pong = 0

        # Report active-burst FPS when animating recently, else 1s rolling FPS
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
                    log.info("Agent STREAM_CONFIG: %dx%d @ %dfps, %d kbps (tier %d)", vw, vh, fps, br // 1000, tier)
                elif channel == CH_CONTROL and msg_type == CTRL_CAMERA_REQUEST and len(payload) >= 7:
                    facing, active, cw, chh, cfps = struct.unpack_from(">BBHHB", payload, 0)
                    log.info("Camera HAL request -> facing=%s active=%d (%dx%d@%d)",
                             "FRONT" if facing == 1 else "BACK", active, cw, chh, cfps)
                self._enqueue_ctrl(raw)

    async def _client_writer_loop(self) -> None:
        while not self.closed:
            if not self._ctrl_queue and not self._audio_queue and not self._video_queue:
                self._send_wakeup.clear()
                await self._send_wakeup.wait()
                continue

            # Always drain high-priority control/telemetry packets first
            while self._ctrl_queue:
                pkt = self._ctrl_queue.popleft()
                self.client_writer.write(pkt.raw)
                await self.client_writer.drain()

            # Audio has higher priority than video so voice/music never glitches under video congestion
            while self._audio_queue:
                pkt = self._audio_queue.popleft()
                self.client_writer.write(pkt.raw)
                await self.client_writer.drain()
                self._tx_rate.add(len(pkt.raw))

            # Send one video packet at a time so control/audio/pong packets never wait behind video
            if self._video_queue:
                pkt = self._video_queue.popleft()
                self._video_queue_bytes -= len(pkt.raw)
                self.client_writer.write(pkt.raw)
                await self.client_writer.drain()
                self._tx_rate.add(len(pkt.raw))


class RemotePhoneServer:
    def __init__(self) -> None:
        self.agent_manager = AdbAgentManager()
        self.v4l2_writer = V4l2CameraWriter(back_dev=V4L2_BACK_DEV, front_dev=V4L2_FRONT_DEV)
        self.active_session: Optional[ClientSession] = None
        self._session_lock = asyncio.Lock()

    async def handle_client(
        self,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        async with self._session_lock:
            if self.active_session is not None and not self.active_session.closed:
                log.info("Replacing active session %s with new client", self.active_session.peer)
                await self.active_session.close()
            session = ClientSession(reader, writer, self.agent_manager, self.v4l2_writer)
            self.active_session = session

        await session.run()

    async def serve(self) -> None:
        # Lock v4l2loopback devices (/dev/video50 BACK, /dev/video51 FRONT) at 1280x720 MJPEG if present
        self.v4l2_writer.open_all()
        # Warm up ADB + agent on startup
        try:
            await self.agent_manager.ensure_ready()
        except Exception as e:
            log.warning("Initial agent warm-up deferred (will retry on client connect): %s", e)

        server = await asyncio.start_server(self.handle_client, LISTEN_HOST, LISTEN_PORT)
        addrs = ", ".join(str(s.getsockname()) for s in (server.sockets or []))
        log.info("Remote Phone server listening on %s (redroid=%s)", addrs, REDROID_ADDR)
        async with server:
            await server.serve_forever()


if __name__ == "__main__":
    try:
        asyncio.run(RemotePhoneServer().serve())
    except KeyboardInterrupt:
        log.info("Shutting down")
