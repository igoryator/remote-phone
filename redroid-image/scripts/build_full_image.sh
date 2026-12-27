#!/usr/bin/env bash
set -euo pipefail

# Build the complete Redroid 14 ARM64 image (including Google Play if synced,
# patched CameraService, and patched External Camera AIDL HAL), then pack into
# a ready-to-import rootfs tarball with camera overlay configs baked in.
#
# Usage:
#   AOSP_DIR=/mnt/ssd/redroid-build ./scripts/build_full_image.sh
#
# Environment variables:
#   AOSP_DIR   Path to synced & patched AOSP workspace (required or current dir)
#   JOBS       Build parallelism (default: nproc)
#   SKIP_PACK  1 to skip rootfs tarball packing (default: 0)
#   OUT_TAR    Output path for packed rootfs tar.xz (default: ${AOSP_DIR}/redroid-custom-cam.tar.xz)

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
AOSP_DIR="${AOSP_DIR:-${PWD}}"
JOBS="${JOBS:-$(nproc 2>/dev/null || echo 8)}"
SKIP_PACK="${SKIP_PACK:-0}"
OUT_TAR="${OUT_TAR:-${AOSP_DIR}/redroid-custom-cam.tar.xz}"

if [[ ! -f "${AOSP_DIR}/build/envsetup.sh" ]]; then
    echo "[build_full_image] ERROR: ${AOSP_DIR} does not look like an AOSP checkout" >&2
    exit 1
fi

echo "[build_full_image] Building redroid_arm64_only-userdebug in ${AOSP_DIR} (-j${JOBS})..."
(
    cd "${AOSP_DIR}"
    # AOSP envsetup.sh is not nounset-safe
    set +u
    source build/envsetup.sh
    lunch redroid_arm64_only-userdebug
    set -u
    m -j"${JOBS}"
)

if [[ "${SKIP_PACK}" != "1" ]]; then
    AOSP_DIR="${AOSP_DIR}" OUT_TAR="${OUT_TAR}" "${SCRIPT_DIR}/pack_docker_image.sh"
fi
