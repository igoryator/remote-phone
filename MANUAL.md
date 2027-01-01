# Remote Phone — Architecture & Technical Manual

> A complete guide to how **Remote Phone** works end-to-end: cloud infrastructure, TLS 1.3 streaming gateway, wire protocol, adaptive 60 fps H.264 screen streaming, bidirectional Opus audio, on-demand Rear & Front camera passthrough, NVMe hibernation, and reproducible Android 14 image builds.

---

## Table of Contents

1. [System Overview](#1-system-overview)
2. [Repository & Component Map](#2-repository--component-map)
3. [Binary Wire Protocol (v1) & Connection Lifecycle](#3-binary-wire-protocol-v1--connection-lifecycle)
4. [Video Pipeline: Cloud Screen → Real Phone (60 fps NEON H.264 + ABR)](#4-video-pipeline-cloud-screen--real-phone-60-fps-neon-h264--abr)
5. [Bidirectional Audio Pipeline (Cloud ↔ Real Phone)](#5-bidirectional-audio-pipeline-cloud--real-phone)
6. [Camera Passthrough Pipeline: Real Phone Cameras → Cloud Phone](#6-camera-passthrough-pipeline-real-phone-cameras--cloud-phone)
7. [Input, Touch, Keys & Screen Auto-Lock](#7-input-touch-keys--screen-auto-lock)
8. [Multi-Tenant Cloud Platform, TLS 1.3, Firewall & NVMe Hibernation](#8-multi-tenant-cloud-platform-tls-13-firewall--nvme-hibernation)
9. [Custom Reproducible Redroid 14 Android Image](#9-custom-reproducible-redroid-14-android-image)
10. [Operations & Administration Cheat Sheet](#10-operations--administration-cheat-sheet)

---

## 1. System Overview

**Remote Phone** lets you run private, full-featured **Android 14 (ARM64) + Google Play** virtual phones inside Docker containers (either on a home Raspberry Pi 5 or on a rented ARM64 cloud server like Hetzner CAX21) and control them natively from a real Android phone with:

- **Low-latency adaptive H.264 video** (up to 720p@60 / 1080p@60 via ARMv8 NEON `libx264`)
- **Bidirectional 48 kHz Opus audio** (cloud speaker → real phone speaker, real phone mic → cloud virtual mic)
- **On-demand Rear & Front camera passthrough** (real phone's physical cameras appear as built-in `LIMITED` Android cameras inside the cloud phone — working in Stock Camera, Telegram photo/video calls, QR scanners, etc.)
- **Multi-tenant web portal & TLS 1.3 streaming gateway** with QR / `rp://` deep-link pairing and automatic NVMe hibernation (~150 MiB RAM idle, ~1 s instant wake on reconnect).

```mermaid
flowchart TB
    subgraph RealPhone["Real Android Phone (android-client v1.2.0)"]
        UI["StreamActivity\nSurfaceView + TouchMapper + HUD"]
        VDec["MediaCodec HW H.264 Decoder"]
        ABR["AbrController\n(250ms PING/PONG GCC)"]
        APlay["AudioPlayer\n(48kHz Stereo Opus -> AudioTrack)"]
        Mic["MicStreamer\n(VOICE_COMM + AEC + AGC -> Opus)"]
        Cam["CameraStreamer\n(Camera2 -> NV21 -> MJPEG Q72)"]
        Sess["RemoteSession\n(TLS 1.3 SSLSocket / LAN TCP)"]
        UI <--> Sess
        Sess --> VDec --> UI
        Sess <--> ABR
        Sess --> APlay
        Mic --> Sess
        Cam --> Sess
    end

    subgraph CloudHost["ARM64 Cloud Server (Ubuntu 24.04 + Linux 6.8 + TCP BBR + nftables)"]
        Caddy["rp-caddy (:80 / :443)\nAuto Let's Encrypt TLS"]
        Portal["rp-portal (:8080)\nFastAPI + SQLite + Docker SDK\nLanding / Dashboard / Admin / Idle Hibernator"]
        GW["rp-gateway (:9443 TLS 1.3)\nMulti-Tenant Token Auth + Priority Relay\nTIOCOUTQ Telemetry + V4L2 Writer"]
        DB[("SQLite\nportal.db")]
        Certs[("Let's Encrypt\nTLS Certs")]
        V4L["Kernel v4l2loopback v0.15.3\n/dev/video60,61 (slot 0)\n/dev/video62,63 (slot 1)\n..."]
        Swap[("12 GB NVMe Swap\ncgroup v2 memory.reclaim")]

        Caddy --> Portal
        Caddy -. writes .-> Certs
        Certs -. reads (ro) .-> GW
        Portal <--> DB
        GW <--> DB
        GW -- "POST /internal/wake/{user}" --> Portal
        GW -- "Zero-transcode MJPEG write()" --> V4L
        Portal -. "docker pause + memory.reclaim" .-> Swap

        subgraph ContainerA["Isolated Container: rp-phone-alice (Redroid 14 ARM64)"]
            AgentA["device-agent (app_process)\nScreenEncoder + remote-x264-enc\nAudioBridge + InputInjector + CameraNotifier"]
            HalA["External Camera AIDL HAL\n/dev/video50 (Back) & /dev/video51 (Front)"]
            GrallocA["Patched gralloc.redroid.so\n(YV12 / YCbCr_420_888 lock_ycbcr)"]
            HalA -- "AF_UNIX\n@remote_phone_cam_ctrl" --> AgentA
        end

        GW <-- "ADB TCP Forward\n(127.0.0.1:27200 -> @remote_phone_agent)" --> AgentA
        V4L -- "bind mount\n/dev/video60->50, 61->51" --> HalA
    end

    Sess <-- "HTTPS :443 (Web / QR / APK)" --> Caddy
    Sess <-- "TLS 1.3 :9443 (Binary Protocol v1)" --> GW
```

---

## 2. Repository & Component Map

| Directory / File | Role | Runs On |
|---|---|---|
| [`android-client/`](android-client/) | Native Kotlin Android client (`v1.2.0`): Cloud QR/`rp://` pairing, LAN Direct mode, TLS 1.3 `SSLSocket`, HW H.264 decode, ABR controller, Opus audio, Camera2 MJPEG streamer | Real Android phone |
| [`device-agent/`](device-agent/) | Privileged `app_process` Java agent + static ARM64 NEON C encoder (`remote-x264-enc`): VirtualDisplay capture, AudioPolicy loopback, input injection, camera HAL listener, auto-lock on disconnect | Inside each Redroid container |
| [`cloud-platform/portal/`](cloud-platform/portal/) | FastAPI + SQLite + Docker SDK control plane, web landing page, user dashboard, QR generator, manual Admin panel, and 15-minute idle hibernation daemon | Cloud host (`rp-portal`) |
| [`cloud-platform/gateway/`](cloud-platform/gateway/) | Single-port (`:9443`) multi-tenant TLS 1.3 streaming relay, token auth, wake-on-connect trigger, per-user ADB manager, priority frame queue, and `v4l2_writer.py` | Cloud host (`rp-gateway`) |
| [`cloud-host/setup_host.sh`](cloud-host/setup_host.sh) | Reproducible Ubuntu 24.04 ARM64 provisioning: `binder_linux`, `v4l2loopback v0.15.3` DKMS, Docker CE, TCP BBR, 12 GB swapfile, atomic `nftables` firewall | Cloud host (one-time) |
| [`pi-server/`](pi-server/) | Single-tenant LAN companion server (`:9000`) for Raspberry Pi 5 local deployments | Raspberry Pi 5 |
| [`redroid-image/`](redroid-image/) | Full reproducible AOSP 14 + Redroid + MindTheGapps + Chromium WebView 125 + 17 patches (12 upstream + 5 Remote Phone) build & deploy pipeline | AOSP build host |
| [`PROTOCOL.md`](PROTOCOL.md) | Authoritative binary wire protocol specification | Shared across all tiers |

---

## 3. Binary Wire Protocol (v1) & Connection Lifecycle

Every single packet — control, video, telemetry, downlink audio, uplink audio, and uplink camera — is multiplexed over **one single TCP (LAN) or TLS 1.3 (Cloud) connection** using a compact **12-byte big-endian header**:

```
 0               1               2               3
+---------------+---------------+---------------+---------------+
|  version (1B) |  channel (1B) | msg_type (1B) |   flags (1B)  |
+---------------+---------------+---------------+---------------+
|                      seq (uint32, 4B)                         |
+---------------+---------------+---------------+---------------+
|                  payload_len (uint32, 4B)                     |
+---------------+---------------+---------------+---------------+
|                  payload (payload_len bytes)                  |
+---------------------------------------------------------------+
```

### Channels

| Channel ID | Name | Direction | Purpose |
|---:|---|---|---|
| `0x01` | `CONTROL` | Bidirectional | Auth, Hello, ABR profile switch, touch, keys, text, audio toggle, camera requests |
| `0x02` | `VIDEO` | Cloud → Real | H.264 Annex-B NAL units (`flags`: `0x01=KEYFRAME`, `0x02=CSD SPS/PPS`) |
| `0x03` | `TELEMETRY` | Bidirectional | 250 ms `PING` / `PONG` carrying RTT, kernel `TIOCOUTQ`, drops, encode FPS, TX bitrate |
| `0x04` | `AUDIO_DOWN` | Cloud → Real | 48 kHz stereo 20 ms Opus (or PCM16 fallback) frames |
| `0x05` | `AUDIO_UP` | Real → Cloud | 48 kHz mono 20 ms Opus (or PCM16 fallback) microphone frames |
| `0x07` | `CAMERA_UP` | Real → Cloud | Baseline JPEG camera frames (`flags`: `0x00=BACK`, `0x01=FRONT`) |

### End-to-End Session Sequence (Cloud TLS Mode)

```mermaid
sequenceDiagram
    participant App as Real Phone (RemoteSession)
    participant GW as rp-gateway (:9443 TLS 1.3)
    participant Portal as rp-portal (:8080 internal)
    participant Agent as device-agent (in Redroid)

    App->>GW: TLS 1.3 Handshake (SNI + Let's Encrypt cert verification)
    App->>GW: CH_CONTROL / CTRL_AUTH (0x19) [pairing_token]
    GW->>GW: Lookup token in SQLite portal.db
    GW->>Portal: POST /internal/wake/{username} (X-Internal-Secret)
    alt Phone is Hibernated (paused)
        Portal-->>GW: docker unpause (~150 ms) -> "woken"
    else Phone is Running
        Portal-->>GW: "already_running"
    end
    GW->>Agent: adb connect + verify @remote_phone_agent + adb forward
    GW-->>App: CH_CONTROL / CTRL_AUTH_RESULT (0x04) [status=0 "OK"]

    App->>GW: CH_CONTROL / CTRL_HELLO (720x1280 @ 60fps, 2600 kbps)
    App->>GW: CH_CONTROL / CTRL_SET_AUDIO_STATE (speaker=1, mic=0)
    GW->>Agent: Forward HELLO & AUDIO_STATE
    Agent-->>App: CTRL_HELLO_ACK + CTRL_STREAM_CONFIG
    Agent-->>App: CH_VIDEO (CSD SPS/PPS -> IDR Keyframe -> P-frames @ 60fps)
    Agent-->>App: CH_AUDIO_DOWN (48kHz Stereo Opus, DTX silence-suppressed)
    loop Every 250 ms
        App->>GW: CH_TELEMETRY / PING (client_ts, rx_bps, decode_fps)
        GW-->>App: CH_TELEMETRY / PONG (kernel TIOCOUTQ, send_q_ms, drops, encode_fps)
    end

    Note over App,Agent: On disconnect:
    App--xGW: TCP close
    Agent->>Agent: Stop encoder & AudioBridge + inject KEYCODE_SLEEP (locks screen!)
    GW->>GW: Update DB is_connected=0, last_disconnected_at=now
    Note over Portal: After 15 min idle -> docker pause + memory.reclaim to NVMe swap
```

> **Backward compatibility with Raspberry Pi LAN mode:** When connecting via the **LAN Direct** tab, `RemoteSession` opens a plain TCP socket (`useTls = false`, `authToken = null`) and skips `CTRL_AUTH`, starting directly at `CTRL_HELLO`.

---

## 4. Video Pipeline: Cloud Screen → Real Phone (60 fps NEON H.264 + ABR)

### Why a Custom Native NEON x264 Encoder Instead of Android's MediaCodec?

Standard Redroid (without a hardware video encoder like NVENC) falls back to Android's software `c2.android.avc.encoder` (`mediaswcodec`), which is single-threaded and struggles to exceed ~20–25 fps at 720p while saturating CPU.

Remote Phone solves this by shipping a **static ARM64 NEON C helper binary** (`/data/local/tmp/remote-x264-enc`, built from [`device-agent/native/remote_x264_enc.c`](device-agent/native/remote_x264_enc.c)) alongside the Java `device-agent`, communicating over a **16 MiB memory-mapped file** (`/data/local/tmp/rp_fb.shm`) with zero per-frame pipe copying of pixel data:

```mermaid
flowchart LR
    SF["Android SurfaceFlinger\n(1080x1920 @ 60Hz)"]
    VD["DisplayManager\nVirtualDisplay\n(e.g. 720x1280)"]
    IR["ImageReader\nRGBA_8888 (maxImages=3)"]
    SHM["mmap Shared Memory\n/data/local/tmp/rp_fb.shm"]
    NEON["remote-x264-enc (C)\nARMv8 NEON vld4q_u8\nRGBA -> I420"]
    X264["libx264\nultrafast + zerolatency\n4 sliced threads"]
    GW["rp-gateway\nPriority Queue +\nP-Frame Shedding"]
    TLS["TLS 1.3 + TCP BBR"]
    HWDec["Real Phone\nMediaCodec HW H.264\n-> SurfaceView"]

    SF --> VD --> IR --> SHM --> NEON --> X264 -- "stdout Annex-B\n(SPS/PPS, IDR, P)" --> GW --> TLS --> HWDec
```

### Step-by-Step Walkthrough

1. **Virtual Display Capture (`DisplayHelper.java` + `ScreenEncoder.java`):**
   - `device-agent` runs as `shell`/privileged `app_process` inside Redroid and creates a mirroring `VirtualDisplay` scaled directly by SurfaceFlinger to the active ABR tier resolution (`368×640`, `544×960`, `720×1280`, or `1080×1920`).
   - SurfaceFlinger renders into an `ImageReader` (`PixelFormat.RGBA_8888`).
   - On every new frame, `X264NativeSession` copies the RGBA plane into `MappedByteBuffer` (`/data/local/tmp/rp_fb.shm`) and writes a tiny 14-byte `CMD_ENCODE_FRAME` trigger over `stdin`:
     ```java
     // device-agent/src/com/igoryator/remotephone/agent/X264NativeSession.java
     public void copyPlaneToShm(ByteBuffer planeBuffer) {
         shmBuf.position(0);
         shmBuf.put(planeBuffer);
     }
     public EncodedPacket encodeFromShm(int rowStride, long ptsUs, boolean forceIdr) throws IOException {
         stdin.writeByte(CMD_ENCODE_FRAME);
         stdin.writeInt(rowStride);
         stdin.writeLong(ptsUs);
         stdin.writeByte(forceIdr ? 1 : 0);
         stdin.flush();
         return readPacket();
     }
     ```

2. **ARMv8 NEON Conversion & Zero-Latency H.264 Encoding (`remote_x264_enc.c`):**
   - `remote-x264-enc` reads pixels directly from `mmap`ed shared memory, converts `RGBA → I420` using ARMv8 NEON SIMD `vld4q_u8` intrinsics (de-interleaving 16 pixels per vector instruction), and encodes with `libx264` configured with:
     - Preset: `ultrafast`, Tune: `zerolatency` (zero B-frames, zero lookahead buffer!)
     - `i_threads = 4`, `b_sliced_threads = 1` (encodes 4 horizontal slices of the *same* frame simultaneously across 4 ARM64 cores for minimal single-frame latency!)
     - `b_intra_refresh = 0`, `i_keyint_max = fps * 4`, live `x264_encoder_reconfig()` for glitch-free bitrate changes without restarting the encoder.
   - Emits `FLAG_CSD (0x02)` (SPS+PPS) on config and `FLAG_KEYFRAME (0x01)` on IDR frames.

3. **Gateway Priority Queue & Smart Backpressure Shedding (`cloud-platform/gateway/gateway.py`):**
   - The gateway maintains **three strict priority queues** per client:
     1. **`_ctrl_queue`** (highest): Control messages & `TELEMETRY PONG` — sent first so touch/ABR never stalls.
     2. **`_audio_queue`** (second): Downlink Opus audio (capped at 8 packets = 160 ms) — audio never glitches during video bursts.
     3. **`_video_queue`** (third): H.264 frames with dynamic byte cap (`48–192 KiB`, ~125 ms of video) and `90 ms` max age.
   - If the network slows down, the gateway **never drops CSD (`SPS/PPS`) or IDR keyframes**. It drops old delta P-frames, sets `_need_keyframe_after_drop = True`, skips subsequent dependent P-frames, and asks `device-agent` for a fresh IDR keyframe (`CTRL_REQUEST_KEYFRAME`) so the decoder recovers cleanly with zero visual corruption!
   ```python
   # cloud-platform/gateway/gateway.py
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
   ```

4. **Real-Time Adaptive Bitrate & Resolution (ABR) Loop (`AbrController.kt`):**
   - Every **250 ms**, the Android client sends `TEL_PING`.
   - The gateway inspects the **actual Linux kernel TCP send buffer occupancy** on the client's socket using `ioctl(fd, TIOCOUTQ)` (`SO_SNDBUF` tuned to 64 KiB + **TCP BBR** congestion control on the host):
     ```python
     def get_kernel_tx_queue_bytes(sock: Optional[socket.socket]) -> int:
         buf = array.array("i", [0])
         fcntl.ioctl(sock.fileno(), termios.TIOCOUTQ, buf)
         return max(0, int(buf[0]))
     ```
   - The gateway replies with `TEL_PONG` containing `send_queue_bytes`, `send_queue_ms`, `server_dropped`, `encode_fps_x10`, and `tx_bps`.
   - `AbrController` on the real phone evaluates RTT inflation + `send_queue_ms` + packet drops:
     - **Within the same tier:** smoothly adjusts bitrate via `CTRL_SET_BITRATE` (zero visual glitch!).
     - **Across tiers:** sends `CTRL_SET_STREAM_PROFILE` to step between:

     | Tier | Resolution | Max FPS | Bitrate Range |
     |---:|---|---:|---|
     | 0 | `368 × 640` (360p) | 30 fps | `220 – 750 kbps` |
     | 1 | `544 × 960` (540p) | 60 fps | `550 – 2,000 kbps` |
     | 2 | `720 × 1280` (720p) | 60 fps | `1.3 – 4.5 Mbps` *(default Auto 60fps cap)* |
     | 3 | `1080 × 1920` (1080p) | 60 fps | `2.8 – 9.0 Mbps` *(Auto Full HD mode)* |

5. **Hardware Decoding on Real Phone (`VideoDecoder.kt`):**
   - Feeds Annex-B NAL units directly into Android's hardware `MediaCodec` (`video/avc`) bound to the `SurfaceView`.
   - Automatically caches `SPS/PPS` and triggers `requestKeyframe()` whenever the real phone screen unlocks (`onResume` / `surfaceCreated`) so returning from lock screen never leaves a black screen.

---

## 5. Bidirectional Audio Pipeline (Cloud ↔ Real Phone)

Remote Phone achieves full bidirectional audio **without needing a custom Android audio HAL** by using Android 14's privileged **`AudioPolicy` loopback API** (`android.media.audiopolicy.AudioPolicy`) via reflection inside `device-agent` ([`AudioBridge.java`](device-agent/src/com/igoryator/remotephone/agent/AudioBridge.java)).

```mermaid
flowchart TB
    subgraph Downlink["DOWNLINK: Cloud Phone Speaker -> Real Phone Speaker"]
        AppsOut["Any Cloud App Audio\n(YouTube, Telegram, Games, System)"]
        MixPlay["AudioPolicy MIX_TYPE_PLAYERS\nROUTE_FLAG_LOOP_BACK\n48kHz Stereo PCM16"]
        SinkRec["AudioRecord (speakerSink)\n20ms = 3,840 bytes"]
        DTX["Silence Gate (DTX)\n600ms hold tail"]
        OpusEncD["OpusMediaCodec.Encoder\n48kHz Stereo @ 96 kbps"]
        WireD["CH_AUDIO_DOWN (0x04)\n(Priority over Video!)"]
        OpusDecD["Real Phone OpusAudioCodec.Decoder"]
        TrackD["Real Phone AudioTrack\nPERFORMANCE_MODE_LOW_LATENCY"]
        AppsOut --> MixPlay --> SinkRec --> DTX --> OpusEncD --> WireD --> OpusDecD --> TrackD
    end

    subgraph Uplink["UPLINK: Real Phone Mic -> Cloud Phone Virtual Mic"]
        RealMic["Real Phone AudioRecord\nVOICE_COMMUNICATION\n48kHz Mono + HW AEC / NS / AGC"]
        SoftAGC["Software Adaptive Voice AGC\n(1.5x–8.0x) + tanh Soft-Knee Limiter"]
        OpusEncU["Real Phone OpusAudioCodec.Encoder\n48kHz Mono @ 48 kbps"]
        WireU["CH_AUDIO_UP (0x05)"]
        OpusDecU["Cloud OpusMediaCodec.Decoder\nMono -> Stereo Duplicate"]
        TrackU["AudioTrack (micSource)\nAudioPolicy MIX_TYPE_RECORDERS\nROUTE_FLAG_LOOP_BACK (r_submix)"]
        AppsIn["Any Cloud App Recording Mic\n(Telegram Calls, Voice Notes, Recorder)"]
        RealMic --> SoftAGC --> OpusEncU --> WireU --> OpusDecU --> TrackU --> AppsIn
    end
```

### How Downlink Audio Works (Cloud → Real Phone)

1. **System-Wide Capture in Redroid (`AudioBridge.java`):**
   - `registerLoopbackPolicy()` registers an `AudioPolicy` with a `MIX_TYPE_PLAYERS` rule matching all playback usages (`USAGE_MEDIA`, `USAGE_GAME`, `USAGE_VOICE_COMMUNICATION`, `USAGE_NOTIFICATION`, `USAGE_ALARM`, etc.) with `ROUTE_FLAG_LOOP_BACK`.
   - Android's `AudioFlinger` routes all app audio into `audioPolicy.createAudioRecordSink(playerMix)` (`48 kHz` stereo 16-bit PCM).
2. **DTX Silence Suppression & Opus Encoding:**
   - `downlinkLoop()` reads 20 ms chunks (`960` stereo samples = `3,840` bytes).
   - If the PCM samples are silent for more than `600 ms` (`30` frames), transmission pauses completely (zero wasted bandwidth when quiet!).
   - Active frames are encoded with Android's `c2.android.opus.encoder` at `96 kbps` stereo (~240 bytes per 20 ms packet!) and sent on **`CH_AUDIO_DOWN (0x04)`**.
3. **Low-Latency Playback (`AudioPlayer.kt`):**
   - The real phone maintains a tiny bounded `ArrayBlockingQueue(8)` (dropping the oldest packet if delayed so audio stays in sync with video), decodes Opus, and writes to an `AudioTrack` built with `PERFORMANCE_MODE_LOW_LATENCY` and `USAGE_MEDIA`.
   - In `StreamActivity`, `volumeControlStream = AudioManager.STREAM_MUSIC` ensures the real phone's physical Volume Up/Down hardware buttons always adjust your local speaker volume rather than being hijacked by the remote phone.

### How Uplink Microphone Works (Real Phone → Cloud Phone)

1. **Clean Voice Capture + Adaptive Software Preamp (`MicStreamer.kt`):**
   - Opens `AudioRecord` with `MediaRecorder.AudioSource.VOICE_COMMUNICATION` at `48 kHz` mono and enables hardware `AcousticEchoCanceler`, `NoiseSuppressor`, and `AutomaticGainControl` so speaker downlink audio doesn't echo back into the mic.
   - Because Android's `VOICE_COMMUNICATION` source outputs quiet PCM on many phones, `applyVoiceAgcAndLimiter()` computes each 20 ms frame's RMS and smoothly adapts gain between `1.5×` and `8.0×` **only during active speech** (`rms >= 110`, avoiding pumping background room hiss), with a `tanh` soft-knee limiter above `±25,000` to prevent harsh digital clipping:
     ```kotlin
     // android-client/.../audio/MicStreamer.kt
     if (rms >= SPEECH_FLOOR_RMS) {
         val desiredByRms = TARGET_RMS / rms
         val desiredByPeak = if (peak > 0) 24000f / peak else MAX_GAIN
         val desired = minOf(desiredByRms, desiredByPeak).coerceIn(MIN_GAIN, MAX_GAIN)
         val alpha = if (desired < currentGain) 0.35f else 0.08f
         currentGain = currentGain * (1f - alpha) + desired * alpha
     }
     if (boosted > 25000f || boosted < -25000f) {
         boosted = (32000.0 * tanh(boosted / 32000.0)).toFloat()
     }
     ```
   - Encodes 20 ms mono frames via Opus at `48 kbps` (~120 bytes per packet) and sends on **`CH_AUDIO_UP (0x05)`**.
2. **Virtual Microphone Injection in Redroid (`AudioBridge.java`):**
   - `registerLoopbackPolicy()` registers a second mix: `MIX_TYPE_RECORDERS` with `ROUTE_FLAG_LOOP_BACK` matching `DEFAULT`, `MIC`, `VOICE_COMMUNICATION`, `VOICE_RECOGNITION`, `CAMCORDER`, `UNPROCESSED`, and `VOICE_PERFORMANCE`.
   - `uplinkLoop()` decodes incoming 48 kHz mono Opus, duplicates mono → stereo PCM16 (required by Redroid's `r_submix` stereo sink), and writes into `audioPolicy.createAudioTrackSource(recMix)`.
   - Any app inside the cloud phone (Telegram voice/video calls, Voice Recorder, Google Assistant) transparently receives your real phone's voice as its system microphone!

---

## 6. Camera Passthrough Pipeline: Real Phone Cameras → Cloud Phone

Passing both Rear and Front cameras on demand — with zero battery drain when no camera app is open and zero transcoding on the server — is one of the most interesting parts of Remote Phone.

### Full On-Demand Signal & Frame Flow

```mermaid
sequenceDiagram
    participant CloudApp as Cloud App (Camera2 / Telegram)
    participant CamSvc as Android CameraService
    participant HAL as External Camera AIDL HAL
    participant Agent as device-agent (CameraNotifier)
    participant GW as rp-gateway (v4l2_writer.py)
    participant V4L as Host /dev/video60 (Rear) or 61 (Front)
    participant RealCam as Real Phone (CameraStreamer.kt)

    Note over GW,V4L: At startup: rp-gateway pre-opens /dev/video60..67<br/>and locks V4L2_PIX_FMT_MJPEG 1280x720@30fps with a placeholder JPEG.

    CloudApp->>CamSvc: openCamera("0") [BACK] or ("1") [FRONT]
    CamSvc->>HAL: ExternalCameraDeviceSession::initialize()
    HAL->>Agent: AF_UNIX @remote_phone_cam_ctrl [facing=0/1, open=1]
    Agent->>GW: CH_CONTROL / CTRL_CAMERA_REQUEST (facing, active=1, 1280x720@30)
    GW->>RealCam: Forward CTRL_CAMERA_REQUEST
    RealCam->>RealCam: Open physical Camera2 (LENS_FACING_BACK / FRONT)

    loop Up to 30 fps while camera is open
        RealCam->>RealCam: ImageReader (YUV_420_888) -> NV21 -> YuvImage JPEG (Q72)
        RealCam->>GW: CH_CAMERA_UP (0x07) [flags=facing, 12B hdr + raw JPEG]
        GW->>V4L: os.write(fd, jpeg_bytes)  (Zero CPU transcoding!)
        V4L-->>HAL: VIDIOC_DQBUF (MJPEG frame on container /dev/video50 or 51)
        HAL->>HAL: libjpeg decode -> libyuv scale/crop -> YV12 via gralloc_lock_ycbcr()
        HAL-->>CloudApp: Preview SurfaceTexture / JPEG Capture / Video Call Frame
    end

    CloudApp->>CamSvc: close()
    CamSvc->>HAL: ExternalCameraDeviceSession::close()
    HAL->>Agent: AF_UNIX @remote_phone_cam_ctrl [facing, open=0]
    Agent->>GW: CTRL_CAMERA_REQUEST (active=0)
    GW->>RealCam: Forward active=0 -> stops physical camera immediately!
```

### The Five Engineering Pieces That Make It Work

#### 1. Host Multi-Tenant `v4l2loopback v0.15.3` (`/dev/video60`–`67`)
- [`cloud-host/setup_host.sh`](cloud-host/setup_host.sh) builds upstream **`v4l2loopback v0.15.3`** via DKMS (Ubuntu 24.04's older `0.12.7` rejects Android HAL's `VIDIOC_DQBUF` with `EINVAL`).
- Devices start at `/dev/video60` on the host (intentionally avoiding `/dev/video50..51` on the host!).
- Each user's Redroid container receives **only its own pair** bind-mounted to fixed paths inside the container:
  - User slot 0: `/dev/video60 → /dev/video50` (Rear), `/dev/video61 → /dev/video51` (Front)
  - User slot 1: `/dev/video62 → /dev/video50` (Rear), `/dev/video63 → /dev/video51` (Front)
  - Even with `privileged: true`, containers only look at `/dev/video50` and `/dev/video51`, giving strict per-user camera isolation!

#### 2. Zero-Transcode Pure-Python V4L2 Writer (`pi-server/v4l2_writer.py`)
- At startup, `rp-gateway` pre-opens all host slots (`/dev/video60`–`67`), issues raw Linux `VIDIOC_S_FMT` (`V4L2_PIX_FMT_MJPEG`, `1280×720`) and `VIDIOC_S_PARM` (`30 fps`) ioctls, and writes a placeholder JPEG so every newly booted Redroid container immediately discovers `1280×720 MJPEG @ 30fps`.
- When live JPEG frames arrive over `CH_CAMERA_UP`, `v4l2_writer.py` simply validates `SOI..EOI` (`0xFF 0xD8 ... 0xFF 0xD9`) and calls `os.write(fd, jpeg_bytes)` directly into the loopback device — **zero FFmpeg, zero re-encoding, near-zero server CPU!**

#### 3. Patched AOSP 14 External Camera AIDL HAL ([`hardware_interfaces.patch`](redroid-image/patches/remote-phone/hardware_interfaces.patch))
Stock AOSP External Camera HAL exposes USB webcams as `HARDWARE_LEVEL_EXTERNAL` (`LENS_FACING_EXTERNAL`), which many Android apps (including stock Camera2 and Telegram) ignore or crash on. Our patch upgrades it cleanly:
- Maps `/dev/video50` → Camera ID `"0"` (`LENS_FACING_BACK`, `SENSOR_ORIENTATION = 90°`) and `/dev/video51` → Camera ID `"1"` (`LENS_FACING_FRONT`, `SENSOR_ORIENTATION = 270°`).
- Upgrades hardware level to `ANDROID_INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED` with standard phone lens/sensor metadata (`focalLength = 4.0mm`, `aperture = 2.0`, `AF/AE/AWB` modes) and sub-resolutions (`960×540`, `640×480`, `640×360`, `320×240`) handled via `libyuv`.
- Overrides `PixelFormat::IMPLEMENTATION_DEFINED` → `PixelFormat::YV12` (compatible with both `gralloc.gbm` on Pi and our patched `gralloc.redroid` in the cloud).
- Sends a 2-byte notification (`[facing, isOpen]`) via `send(..., MSG_NOSIGNAL)` to abstract UNIX socket `remote_phone_cam_ctrl` inside `initialize()` and `close()`:
  ```cpp
  // redroid-image/patches/remote-phone/hardware_interfaces.patch
  uint8_t msg[2];
  msg[0] = (cameraId == "1") ? 1 : 0;  // 0=BACK, 1=FRONT
  msg[1] = isOpen ? 1 : 0;
  if (connect(fd, reinterpret_cast<struct sockaddr*>(&addr), len) == 0) {
      (void)send(fd, msg, sizeof(msg), MSG_NOSIGNAL);
  }
  ```

#### 4. Guest-Mode Gralloc Patch ([`vendor_redroid.patch`](redroid-image/patches/remote-phone/vendor_redroid.patch)) & Camera1 Race Fix ([`frameworks_av.patch`](redroid-image/patches/remote-phone/frameworks_av.patch))
- **Cloud `gpu_mode=guest` Gralloc Fix:** On cloud ARM64 VPSes without a physical GPU, Redroid uses `gralloc.redroid.so` (instead of `gralloc.gbm.so` on Pi). Stock `gralloc.redroid.so` lacked `lock_ycbcr` (API `0.1`) and `YCbCr_420_888` / `YCrCb_420_SP` / `BLOB` formats. Our patch upgrades it to `GRALLOC_MODULE_API_VERSION_0_2`, stores `(width, height, format, stride)` in `private_handle_t`, and implements spec-compliant `gralloc_lock_ycbcr()` so both camera preview (`YV12`) and still JPEG capture (`BLOB`) work seamlessly in software SwiftShader mode.
- **Telegram Camera1 90° Rotation Race Fix:** Telegram's legacy Camera1 code calls `Camera.getCameraInfo()` on one thread while opening the camera on another; on fast virtual devices `getParameters()` can overtake `getCameraInfo()`, leaving `orientation == 0`. Our `CameraService::waitForPendingInfoCalls()` patch adds a 6 ms quiet-window barrier (capped at 30 ms) eliminating the race completely.

#### 5. Real Phone On-Demand Capture (`CameraStreamer.kt`)
- Stays completely stopped (`0%` battery/camera usage) until `CTRL_CAMERA_REQUEST(active=1)` arrives.
- Opens the requested physical Camera2 lens (`LENS_FACING_BACK` or `LENS_FACING_FRONT`) at `1280×720`, converts `YUV_420_888 → NV21 → baseline JPEG (quality 72, ~35–75 KB/frame)`, and streams over `CH_CAMERA_UP`.
- Stops immediately on `active=0` or when `StreamActivity` exits.

---

## 7. Input, Touch, Keys & Screen Auto-Lock

- **Multitouch (`TouchMapper.kt` → `InputInjector.java`):**
  - Client normalizes touch coordinates to `0..65535` (aspect-ratio-fitted to the exact `SurfaceView` video rect) and coalesces high-rate 120 Hz `ACTION_MOVE` events to ~60 Hz (~14 ms intervals) so touch feels crisp without flooding control packets.
  - Supports up to 10 simultaneous pointers (`DOWN`, `UP`, `MOVE`, `POINTER_DOWN`, `POINTER_UP`, `CANCEL`), injected directly into `InputManager.injectInputEvent()` inside Redroid.
- **Navigation, Text & Hardware Back:**
  - The floating bottom pill sends `SYS_BACK`, `SYS_HOME`, `SYS_RECENTS`, `SYS_WAKE`, toggles Speaker/Mic, and provides a UTF-8 `TEXT_INPUT` bar for fast keyboard typing.
- **Automatic Screen Lock on Disconnect (`Main.java`):**
  - Whenever a client disconnects (or closes the app), `device-agent` immediately injects an idempotent `KEYCODE_SLEEP` (`SYS_SLEEP`), putting Redroid into `mWakefulness=Asleep` with the lockscreen active (`showing=true`) so your cloud phone is never left unlocked.

---

## 8. Multi-Tenant Cloud Platform, TLS 1.3, Firewall & NVMe Hibernation

### Security & Isolation Stack

| Layer | Implementation |
|---|---|
| **HTTPS & Certificates** | `rp-caddy` (`Caddyfile`) automatically provisions & renews Let's Encrypt certificates for `$DOMAIN`, serves the web portal on `:443`, and blocks `/internal/*` externally (`HTTP 403`). |
| **TLS 1.3 Streaming** | `rp-gateway` mounts Caddy's `caddy_data` volume **read-only** (`/certs:ro`), terminates TLS 1.3 on `:9443`, and auto-reloads renewed certs every 10 minutes with zero downtime. |
| **Authentication** | Web portal uses `scrypt`-hashed passwords + `HttpOnly`/`Secure`/`SameSite=Lax` session cookies. Streaming gateway authenticates every connection via per-device `rp_...` pairing tokens stored in SQLite (`CTRL_AUTH`), rotatable with one click. |
| **Least Privilege** | `rp-gateway` (internet-facing streaming port) has **no Docker socket**; it only wakes containers via `POST http://rp-portal:8080/internal/wake/{user}` authenticated with `X-Internal-Secret`. |
| **Host Firewall** | Atomic `nftables` table (`table inet rp_firewall` in `/etc/nftables-rp.conf`, `rp-firewall.service`) drops all unsolicited inbound traffic except `22`, `80`, `443` (TCP+UDP), and `9443` — including guarding Docker's `forward` chain on `eth0` without touching Docker's own NAT/filter tables. |
| **CPU Fairness** | Containers run with equal `cpu_shares=1024` and **no hard `cpu_quota`** (`REDROID_CPUS=0`), allowing full 4-core burst for silky 720p@60 without CFS bandwidth throttle jitter while sharing fairly when multiple phones burst simultaneously. |

### NVMe Cgroup v2 Hibernation & Instant Wake (~1 s)

Traditional `CRIU` (`docker checkpoint`) does not support Android `binderfs` or `v4l2loopback` device handles. Instead, Remote Phone Cloud uses **Linux 6.8 cgroup v2 `freezer` + proactive NVMe swap reclaim**:

```mermaid
stateDiagram-v2
    [*] --> Booting: Deploy / Start (~25s first boot)
    Booting --> Ready: sys.boot_completed=1
    Ready --> Ready: User Connected (1.5-2.0 GiB RAM)
    Ready --> Hibernated: Idle >= 15 min OR Manual Hibernate<br/>1) KEYCODE_SLEEP<br/>2) docker pause (0.00% CPU)<br/>3) write "2G" -> cgroup memory.reclaim<br/>(~150 MiB RAM + ~1 GiB NVMe swap)
    Hibernated --> Ready: User taps Connect in Android app<br/>1) gateway -> POST /internal/wake/{user}<br/>2) docker unpause (~150 ms)<br/>3) reuse @remote_phone_agent (~1.0s total!)
    Ready --> Stopped: Manual Stop
    Hibernated --> Stopped: Manual Stop
    Stopped --> Booting: Manual Start or Auto-Start on Connect
```

Key implementation inside [`cloud-platform/portal/docker_mgr.py`](cloud-platform/portal/docker_mgr.py):
```python
def hibernate_device(container_name: str) -> Dict[str, Optional[int]]:
    c = _client().containers.get(container_name)
    c.exec_run(["input", "keyevent", "KEYCODE_SLEEP"], demux=False)
    c.pause()  # cgroup v2 freezer -> 0.00% CPU immediately
    _reclaim_cgroup_memory(c.id, target_bytes=2 * 1024 * 1024 * 1024)
    # Linux proactively pages out anonymous memory to /swapfile (12 GB NVMe)
    # Resident RAM drops from ~2.5 GiB -> ~150 MiB (~94% freed!)
    mem_mb, swap_mb = _read_cgroup_mem_swap_mb(c.id)
    return {"mem_mb": mem_mb, "swap_mb": swap_mb}
```

When you tap **Connect** in the Android app:
1. `rp-gateway` authenticates your pairing token and calls `POST /internal/wake/{username}`.
2. `rp-portal` runs `docker unpause` (~150 ms).
3. `rp-gateway` verifies `@remote_phone_agent` in `/proc/net/unix`, refreshes `adb forward`, and resumes streaming in **~1.0 s total** — all open apps, sessions, and cameras intact!

---

## 9. Custom Reproducible Redroid 14 Android Image

Instead of storing 100+ GB of AOSP source code in Git, [`redroid-image/`](redroid-image/) reproduces the entire custom Android 14 ARM64 OS image cleanly from:

1. **Pinned AOSP 14 snapshot manifest** (`manifests/aosp-14-snapshot.xml`)
2. **Pinned Redroid 14, Chromium WebView `125.0.6422.113` (`targetSdkVersion=34`), and MindTheGapps (`WITH_GAPPS=1`) local manifests** (`local_manifests/`)
3. **17 minimal Git patches (`patches/`):**
   - **12 upstream Redroid container-boot patches** (`patches/redroid-upstream/`)
   - **5 Remote Phone patches** (`patches/remote-phone/`):
     - `device_redroid.patch`: GApps inheritance, Pixel 5 (`redfin`) `release-keys` identity, External Camera HAL service, SurfaceFlinger tuning
     - `frameworks_base.patch`: Container-safe `VerityUtils` + `FLAG_SECURE` streaming support
     - `frameworks_av.patch`: Camera1 `getCameraInfo` 90° orientation-race fix (Telegram)
     - `hardware_interfaces.patch`: `LIMITED` Back/Front External Camera AIDL HAL + `CameraNotifier` UNIX socket
     - `vendor_redroid.patch`: `gralloc.redroid.so` `lock_ycbcr` (`GRALLOC_MODULE_API_VERSION_0_2`) + `YV12`/`YCbCr_420_888`/`YCrCb_420_SP`/`BLOB` support for cloud `gpu_mode=guest`
4. **Camera VINTF / permissions XML overlay** (`overlay/`) and one-command build/deploy scripts (`scripts/init_aosp.sh`, `scripts/build_full_image.sh`, `scripts/deploy_to_pi.sh`).

---

## 10. Operations & Administration Cheat Sheet

### Provision a Brand-New Cloud ARM64 Server (Ubuntu 24.04)
```bash
ssh root@<SERVER_IP> 'bash -s' < cloud-host/setup_host.sh
```
Installs `binder_linux`, `v4l2loopback v0.15.3` DKMS (`/dev/video60..67`), Docker CE, TCP BBR + `fq`, 12 GB NVMe swapfile, and the atomic `nftables` firewall.

### Deploy / Update Cloud Platform & Swap Domain
```bash
# Deploy or update with existing .env
CLOUD_HOST=root@<YOUR_SERVER_IP> ./cloud-platform/deploy.sh

# Switch to a custom domain (e.g. DuckDNS / deSEC / own domain pointing to server IP)
CLOUD_HOST=root@<YOUR_SERVER_IP> DOMAIN=remotephone.duckdns.org ./cloud-platform/deploy.sh
```

### Manual User Management (Web UI or SSH CLI)
- **Web UI:** Sign in as `admin` → click **Admin Users** → create, disable, reset password, or delete users.
- **SSH CLI:**
  ```bash
  ssh root@<YOUR_SERVER_IP> 'docker exec rp-portal python3 /app/admin_cli.py create-user alice StrongPass123 --note "Beta tester"'
  ssh root@<YOUR_SERVER_IP> 'docker exec rp-portal python3 /app/admin_cli.py list-users'
  ssh root@<YOUR_SERVER_IP> 'docker exec rp-portal python3 /app/admin_cli.py reset-pass alice NewPass456'
  ```

### Build & Install Android Client Release APK
```bash
# Builds signed R8-minified APK via Raspberry Pi ARM64 Docker builder and installs via USB ADB
cd android-client && ./build_and_install.sh release

# Re-upload updated APK to the Cloud Web Portal for user downloads
CLOUD_HOST=root@<YOUR_SERVER_IP> ./cloud-platform/deploy.sh
```

### Quick Live Diagnostics on Cloud Host
```bash
# Container resource usage & hibernation states
ssh root@<YOUR_SERVER_IP> 'docker ps --format "table {{.Names}}\t{{.Status}}" && docker stats --no-stream --format "table {{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}"'

# Live streaming gateway logs (auth, ABR switches, camera HAL events, wake timing)
ssh root@<YOUR_SERVER_IP> 'docker logs -f --tail 50 rp-gateway'

# Active nftables firewall rules
ssh root@<YOUR_SERVER_IP> 'nft list table inet rp_firewall'
```
