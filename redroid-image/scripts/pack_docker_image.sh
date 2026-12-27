#!/usr/bin/env bash
set -euo pipefail

# Pack Redroid system.img + vendor.img + Remote Phone camera overlay XMLs into
# a single combined rootfs tarball suitable for `docker import` on Raspberry Pi.
#
# Usage:
#   AOSP_DIR=/mnt/ssd/redroid-build OUT_TAR=~/redroid-custom-cam.tar.xz ./scripts/pack_docker_image.sh
#
# On Raspberry Pi (arm64):
#   xz -dc redroid-custom-cam.tar.xz | docker import \
#     --change 'ENTRYPOINT ["/init", "qemu=1", "androidboot.hardware=redroid"]' - redroid:custom-cam

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IMAGE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
AOSP_DIR="${AOSP_DIR:-${PWD}}"
PRODUCT_OUT="${AOSP_DIR}/out/target/product/redroid_arm64_only"
OUT_TAR="${OUT_TAR:-${AOSP_DIR}/redroid-custom-cam.tar.xz}"

if [[ ! -f "${PRODUCT_OUT}/system.img" || ! -f "${PRODUCT_OUT}/vendor.img" ]]; then
    echo "[pack] ERROR: system.img / vendor.img not found in ${PRODUCT_OUT}" >&2
    exit 1
fi

WORK_DIR="$(mktemp -d /tmp/redroid-pack.XXXXXX)"
MNT_SYS="${WORK_DIR}/mnt_system"
MNT_VND="${WORK_DIR}/mnt_vendor"
ROOTFS="${WORK_DIR}/combined_root"
RAW_SYS="${WORK_DIR}/system.raw.img"
RAW_VND="${WORK_DIR}/vendor.raw.img"

cleanup() {
    set +e
    sudo umount "${MNT_SYS}" 2>/dev/null
    sudo umount "${MNT_VND}" 2>/dev/null
    sudo rm -rf "${WORK_DIR}"
}
trap cleanup EXIT

mkdir -p "${MNT_SYS}" "${MNT_VND}" "${ROOTFS}"

echo "[pack] Converting sparse images (if needed)..."
SIMG2IMG="$(command -v simg2img || echo "${AOSP_DIR}/out/host/linux-x86/bin/simg2img")"
if [[ -x "${SIMG2IMG}" ]] && "${SIMG2IMG}" "${PRODUCT_OUT}/system.img" "${RAW_SYS}" 2>/dev/null; then
    :
else
    cp "${PRODUCT_OUT}/system.img" "${RAW_SYS}"
fi
if [[ -x "${SIMG2IMG}" ]] && "${SIMG2IMG}" "${PRODUCT_OUT}/vendor.img" "${RAW_VND}" 2>/dev/null; then
    :
else
    cp "${PRODUCT_OUT}/vendor.img" "${RAW_VND}"
fi

echo "[pack] Mounting system.img and vendor.img read-only..."
sudo mount -o loop,ro "${RAW_SYS}" "${MNT_SYS}"
sudo mount -o loop,ro "${RAW_VND}" "${MNT_VND}"

echo "[pack] Copying system + vendor rootfs..."
sudo rsync -aAX "${MNT_SYS}/" "${ROOTFS}/"
sudo mkdir -p "${ROOTFS}/vendor"
sudo rsync -aAX "${MNT_VND}/" "${ROOTFS}/vendor/"

echo "[pack] Installing Remote Phone camera overlay XMLs..."
sudo mkdir -p "${ROOTFS}/vendor/etc/vintf/manifest" "${ROOTFS}/vendor/etc/permissions"
sudo install -m 0644 "${IMAGE_DIR}/overlay/vintf-camera-provider.xml" \
    "${ROOTFS}/vendor/etc/vintf/manifest/android.hardware.camera.provider-V1-external-service.xml"
sudo install -m 0644 "${IMAGE_DIR}/overlay/external_camera_config.xml" \
    "${ROOTFS}/vendor/etc/external_camera_config.xml"
sudo install -m 0644 "${IMAGE_DIR}/overlay/media_profiles_V1_0.xml" \
    "${ROOTFS}/vendor/etc/media_profiles_V1_0.xml"
sudo install -m 0644 "${IMAGE_DIR}/overlay/android.hardware.camera.full.xml" \
    "${ROOTFS}/vendor/etc/permissions/android.hardware.camera.full.xml"

echo "[pack] Creating ${OUT_TAR}..."
sudo tar --xattrs --xattrs-include='*' --numeric-owner -cf - -C "${ROOTFS}" . | xz -T0 > "${OUT_TAR}"
sudo chown "${USER}:${USER}" "${OUT_TAR}" 2>/dev/null || true

ls -lh "${OUT_TAR}"
echo "[pack] Done! Import on Raspberry Pi with:"
echo "  xz -dc $(basename "${OUT_TAR}") | docker import --change 'ENTRYPOINT [\"/init\", \"qemu=1\", \"androidboot.hardware=redroid\"]' - redroid:custom-cam"
