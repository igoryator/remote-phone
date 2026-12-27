#!/usr/bin/env bash
set -euo pipefail

# Deploy a built Redroid 14 (ARM64) image directly onto a Raspberry Pi,
# baking in the Remote Phone camera overlay XMLs, importing into Docker with
# rollback backup, recreating the Redroid container, and restarting remote-phone-server.
#
# Can be run either:
#   1. Directly on the AOSP build host:
#        AOSP_DIR=/mnt/ssd/redroid-build PI_HOST=igoryator@192.168.101.136 ./scripts/deploy_to_pi.sh
#   2. From a workstation (e.g. macOS) streaming from BUILD_HOST -> PI_HOST:
#        BUILD_HOST=igoryator@192.168.101.169 AOSP_DIR=/mnt/ssd/redroid-build \
#        PI_HOST=igoryator@192.168.101.136 ./scripts/deploy_to_pi.sh
#   3. From a pre-packed tarball created by pack_docker_image.sh:
#        TAR_FILE=~/redroid-custom-cam.tar.xz PI_HOST=igoryator@192.168.101.136 ./scripts/deploy_to_pi.sh
#
# Environment variables:
#   PI_HOST          SSH destination for Raspberry Pi (default: igoryator@192.168.101.136)
#   BUILD_HOST       Optional SSH destination for remote AOSP build host (omit if running locally on build host)
#   AOSP_DIR         Path to built AOSP tree (default: ${PWD})
#   TAR_FILE         Optional pre-packed .tar.xz rootfs (skips system.img/vendor.img packing)
#   IMAGE_NAME       Docker image tag on Pi (default: redroid:custom-cam)
#   PI_COMPOSE_DIR   Directory with Redroid docker-compose.yml on Pi (default: /mnt/storage/cloud-phone/instance-1)
#   PI_SERVICE       Redroid compose service name (default: redroid)
#   PI_CONTAINER     Redroid container name (default: redroid-1)
#   PI_SERVER_DIR    Optional remote-phone-server compose directory on Pi (default: /mnt/storage/cloud-phone/remote-phone-server)
#   PI_STAGE_DIR     Temporary staging directory on Pi (default: /mnt/storage/cloud-phone/.redroid-deploy-tmp)
#   SKIP_RESTART     1 to only import the Docker image without recreating containers

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IMAGE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

PI_HOST="${PI_HOST:-igoryator@192.168.101.136}"
BUILD_HOST="${BUILD_HOST:-}"
AOSP_DIR="${AOSP_DIR:-${PWD}}"
TAR_FILE="${TAR_FILE:-}"
IMAGE_NAME="${IMAGE_NAME:-redroid:custom-cam}"
PI_COMPOSE_DIR="${PI_COMPOSE_DIR:-/mnt/storage/cloud-phone/instance-1}"
PI_SERVICE="${PI_SERVICE:-redroid}"
PI_CONTAINER="${PI_CONTAINER:-redroid-1}"
PI_SERVER_DIR="${PI_SERVER_DIR:-/mnt/storage/cloud-phone/remote-phone-server}"
PI_STAGE_DIR="${PI_STAGE_DIR:-/mnt/storage/cloud-phone/.redroid-deploy-tmp}"
SKIP_RESTART="${SKIP_RESTART:-0}"

PRODUCT_OUT="${AOSP_DIR}/out/target/product/redroid_arm64_only"

echo "[deploy_redroid] Target Pi      : ${PI_HOST}"
echo "[deploy_redroid] Docker image   : ${IMAGE_NAME}"
if [[ -n "${TAR_FILE}" ]]; then
    echo "[deploy_redroid] Source tarball : ${TAR_FILE}"
else
    echo "[deploy_redroid] Build source   : ${BUILD_HOST:+${BUILD_HOST}:}${PRODUCT_OUT}"
fi

# Backup previous Docker image tag on Pi if present
ssh "${PI_HOST}" "if docker image inspect '${IMAGE_NAME}' >/dev/null 2>&1; then docker tag '${IMAGE_NAME}' '${IMAGE_NAME}-backup'; echo '[deploy_redroid] Backed up previous image as ${IMAGE_NAME}-backup'; fi"

if [[ -n "${TAR_FILE}" ]]; then
    if [[ ! -f "${TAR_FILE}" ]]; then
        echo "[deploy_redroid] ERROR: TAR_FILE not found: ${TAR_FILE}" >&2
        exit 1
    fi
    echo "[deploy_redroid] Streaming ${TAR_FILE} -> docker import ${IMAGE_NAME} on ${PI_HOST}..."
    xz -dc "${TAR_FILE}" | ssh "${PI_HOST}" "docker import --change 'ENTRYPOINT [\"/init\", \"qemu=1\", \"androidboot.hardware=redroid\"]' - '${IMAGE_NAME}'"
else
    # Verify system.img and vendor.img exist on build host
    if [[ -n "${BUILD_HOST}" ]]; then
        ssh "${BUILD_HOST}" "test -f '${PRODUCT_OUT}/system.img' && test -f '${PRODUCT_OUT}/vendor.img'" \
            || { echo "[deploy_redroid] ERROR: system.img/vendor.img not found on ${BUILD_HOST}:${PRODUCT_OUT}" >&2; exit 1; }
    else
        if [[ ! -f "${PRODUCT_OUT}/system.img" || ! -f "${PRODUCT_OUT}/vendor.img" ]]; then
            echo "[deploy_redroid] ERROR: system.img/vendor.img not found in ${PRODUCT_OUT}" >&2
            exit 1
        fi
    fi

    echo "[deploy_redroid] Preparing staging dir ${PI_STAGE_DIR} and syncing camera overlay XMLs..."
    ssh "${PI_HOST}" "rm -rf '${PI_STAGE_DIR}' && mkdir -p '${PI_STAGE_DIR}/overlay'"
    scp -q "${IMAGE_DIR}/overlay/"*.xml "${PI_HOST}:${PI_STAGE_DIR}/overlay/"

    echo "[deploy_redroid] Streaming system.img + vendor.img -> ${PI_HOST}:${PI_STAGE_DIR}..."
    if [[ -n "${BUILD_HOST}" ]]; then
        ssh "${BUILD_HOST}" "tar -C '${PRODUCT_OUT}' -cf - system.img vendor.img | gzip -1" \
            | ssh "${PI_HOST}" "gzip -d | tar -C '${PI_STAGE_DIR}' -xf -"
    else
        tar -C "${PRODUCT_OUT}" -cf - system.img vendor.img | gzip -1 \
            | ssh "${PI_HOST}" "gzip -d | tar -C '${PI_STAGE_DIR}' -xf -"
    fi

    echo "[deploy_redroid] Packing combined rootfs + camera overlay and importing ${IMAGE_NAME} on ${PI_HOST}..."
    ssh "${PI_HOST}" "PI_STAGE_DIR='${PI_STAGE_DIR}' IMAGE_NAME='${IMAGE_NAME}' bash -s" <<'REMOTE_PACK'
set -euo pipefail
trap 'rm -rf "${PI_STAGE_DIR}"' EXIT
docker run --rm --privileged \
  -v "${PI_STAGE_DIR}:/work" \
  debian:bookworm-slim bash -c '
    set -euo pipefail
    apt-get update -qq >/dev/null
    apt-get install -y -qq --no-install-recommends rsync android-sdk-libsparse-utils >/dev/null
    mkdir -p /mnt/sys /mnt/vnd /work/rootfs
    rm -rf /work/rootfs/*
    simg2img /work/system.img /work/system.raw.img 2>/dev/null || ln -sf /work/system.img /work/system.raw.img
    simg2img /work/vendor.img /work/vendor.raw.img 2>/dev/null || ln -sf /work/vendor.img /work/vendor.raw.img
    mount -o loop,ro /work/system.raw.img /mnt/sys
    mount -o loop,ro /work/vendor.raw.img /mnt/vnd
    rsync -aAX /mnt/sys/ /work/rootfs/
    mkdir -p /work/rootfs/vendor
    rsync -aAX /mnt/vnd/ /work/rootfs/vendor/
    umount /mnt/sys /mnt/vnd
    mkdir -p /work/rootfs/vendor/etc/vintf/manifest /work/rootfs/vendor/etc/permissions
    install -m 0644 /work/overlay/vintf-camera-provider.xml /work/rootfs/vendor/etc/vintf/manifest/android.hardware.camera.provider-V1-external-service.xml
    install -m 0644 /work/overlay/external_camera_config.xml /work/rootfs/vendor/etc/external_camera_config.xml
    install -m 0644 /work/overlay/media_profiles_V1_0.xml /work/rootfs/vendor/etc/media_profiles_V1_0.xml
    install -m 0644 /work/overlay/android.hardware.camera.full.xml /work/rootfs/vendor/etc/permissions/android.hardware.camera.full.xml
    tar --xattrs --xattrs-include="*" --numeric-owner -cf - -C /work/rootfs .
    rm -rf /work/rootfs /work/system.raw.img /work/vendor.raw.img
  ' | docker import \
    --change 'ENTRYPOINT ["/init", "qemu=1", "androidboot.hardware=redroid"]' \
    - "${IMAGE_NAME}"
REMOTE_PACK
fi

if [[ "${SKIP_RESTART}" == "1" ]]; then
    echo "[deploy_redroid] SKIP_RESTART=1 set; image ${IMAGE_NAME} imported cleanly."
    exit 0
fi

echo "[deploy_redroid] Recreating ${PI_CONTAINER} and verifying boot, cameras, WebView, and Play Store..."
ssh "${PI_HOST}" "PI_COMPOSE_DIR='${PI_COMPOSE_DIR}' PI_SERVICE='${PI_SERVICE}' PI_CONTAINER='${PI_CONTAINER}' PI_SERVER_DIR='${PI_SERVER_DIR}' bash -s" <<'REMOTE_BOOT'
set -euo pipefail
cd "${PI_COMPOSE_DIR}"
docker compose up -d --force-recreate "${PI_SERVICE}"

echo "[deploy_redroid] Waiting for ${PI_CONTAINER} boot + 2 cameras..."
BOOTED=0
for i in $(seq 1 60); do
  if docker exec "${PI_CONTAINER}" getprop sys.boot_completed 2>/dev/null | grep -q "^1$"; then
    if docker exec "${PI_CONTAINER}" dumpsys media.camera 2>/dev/null | grep -q "Number of camera devices: 2"; then
      echo "[deploy_redroid] Booted cleanly with 2 cameras in ${i}s!"
      BOOTED=1
      break
    fi
  fi
  sleep 1
done

if [[ "${BOOTED}" != "1" ]]; then
  echo "[deploy_redroid] WARNING: Timed out waiting for boot/cameras; check docker logs / dmesg." >&2
  exit 1
fi

echo "=== Cameras ==="
docker exec "${PI_CONTAINER}" dumpsys media.camera | grep -E "Number of camera devices:|Facing:|Orientation:" | head -n 10
echo "=== WebView ==="
docker exec "${PI_CONTAINER}" dumpsys webviewupdate | grep -E "Current WebView package|Valid package" | head -n 4
echo "=== Google Play ==="
docker exec "${PI_CONTAINER}" pm list packages | grep -E "com.android.vending|com.google.android.gms|com.google.android.gsf" || true

if [[ -d "${PI_SERVER_DIR}" && -f "${PI_SERVER_DIR}/docker-compose.yml" ]]; then
  echo "[deploy_redroid] Restarting remote-phone-server..."
  cd "${PI_SERVER_DIR}"
  docker compose restart remote-phone-server
  sleep 3
  docker logs --tail 10 remote-phone-server
fi
REMOTE_BOOT

echo "[deploy_redroid] Deployment complete!"
