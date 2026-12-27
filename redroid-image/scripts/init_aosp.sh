#!/usr/bin/env bash
set -euo pipefail

# Initialize a clean, reproducible Redroid 14 (ARM64) AOSP workspace with
# Google Play (MindTheGapps, optional) and Remote Phone camera/framework patches.
#
# Usage:
#   AOSP_DIR=/mnt/ssd/redroid-build ./scripts/init_aosp.sh
#
# Environment variables:
#   AOSP_DIR        Target checkout directory (default: ./aosp-redroid-14)
#   AOSP_REFERENCE  Optional path to an existing AOSP checkout to share git objects via --reference
#   WITH_GAPPS      1 (default) to include MindTheGapps Google Play, 0 to skip
#   NETWORK_JOBS    Parallel network fetch jobs (default: 3; higher values trigger Google HTTP 429)
#   CHECKOUT_JOBS   Parallel local checkout jobs (default: nproc or 8)
#   SKIP_PATCHES    1 to only sync without applying patches

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IMAGE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

AOSP_DIR="${AOSP_DIR:-${PWD}/aosp-redroid-14}"
AOSP_REFERENCE="${AOSP_REFERENCE:-}"
WITH_GAPPS="${WITH_GAPPS:-1}"
NETWORK_JOBS="${NETWORK_JOBS:-3}"
CHECKOUT_JOBS="${CHECKOUT_JOBS:-$(nproc 2>/dev/null || echo 8)}"
SKIP_PATCHES="${SKIP_PATCHES:-0}"

echo "[init_aosp] Target directory : ${AOSP_DIR}"
echo "[init_aosp] MindTheGapps     : ${WITH_GAPPS}"
echo "[init_aosp] Sync jobs        : network=${NETWORK_JOBS}, checkout=${CHECKOUT_JOBS}"
if [[ -n "${AOSP_REFERENCE}" ]]; then
    echo "[init_aosp] Git reference    : ${AOSP_REFERENCE}"
fi

mkdir -p "${AOSP_DIR}"
cd "${AOSP_DIR}"

REPO_INIT_ARGS=(
    -u https://android.googlesource.com/platform/manifest
    -b android14-gsi
    --depth=1
    --git-lfs
)
if [[ -n "${AOSP_REFERENCE}" ]]; then
    REPO_INIT_ARGS+=(--reference="${AOSP_REFERENCE}")
fi

echo "[init_aosp] Running repo init..."
repo init "${REPO_INIT_ARGS[@]}"

echo "[init_aosp] Installing pinned AOSP 14 snapshot manifest..."
cp "${IMAGE_DIR}/manifests/aosp-14-snapshot.xml" .repo/manifests/snapshot.xml
repo init -m snapshot.xml

echo "[init_aosp] Installing local_manifests..."
mkdir -p .repo/local_manifests
cp "${IMAGE_DIR}/local_manifests/redroid.xml" .repo/local_manifests/redroid.xml
cp "${IMAGE_DIR}/local_manifests/webview.xml" .repo/local_manifests/webview.xml
if [[ "${WITH_GAPPS}" == "1" ]]; then
    cp "${IMAGE_DIR}/local_manifests/gapps.xml" .repo/local_manifests/gapps.xml
else
    rm -f .repo/local_manifests/gapps.xml
fi

echo "[init_aosp] Running repo sync (network=${NETWORK_JOBS}, checkout=${CHECKOUT_JOBS})..."
SYNC_OK=0
for attempt in 1 2 3; do
    if repo sync -c --no-clone-bundle --no-tags \
        --jobs-network="${NETWORK_JOBS}" \
        --jobs-checkout="${CHECKOUT_JOBS}" \
        --retry-fetches=5; then
        SYNC_OK=1
        break
    fi
    echo "[init_aosp] repo sync attempt ${attempt}/3 hit a transient error; retrying in 10s..."
    sleep 10
done
if [[ "${SYNC_OK}" != "1" ]]; then
    echo "[init_aosp] ERROR: repo sync failed after 3 attempts" >&2
    exit 1
fi

if [[ "${SKIP_PATCHES}" != "1" ]]; then
    AOSP_DIR="${AOSP_DIR}" "${SCRIPT_DIR}/apply_patches.sh"
fi

echo "[init_aosp] Done! Workspace ready at ${AOSP_DIR}"
