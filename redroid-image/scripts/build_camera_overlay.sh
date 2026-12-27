#!/usr/bin/env bash
set -euo pipefail

# Fast incremental build of ONLY the patched External Camera AIDL HAL and
# CameraService (libcameraservice.so), staged into redroid-image/prebuilt/
# for building Dockerfile.overlay on top of an existing Redroid 14 image.
#
# Usage:
#   AOSP_DIR=/mnt/ssd/redroid ./scripts/build_camera_overlay.sh

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IMAGE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
AOSP_DIR="${AOSP_DIR:-${PWD}}"
JOBS="${JOBS:-$(nproc 2>/dev/null || echo 8)}"
PRODUCT_OUT="${AOSP_DIR}/out/target/product/redroid_arm64_only"
PREBUILT_DIR="${IMAGE_DIR}/prebuilt"

if [[ ! -f "${AOSP_DIR}/build/envsetup.sh" ]]; then
    echo "[build_camera_overlay] ERROR: ${AOSP_DIR} does not look like an AOSP checkout" >&2
    exit 1
fi

echo "[build_camera_overlay] Building camera HAL + libcameraservice in ${AOSP_DIR} (-j${JOBS})..."
(
    cd "${AOSP_DIR}"
    set +u
    source build/envsetup.sh
    lunch redroid_arm64_only-userdebug
    set -u
    m -j"${JOBS}" android.hardware.camera.provider-V1-external-service libcameraservice
)

echo "[build_camera_overlay] Staging binaries into ${PREBUILT_DIR}..."
mkdir -p "${PREBUILT_DIR}/bin/hw" "${PREBUILT_DIR}/etc/init" "${PREBUILT_DIR}/lib64" "${PREBUILT_DIR}/system_lib64"

cp "${PRODUCT_OUT}/vendor/bin/hw/android.hardware.camera.provider-V1-external-service" \
   "${PREBUILT_DIR}/bin/hw/"
cp "${PRODUCT_OUT}/vendor/etc/init/android.hardware.camera.provider-V1-external-service.rc" \
   "${PREBUILT_DIR}/etc/init/"
cp "${PRODUCT_OUT}/vendor/lib64/android.hardware.camera.provider-V1-external-impl.so" \
   "${PRODUCT_OUT}/vendor/lib64/camera.device-external-impl.so" \
   "${PREBUILT_DIR}/lib64/"
cp "${PRODUCT_OUT}/system/lib64/libcameraservice.so" \
   "${PREBUILT_DIR}/system_lib64/"

ls -lh "${PREBUILT_DIR}/bin/hw/" "${PREBUILT_DIR}/lib64/" "${PREBUILT_DIR}/system_lib64/"
echo "[build_camera_overlay] Ready! Build Docker overlay on Raspberry Pi with:"
echo "  cd ${IMAGE_DIR} && docker build -f Dockerfile.overlay --build-arg BASE_IMAGE=redroid:custom -t redroid:custom-cam ."
