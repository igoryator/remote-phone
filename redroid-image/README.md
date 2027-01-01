# Reproducible Redroid 14 (ARM64) Image Build

This directory reproduces the complete custom Redroid 14 (`redroid_arm64_only-userdebug`) Docker image without storing AOSP sources or proprietary Google APKs in Git.

## What's Included

- **Pinned AOSP 14 GSI manifest** ([manifests/aosp-14-snapshot.xml](manifests/aosp-14-snapshot.xml))
- **Pinned Redroid 14 + LineageOS WebView local manifests** ([local_manifests/redroid.xml](local_manifests/redroid.xml), [local_manifests/webview.xml](local_manifests/webview.xml))
- **Google Play support (MindTheGapps, optional via `WITH_GAPPS=1|0`)** ([local_manifests/gapps.xml](local_manifests/gapps.xml)) — fetched directly from `https://gitlab.com/MindTheGapps/vendor_gapps` during `repo sync`
- **17 minimal source patches (`patches/`):**
  - **`patches/redroid-upstream/` (12 patches):** Upstream Redroid 14 container-boot patches (`system/core`, `system/bpf`, `system/netd`, `system/vold`, `system/libvintf`, `system/libhwbinder`, `external/selinux`, `external/minijail`, `frameworks/native`, `frameworks/base`, `frameworks/av`, `packages/modules/Connectivity`).
  - **`patches/remote-phone/` (5 patches):**
    - `device_redroid.patch`: inherits `vendor/gapps` if present, sets Pixel 5 (`redfin`) `release-keys` identity for Google Play compatibility, disables fs-verity, tunes SurfaceFlinger/HWUI, includes `android.hardware.camera.provider-V1-external-service`, and adds `dummy_winpthread` stub.
    - `frameworks_base.patch`: container-safe `VerityUtils` (no kernel fs-verity required) and `WindowState.isSecureLocked() = false` so `FLAG_SECURE` windows stream cleanly.
    - `frameworks_av.patch`: `CameraService` / `Camera2Client` fix for the Camera1 `getCameraInfo` vs `mServiceLock` 90° orientation race (e.g. Telegram attach camera).
    - `hardware_interfaces.patch`: AOSP 14 External Camera AIDL HAL exposing `/dev/video50` (Rear `0`) and `/dev/video51` (Front `1`) as built-in `LIMITED` cameras with `YV12` gralloc support and on-demand `CameraNotifier` UNIX socket signaling.
    - `vendor_redroid.patch`: adds `gralloc_lock_ycbcr` (`GRALLOC_MODULE_API_VERSION_0_2`) and `YV12`/`YCbCr_420_888`/`YCrCb_420_SP`/`BLOB` support to `gralloc.redroid.so` so cameras work in cloud `gpu_mode=guest` without a physical GPU.
- **Camera VINTF / media profiles / permissions overlay (`overlay/`)** and **Raspberry Pi `v4l2loopback` setup** ([scripts/setup_pi_cameras.sh](scripts/setup_pi_cameras.sh)).

## Build Host Prerequisites (Ubuntu 22.04 / 24.04 x86_64)

- ~250 GB free SSD space, 32 GB RAM recommended
- Packages: `repo git git-lfs rsync android-sdk-libsparse-utils xz-utils build-essential python3 bc bison flex libssl-dev libncurses5`

## Option A: Full From-Scratch Reproducible Build (with Google Play + Cameras)

```bash
# 1. Sync pinned AOSP 14 + Redroid + MindTheGapps and apply all 4 patches
#    (Set WITH_GAPPS=0 to build without Google Play, or AOSP_REFERENCE=/path/to/existing/aosp to reuse git objects)
AOSP_DIR=/mnt/ssd/redroid-build ./scripts/init_aosp.sh

# 2. Build full Android 14 ARM64 image (set SKIP_PACK=1 if deploying directly via deploy_to_pi.sh)
AOSP_DIR=/mnt/ssd/redroid-build SKIP_PACK=1 ./scripts/build_full_image.sh

# 3. Deploy directly to Raspberry Pi (streams system.img + vendor.img, bakes camera overlay,
#    backs up previous redroid:custom-cam, recreates redroid-1, verifies boot/cameras/WebView/Play Store,
#    and restarts remote-phone-server)
AOSP_DIR=/mnt/ssd/redroid-build PI_HOST=igoryator@192.168.101.136 ./scripts/deploy_to_pi.sh
```

You can also run `deploy_to_pi.sh` from a Mac/workstation by passing `BUILD_HOST`:

```bash
BUILD_HOST=igoryator@192.168.101.169 AOSP_DIR=/mnt/ssd/redroid-build \
PI_HOST=igoryator@192.168.101.136 ./scripts/deploy_to_pi.sh
```

Or if you prefer offline tarball export (`pack_docker_image.sh` -> `redroid-custom-cam.tar.xz`):

```bash
# On build host
AOSP_DIR=/mnt/ssd/redroid-build ./scripts/pack_docker_image.sh

# On Raspberry Pi (arm64)
./scripts/setup_pi_cameras.sh   # one-time: creates persistent /dev/video50 & /dev/video51
xz -dc redroid-custom-cam.tar.xz | docker import \
  --change 'ENTRYPOINT ["/init", "androidboot.hardware=redroid"]' \
  - redroid:custom-cam
```

## Option B: Fast Incremental Camera Overlay Build (~1 minute)

If you already have an existing `redroid:custom` (or upstream `redroid/redroid:14.0.0-latest`) image and only want to rebuild the patched External Camera HAL + `libcameraservice.so`:

```bash
# On AOSP build host
AOSP_DIR=/mnt/ssd/redroid ./scripts/apply_patches.sh
AOSP_DIR=/mnt/ssd/redroid ./scripts/build_camera_overlay.sh

# Sync redroid-image/ (including gitignored prebuilt/) to Raspberry Pi and build overlay:
docker build -f Dockerfile.overlay --build-arg BASE_IMAGE=redroid:custom -t redroid:custom-cam .
```

## Running on Raspberry Pi

See [docker-compose.example.yml](docker-compose.example.yml) for a ready-to-use `redroid` service passing `/dev/video50` and `/dev/video51` on `phone-net`, paired with `../pi-server/deploy.sh`.
