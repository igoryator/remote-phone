# Remote Phone

Native Android client, Raspberry Pi companion server, Redroid device-agent, and ARM64 Docker Android builder for low-latency remote screen streaming and control with automatic adaptive bitrate & resolution (ABR).

## Repository Layout

- **`device-agent/`** — Lightweight Java DEX (`remote-phone-agent.jar`) launched inside `redroid` via `app_process` (no Android image rebuild required).
  - Mirrors Android 14 via `DisplayManager.createVirtualDisplay` into `MediaCodec` H.264 (Baseline profile, complexity 0, zero B-frames).
  - Supports zero-glitch live bitrate updates (`PARAMETER_KEY_VIDEO_BITRATE`), ~50 ms in-session resolution/FPS switches, rotation tracking, multitouch, hardware keys, and text input.
- **`pi-server/`** — Dockerized Python `asyncio` companion bridge running on the Raspberry Pi (`:9000`) alongside `redroid` and `ws-scrcpy` on `phone-net`.
  - Connects to `redroid-1:5555` over ADB, pushes/manages `remote-phone-agent.jar`, performs low-latency backpressure frame dropping (`SO_SNDBUF=64KiB`, 90 ms queue age cap), and measures kernel TCP send-queue pressure (`TIOCOUTQ`) + active-burst encode FPS.
- **`android-client/`** — Native Kotlin Android app (`com.igoryator.remotephone`).
  - Hardware `MediaCodec` H.264 decoding onto `SurfaceView` with a dedicated max-priority output-drain thread and ~60 Hz touch-move coalescing.
  - **GCC-inspired ABR Engine** with 6 tiers (`288p` to `720p`) and 3 Auto presets (**Auto Smooth**, **Auto Balanced**, **Auto Sharp**) plus 1-tap manual overrides and a collapsible live stats HUD.
- **`android-builder/`** — Self-contained Linux `arm64` Docker image (`android-arm64-builder:latest`) with JDK 17, Gradle 8.7, Android SDK 34, and native `aarch64` `aapt2`/`zipalign` for building both `device-agent` and `android-client` directly on a Raspberry Pi 5.
- **`PROTOCOL.md`** — Framed binary wire protocol v1 specification (with channels reserved for Stage 2 audio/file transfer and Stage 3 camera passthrough).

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
```

> **macOS Apple Silicon ADB note:** If Homebrew `adb` 37.x fails to start its daemon on macOS arm64, export `ADB_LIBUSB=1` before running `adb`.

## Roadmap

- **Stage 1 (Done):** Native Android viewer, multitouch/keys/text, live adaptive bitrate & resolution (ABR), zero redroid rebuild.
- **Stage 2 (Planned):** File transfer (`CH_FILE`) and bidirectional audio (`CH_AUDIO_DOWN` / `CH_AUDIO_UP`).
- **Stage 3 (Planned):** Camera passthrough (`CH_CAMERA_UP`) from the real phone to redroid.
