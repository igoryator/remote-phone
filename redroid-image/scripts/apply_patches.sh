#!/usr/bin/env bash
set -euo pipefail

# Apply all upstream Redroid 14 container patches + Remote Phone patches
# to a synced AOSP 14 tree (idempotent).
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
        echo "[apply_patches] Already applied: ${rel_repo} ($(basename "$(dirname "${patch_file}")")/$(basename "${patch_file}"))"
        return 0
    fi

    echo "[apply_patches] Applying $(basename "$(dirname "${patch_file}")")/$(basename "${patch_file}") -> ${rel_repo}"
    git -C "${repo_dir}" apply --check "${patch_file}"
    git -C "${repo_dir}" apply "${patch_file}"
}

UPSTREAM="${IMAGE_DIR}/patches/redroid-upstream"
CUSTOM="${IMAGE_DIR}/patches/remote-phone"

# 1. Upstream Redroid 14 container-boot patches (remote-android/redroid-patches)
apply_one "external/minijail"             "${UPSTREAM}/external_minijail.patch"
apply_one "external/selinux"              "${UPSTREAM}/external_selinux.patch"
apply_one "frameworks/av"                 "${UPSTREAM}/frameworks_av.patch"
apply_one "frameworks/base"               "${UPSTREAM}/frameworks_base.patch"
apply_one "frameworks/native"             "${UPSTREAM}/frameworks_native.patch"
apply_one "packages/modules/Connectivity" "${UPSTREAM}/packages_modules_Connectivity.patch"
apply_one "system/bpf"                    "${UPSTREAM}/system_bpf.patch"
apply_one "system/core"                   "${UPSTREAM}/system_core.patch"
apply_one "system/libhwbinder"            "${UPSTREAM}/system_libhwbinder.patch"
apply_one "system/libvintf"               "${UPSTREAM}/system_libvintf.patch"
apply_one "system/netd"                   "${UPSTREAM}/system_netd.patch"
apply_one "system/vold"                   "${UPSTREAM}/system_vold.patch"

# 2. Remote Phone + Google Play + Camera HAL + guest-mode gralloc patches
apply_one "device/redroid"                "${CUSTOM}/device_redroid.patch"
apply_one "frameworks/base"               "${CUSTOM}/frameworks_base.patch"
apply_one "frameworks/av"                 "${CUSTOM}/frameworks_av.patch"
apply_one "hardware/interfaces"           "${CUSTOM}/hardware_interfaces.patch"
apply_one "vendor/redroid"                "${CUSTOM}/vendor_redroid.patch"

echo "[apply_patches] All 17 patches (12 upstream Redroid + 5 Remote Phone) applied cleanly."
