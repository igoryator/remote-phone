#!/usr/bin/env python3
"""
Pure-Python V4L2 output writer for v4l2loopback (/dev/video50=BACK, /dev/video51=FRONT).
Configures V4L2_PIX_FMT_MJPEG @ 1280x720 and writes raw baseline JPEG frames directly
with zero video transcoding on Raspberry Pi 5.
"""

import ctypes
import fcntl
import logging
import os
import struct
import threading
import time
from typing import Dict, Optional

log = logging.getLogger("v4l2-writer")

# Linux V4L2 constants (aarch64 / generic)
V4L2_BUF_TYPE_VIDEO_OUTPUT = 2
V4L2_FIELD_NONE = 1
V4L2_PIX_FMT_MJPEG = (ord("M") | (ord("J") << 8) | (ord("P") << 16) | (ord("G") << 24))

# ioctl numbers on Linux aarch64:
# VIDIOC_S_FMT  = _IOWR('V', 5, struct v4l2_format)  -> sizeof(v4l2_format) = 208 on 64-bit
# VIDIOC_S_PARM = _IOWR('V', 22, struct v4l2_streamparm) -> sizeof(v4l2_streamparm) = 204
VIDIOC_S_FMT = 0xC0D05605
VIDIOC_S_PARM = 0xC0CC5616


class V4l2PixFormat(ctypes.Structure):
    _fields_ = [
        ("width", ctypes.c_uint32),
        ("height", ctypes.c_uint32),
        ("pixelformat", ctypes.c_uint32),
        ("field", ctypes.c_uint32),
        ("bytesperline", ctypes.c_uint32),
        ("sizeimage", ctypes.c_uint32),
        ("colorspace", ctypes.c_uint32),
        ("priv", ctypes.c_uint32),
        ("flags", ctypes.c_uint32),
        ("ycbcr_enc", ctypes.c_uint32),
        ("quantization", ctypes.c_uint32),
        ("xfer_func", ctypes.c_uint32),
    ]


class V4l2FormatUnion(ctypes.Union):
    _fields_ = [
        ("pix", V4l2PixFormat),
        ("raw_data", ctypes.c_uint8 * 200),
    ]


class V4l2Format(ctypes.Structure):
    _fields_ = [
        ("type", ctypes.c_uint32),
        ("_pad", ctypes.c_uint32),  # 8-byte alignment of union on 64-bit
        ("fmt", V4l2FormatUnion),
    ]


class V4l2Fract(ctypes.Structure):
    _fields_ = [
        ("numerator", ctypes.c_uint32),
        ("denominator", ctypes.c_uint32),
    ]


class V4l2OutputParm(ctypes.Structure):
    _fields_ = [
        ("capability", ctypes.c_uint32),
        ("outputmode", ctypes.c_uint32),
        ("timeperframe", V4l2Fract),
        ("extendedmode", ctypes.c_uint32),
        ("writebuffers", ctypes.c_uint32),
        ("reserved", ctypes.c_uint32 * 4),
    ]


class V4l2StreamParmUnion(ctypes.Union):
    _fields_ = [
        ("output", V4l2OutputParm),
        ("raw_data", ctypes.c_uint8 * 200),
    ]


class V4l2StreamParm(ctypes.Structure):
    _fields_ = [
        ("type", ctypes.c_uint32),
        ("parm", V4l2StreamParmUnion),
    ]


def _make_minimal_black_jpeg(width: int = 1280, height: int = 720) -> bytes:
    """
    Generates a valid baseline JPEG (SOI..EOI) of the requested dimensions (all-gray/black DC=0)
    with zero external dependencies so v4l2loopback locks MJPEG 1280x720 cleanly at boot.
    """
    # Standard luminance quantization table (all 16)
    dqt = bytes([0xFF, 0xDB, 0x00, 0x43, 0x00]) + bytes([16] * 64)
    # SOF0: 8-bit, height, width, 1 component (Y, 1x1, qtable 0)
    sof0 = struct.pack(">BBHBHHBBBB", 0xFF, 0xC0, 11, 8, height, width, 1, 1, 0x11, 0)
    # Minimal DHT: DC table 0 (symbol 0 -> 1 bit '0'), AC table 0 (EOB 0x00 -> 1 bit '0')
    dht_dc = bytes([0xFF, 0xC4, 0x00, 0x14, 0x00, 1] + [0] * 15 + [0x00])
    dht_ac = bytes([0xFF, 0xC4, 0x00, 0x14, 0x10, 1] + [0] * 15 + [0x00])
    # SOS: 1 component (id=1, DC=0/AC=0), Ss=0, Se=63, Ah/Al=0
    sos = bytes([0xFF, 0xDA, 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00])
    # Each 8x8 MCU needs 2 zero bits (DC=0 -> '0', AC EOB -> '0')
    mcus = ((width + 7) // 8) * ((height + 7) // 8)
    scan_bytes = bytes((mcus * 2 + 7) // 8)
    return b"\xFF\xD8" + dqt + sof0 + dht_dc + dht_ac + sos + scan_bytes + b"\xFF\xD9"


class V4l2CameraWriter:
    def __init__(self, back_dev: str = "/dev/video50", front_dev: str = "/dev/video51",
                 width: int = 1280, height: int = 720, fps: int = 30) -> None:
        self.devices: Dict[int, str] = {0: back_dev, 1: front_dev}
        self.width = width
        self.height = height
        self.fps = fps
        self.fds: Dict[int, int] = {}
        self._last_real_frame_ts: Dict[int, float] = {0: 0.0, 1: 0.0}
        self._write_lock = threading.Lock()
        self._stop_event = threading.Event()
        self._keepalive_thread: Optional[threading.Thread] = None

        placeholder_path = "/app/placeholder_720p.jpg"
        if os.path.exists(placeholder_path):
            with open(placeholder_path, "rb") as f:
                self._placeholder = f.read()
        else:
            self._placeholder = _make_minimal_black_jpeg(width, height)

    def open_all(self) -> None:
        for facing, path in self.devices.items():
            self._open_one(facing, path)
        if self._keepalive_thread is None and self.fds:
            self._keepalive_thread = threading.Thread(
                target=self._keepalive_loop, name="v4l2-keepalive", daemon=True
            )
            self._keepalive_thread.start()

    def _keepalive_loop(self) -> None:
        """Feed valid 3-component YCbCr placeholder frames when no real camera frame arrived recently
        so Android ExternalCameraDeviceSession never times out during permission prompts or idle."""
        while not self._stop_event.is_set():
            now = time.monotonic()
            for facing in list(self.fds.keys()):
                if now - self._last_real_frame_ts.get(facing, 0.0) >= 0.4:
                    with self._write_lock:
                        fd = self.fds.get(facing)
                        if fd is not None:
                            try:
                                os.write(fd, self._placeholder)
                            except OSError:
                                pass
            self._stop_event.wait(0.25)

    def _open_one(self, facing: int, path: str) -> Optional[int]:
        if facing in self.fds:
            return self.fds[facing]
        if not os.path.exists(path):
            log.info("V4L2 virtual camera %s not present yet (facing=%d)", path, facing)
            return None
        try:
            fd = os.open(path, os.O_RDWR)
            fmt = V4l2Format()
            fmt.type = V4L2_BUF_TYPE_VIDEO_OUTPUT
            fmt.fmt.pix.width = self.width
            fmt.fmt.pix.height = self.height
            fmt.fmt.pix.pixelformat = V4L2_PIX_FMT_MJPEG
            fmt.fmt.pix.field = V4L2_FIELD_NONE
            fmt.fmt.pix.sizeimage = self.width * self.height
            fcntl.ioctl(fd, VIDIOC_S_FMT, fmt)

            try:
                parm = V4l2StreamParm()
                parm.type = V4L2_BUF_TYPE_VIDEO_OUTPUT
                parm.parm.output.timeperframe.numerator = 1
                parm.parm.output.timeperframe.denominator = self.fps
                fcntl.ioctl(fd, VIDIOC_S_PARM, parm)
            except OSError:
                pass

            # Write one placeholder JPEG frame so v4l2loopback locks MJPEG 1280x720 immediately
            try:
                os.write(fd, self._placeholder)
            except OSError:
                pass

            self.fds[facing] = fd
            log.info(
                "Opened V4L2 loopback %s (facing=%d, MJPEG %dx%d@%dfps, sizeimage=%d)",
                path, facing, fmt.fmt.pix.width, fmt.fmt.pix.height, self.fps, fmt.fmt.pix.sizeimage,
            )
            return fd
        except OSError as e:
            log.warning("Failed to open V4L2 loopback %s: %s", path, e)
            return None

    def write_frame(self, facing: int, jpeg_bytes: bytes) -> bool:
        if not jpeg_bytes:
            return False
        fd = self.fds.get(facing)
        if fd is None:
            path = self.devices.get(facing)
            if path is None:
                return False
            fd = self._open_one(facing, path)
            if fd is None:
                return False
        try:
            with self._write_lock:
                os.write(fd, jpeg_bytes)
            self._last_real_frame_ts[facing] = time.monotonic()
            return True
        except OSError as e:
            log.warning("V4L2 write failed (facing=%d): %s", facing, e)
            return False

    def close_all(self) -> None:
        self._stop_event.set()
        for fd in self.fds.values():
            try:
                os.close(fd)
            except OSError:
                pass
        self.fds.clear()
