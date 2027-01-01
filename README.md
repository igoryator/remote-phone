# Remote Phone

Native Android client, multi-tenant TLS cloud platform, Raspberry Pi companion server, Redroid device-agent, reproducible Redroid 14 AOSP image build, and ARM64 Docker Android builder for low-latency remote screen streaming, bidirectional audio, and camera passthrough.

> **📖 Read the complete Architecture & Technical Manual in [MANUAL.md](MANUAL.md)** — includes end-to-end diagrams, exact code walkthroughs of video (NEON x264 + ABR), bidirectional Opus audio, Rear/Front camera passthrough, NVMe hibernation, and operations cheat sheets.

## Repository Layout

- **`cloud-platform/` & `cloud-host/`** — Multi-tenant cloud service for ARM64 VPS (e.g. Hetzner CAX21/CAX31): Caddy automatic HTTPS, FastAPI + SQLite + Docker SDK web portal (landing page, user dashboard, manual Admin panel, QR/`rp://` deep-link pairing, APK download), single-port TLS 1.3 streaming gateway (`:9443`), automatic 15-minute cgroup v2 NVMe hibernation (~150 MiB RAM, ~1 s instant wake), TCP BBR, and atomic `nftables` firewall.

- **`device-agent/`** — Lightweight Java DEX (`remote-phone-agent.jar`) + static ARM64 NEON `libx264` helper (`remote-x264-enc`) launched inside `redroid` via `app_process`.
  - Mirrors Android 14 via `DisplayManager.createVirtualDisplay` -> `ImageReader` (`RGBA_8888`) -> shared memory (`mmap`) -> ARMv8 NEON RGBA-to-I420 + `libx264` (`ultrafast`, `zerolatency`, 4 sliced threads): locked **60 fps at 720×1280** and **~42 fps at 1080×1920** on Raspberry Pi 5 with zero `mediaswcodec` CPU usage (automatic `MediaCodec` fallback).
  - Supports zero-glitch live bitrate updates (`x264_encoder_reconfig`), instant resolution/FPS switches (~15 ms), static-screen IDR keyframe recovery, rotation tracking, multitouch, hardware keys, text input, bidirectional Opus audio (`AudioPolicy` loopback over `r_submix`), and on-demand camera HAL open/close notifications (`CameraNotifier` over `localabstract:remote_phone_cam_ctrl`).
- **`pi-server/`** — Dockerized Python `asyncio` companion bridge running on the Raspberry Pi (`:9000`) alongside `redroid` and `ws-scrcpy` on `phone-net`.
  - Connects to `redroid-1:5555` over ADB, pushes/manages `remote-phone-agent.jar` and `remote-x264-enc`, performs low-latency backpressure frame dropping (`SO_SNDBUF=64KiB`, 90 ms queue age cap), measures kernel TCP send-queue pressure (`TIOCOUTQ`) + active-burst encode FPS, and writes incoming MJPEG camera frames directly into `v4l2loopback` (`/dev/video50` Rear, `/dev/video51` Front) with zero transcoding.
- **`android-client/`** — Native Kotlin Android app (`com.igoryator.remotephone`).
  - Hardware `MediaCodec` H.264 decoding onto `SurfaceView` with a dedicated max-priority output-drain thread, automatic screen-unlock keyframe recovery, and ~60 Hz touch-move coalescing.
  - **GCC-inspired ABR Engine** with 4 tiers (`360p@30`, `540p@60`, `720p@60`, `1080p@60`) and 2 Auto presets (**Auto 60fps** up to 720p, **Auto Full HD** up to 1080p) plus 1-tap manual overrides and a collapsible live stats HUD.
  - **Bidirectional Opus audio** (48 kHz stereo downlink speaker + 48 kHz mono uplink mic with hardware AEC/NS/AGC + adaptive voice preamp) and **on-demand Rear & Front Camera2 MJPEG passthrough** (`1280×720@30fps`).
- **`redroid-image/`** — Complete reproducible Redroid 14 ARM64 AOSP build (pinned `android14-gsi` snapshot manifest, Redroid + LineageOS WebView + optional MindTheGapps Google Play local manifests, 4 minimal source patches for device/GApps, `VerityUtils`/`FLAG_SECURE`, CameraService Camera1 orientation-race fix, and External Camera Back/Front `LIMITED` HAL, plus overlay/packing scripts and Pi `v4l2loopback` setup). See [redroid-image/README.md](redroid-image/README.md).
- **`android-builder/`** — Self-contained Linux `arm64` Docker image (`android-arm64-builder:latest`) with JDK 17, Gradle 8.7, Android SDK 34, and native `aarch64` `aapt2`/`zipalign` for building both `device-agent` and `android-client` directly on a Raspberry Pi 5.
- **`PROTOCOL.md`** — Framed binary wire protocol v1 specification (video, input, telemetry, bidirectional audio, camera passthrough, and reserved file transfer channel).

## Quick Start

Set `PI_HOST` if your Raspberry Pi address differs from the default (`igoryator@192.168.101.136`).

```bash
# 1. Build the ARM64 Android builder image on the Raspberry Pi (one-time)
./android-builder/build.sh

# 2. Build the Redroid device-agent DEX
./device-agent/build.sh

# 3. Deploy the Raspberry Pi companion server (port 9000)
./pi-server/deploy.sh

# 4. Build the Android APK on the Pi and install via ADB onto your phone
./android-client/build_and_install.sh

# (Optional) Build & deploy the complete reproducible Redroid 14 image (Google Play + Camera HAL)
# See redroid-image/README.md for full AOSP build steps, then deploy directly to Pi:
BUILD_HOST=igoryator@192.168.101.169 AOSP_DIR=/mnt/ssd/redroid-build ./redroid-image/scripts/deploy_to_pi.sh
```

> **macOS Apple Silicon ADB note:** If Homebrew `adb` 37.x fails to start its daemon on macOS arm64, export `ADB_LIBUSB=1` before running `adb`.

## Roadmap

- **Stage 1 (Done):** Native Android viewer, multitouch/keys/text, ARM64 NEON `libx264` (720p@60 / 1080p@42), live adaptive bitrate & resolution (ABR), zero redroid rebuild.
- **Stage 2 (In Progress):**
  - Bidirectional Opus audio (`CH_AUDIO_DOWN` / `CH_AUDIO_UP` via Android 14 `AudioPolicy` loopback, zero redroid rebuild) — **Done**.
  - File transfer (`CH_FILE`) — **Next**.
- **Stage 3 (Done):** On-demand Rear & Front camera passthrough (`CH_CAMERA_UP` -> Pi `v4l2loopback` `/dev/video50` & `/dev/video51` -> patched AOSP 14 External Camera AIDL HAL).
