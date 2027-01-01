# Remote Phone Binary Protocol (v1)

All multi-byte integers are **big-endian** (network byte order).
Transport: TCP with `TCP_NODELAY=1`.

## Frame Header (12 bytes)

| Offset | Size | Field | Description |
|-------:|-----:|-------|-------------|
| 0 | 1 | `version` | `0x01` |
| 1 | 1 | `channel` | Channel ID (see below) |
| 2 | 1 | `msg_type` | Message type within channel |
| 3 | 1 | `flags` | Bitmask flags |
| 4 | 4 | `seq` | `uint32` monotonic sequence number |
| 8 | 4 | `payload_len` | `uint32` payload length in bytes (max 4 MiB) |
| 12 | N | `payload` | Payload bytes |

## Channels

| Channel | Name | Status |
|--------:|------|--------|
| `0x01` | `CONTROL` | Stage 1 (active) |
| `0x02` | `VIDEO` | Stage 1 (active) |
| `0x03` | `TELEMETRY` | Stage 1 (active) |
| `0x04` | `AUDIO_DOWN` | Stage 2 (active: redroid speaker -> phone, 48 kHz stereo Opus/PCM) |
| `0x05` | `AUDIO_UP` | Stage 2 (active: phone mic -> redroid mic, 48 kHz mono Opus/PCM) |
| `0x06` | `FILE` | Reserved (Stage 2: file push/pull) |
| `0x07` | `CAMERA_UP` | Stage 3 (active: phone rear/front camera -> Pi v4l2loopback MJPEG) |

---

## Channel `0x01` — CONTROL

### Client -> Server

- **`0x10` `HELLO`** (10 bytes):
  - `uint16 initial_width`, `uint16 initial_height`, `uint8 initial_fps`, `uint32 initial_bitrate_bps`, `uint8 initial_tier`
- **`0x11` `TOUCH_EVENT`** (`3 + 8 * pointer_count` bytes):
  - `uint8 action` (0=DOWN, 1=UP, 2=MOVE, 3=CANCEL, 5=POINTER_DOWN, 6=POINTER_UP)
  - `uint8 action_index`
  - `uint8 pointer_count` (1..10)
  - Per pointer (8 bytes): `uint16 pointer_id`, `uint16 x_norm` (0..65535), `uint16 y_norm` (0..65535), `uint16 pressure` (0..65535)
- **`0x12` `KEY_EVENT`** (5 bytes):
  - `uint8 action` (0=DOWN, 1=UP, 2=CLICK)
  - `uint16 keycode`
  - `uint16 metastate`
- **`0x13` `TEXT_INPUT`** (N bytes):
  - UTF-8 text payload
- **`0x14` `SET_BITRATE`** (4 bytes):
  - `uint32 bitrate_bps` (live encoder bitrate update, zero-glitch)
- **`0x15` `SET_STREAM_PROFILE`** (10 bytes):
  - `uint16 width`, `uint16 height`, `uint8 fps`, `uint32 bitrate_bps`, `uint8 tier`
- **`0x16` `REQUEST_KEYFRAME`** (0 bytes)
- **`0x17` `SYSTEM_ACTION`** (1 byte):
  - `uint8 action_code` (`1=WAKE`, `2=SLEEP`, `3=HOME`, `4=BACK`, `5=RECENTS`, `6=NOTIFICATIONS`)
- **`0x18` `SET_AUDIO_STATE`** (2 bytes):
  - `uint8 speaker_enabled` (`0` = off, `1` = on)
  - `uint8 mic_enabled` (`0` = off, `1` = on)
- **`0x19` `AUTH`** (N bytes, Cloud TLS Gateway mode only, sent before `HELLO`):
  - UTF-8 pairing token string

### Server -> Client

- **`0x01` `HELLO_ACK`** (15 bytes):
  - `uint16 display_width`, `uint16 display_height`, `uint8 rotation`, `uint8 capabilities`
  - `uint16 video_width`, `uint16 video_height`, `uint8 fps`, `uint32 bitrate_bps`
- **`0x02` `STREAM_CONFIG`** (15 bytes):
  - `uint16 display_width`, `uint16 display_height`, `uint8 rotation`
  - `uint16 video_width`, `uint16 video_height`, `uint8 fps`, `uint32 bitrate_bps`, `uint8 tier`
- **`0x03` `CAMERA_REQUEST`** (7 bytes):
  - `uint8 facing` (`0=BACK`, `1=FRONT`)
  - `uint8 active` (`0=CLOSE`, `1=OPEN`)
  - `uint16 width`, `uint16 height`, `uint8 fps`
- **`0x04` `AUTH_RESULT`** (`1 + N` bytes, Cloud TLS Gateway response to `AUTH`):
  - `uint8 status` (`0=OK`, `1=INVALID_TOKEN`, `2=DEVICE_UNAVAILABLE`, `3=SERVER_ERROR`)
  - Remaining bytes: UTF-8 status message

---

## Channel `0x02` — VIDEO (Server -> Client)

- **`0x01` `H264_FRAME`**:
  - `flags`:
    - `0x01` = `KEYFRAME` (IDR)
    - `0x02` = `CODEC_CONFIG` (SPS/PPS Annex-B)
  - Payload:
    - `int64 pts_us` (8 bytes)
    - `uint32 encode_ts_ms` (4 bytes)
    - `byte[] nal_data` (remaining bytes, Annex-B start-code framed)

---

## Channel `0x03` — TELEMETRY

### Client -> Server

- **`0x01` `PING`** (16 bytes):
  - `int64 client_ts_ms`
  - `uint32 client_rx_bps`
  - `uint16 client_fps_x10`
  - `uint16 client_dropped`

### Server -> Client

- **`0x02` `PONG`** (36 bytes):
  - `int64 client_ts_ms` (echoed)
  - `int64 server_ts_ms`
  - `uint32 send_queue_bytes`
  - `uint16 send_queue_ms`
  - `uint16 server_dropped`
  - `uint16 encode_fps_x10`
  - `uint32 tx_bps`
  - `uint32 configured_bitrate_bps`
  - `uint16 current_width`
  - `uint16 current_height`

---

## Channel `0x04` — AUDIO_DOWN (Server -> Client)

- **`0x01` `AUDIO_OPUS_FRAME`**:
  - Payload: `int64 pts_us` (8 bytes) + raw Opus packet (20 ms, 48 kHz stereo)
- **`0x02` `AUDIO_PCM_FRAME`** (fallback):
  - Payload: `int64 pts_us` (8 bytes) + raw 16-bit LE PCM samples (48 kHz stereo)

## Channel `0x05` — AUDIO_UP (Client -> Server)

- **`0x01` `AUDIO_OPUS_FRAME`**:
  - Payload: `int64 pts_us` (8 bytes) + raw Opus packet (20 ms, 48 kHz mono)
- **`0x02` `AUDIO_PCM_FRAME`** (fallback):
  - Payload: `int64 pts_us` (8 bytes) + raw 16-bit LE PCM samples (48 kHz mono)

## Channel `0x07` — CAMERA_UP (Client -> Server)

- **`0x01` `CAMERA_MJPEG_FRAME`**:
  - `flags`: `0x00` = Rear/Back camera (`/dev/video50`), `0x01` = Front camera (`/dev/video51`)
  - Payload: `uint16 width` (2 bytes) + `uint16 height` (2 bytes) + `int64 pts_us` (8 bytes) + raw baseline JPEG bytes
