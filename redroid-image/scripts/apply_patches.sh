#!/usr/bin/env bash
set -euo pipefail

# Apply all Remote Phone patches to a synced Redroid 14 AOSP tree (idempotent).
#
# Usage:
#   AOSP_DIR=/mnt/ssd/redroid-build ./scripts/apply_patches.sh

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IMAGE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
AOSP_DIR="${AOSP_DIR:-${PWD}}"

apply_one() {
    local rel_repo="$1"
    local patch_file="$2"
    local repo_dir="${AOSP_DIR}/${rel_repo}"

    if [[ ! -d "${repo_dir}" ]]; then
        echo "[apply_patches] ERROR: Missing repo directory ${repo_dir}" >&2
        exit 1
    fi

    if git -C "${repo_dir}" apply --reverse --check "${patch_file}" >/dev/null 2>&1; then
        echo "[apply_patches] Already applied: ${rel_repo} ($(basename "${patch_file}"))"
        return 0
    fi

    echo "[apply_patches] Applying $(basename "${patch_file}") -> ${rel_repo}"
    git -C "${repo_dir}" apply --check "${patch_file}"
    git -C "${repo_dir}" apply "${patch_file}"
}

apply_one "device/redroid"      "${IMAGE_DIR}/patches/device_redroid.patch"
apply_one "frameworks/base"     "${IMAGE_DIR}/patches/frameworks_base.patch"
apply_one "frameworks/av"       "${IMAGE_DIR}/patches/frameworks_av.patch"
apply_one "hardware/interfaces" "${IMAGE_DIR}/patches/hardware_interfaces.patch"

echo "[apply_patches] All 4 patches applied cleanly."
