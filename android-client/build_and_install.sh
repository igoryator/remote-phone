#!/usr/bin/env bash
set -euo pipefail

# Builds android-client inside android-arm64-builder on Raspberry Pi (reusing cached Gradle/SDK)
# and installs the APK onto the USB-connected Android phone on this Mac.
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PI_HOST="${PI_HOST:-igoryator@192.168.101.136}"
REMOTE_PROJ_DIR="/mnt/storage/android-builder/remote-phone-client"
APK_OUT_DIR="$SCRIPT_DIR/app/build/outputs/apk/debug"
APK_OUT="$APK_OUT_DIR/app-debug.apk"

mkdir -p "$APK_OUT_DIR"

echo "[android-client] Syncing project to $PI_HOST:$REMOTE_PROJ_DIR..."
ssh "$PI_HOST" "mkdir -p $REMOTE_PROJ_DIR"
rsync -az --delete \
    --exclude '.gradle' \
    --exclude 'build' \
    --exclude 'app/build' \
    "$SCRIPT_DIR/" "$PI_HOST:$REMOTE_PROJ_DIR/"

echo "[android-client] Building APK via android-arm64-builder on Pi..."
ssh "$PI_HOST" "docker run --rm \
    -v $REMOTE_PROJ_DIR:/work \
    -v /mnt/storage/android-builder/gradle-cache:/root/.gradle \
    -v /mnt/storage/android-builder/android-home:/root/.android \
    -e GRADLE_USER_HOME=/root/.gradle \
    -e ANDROID_USER_HOME=/root/.android \
    android-arm64-builder:latest \
    gradle assembleDebug --no-daemon --stacktrace -Pandroid.aapt2FromMavenOverride=/opt/arm64-tools/aapt2"

echo "[android-client] Pulling APK..."
scp -q "$PI_HOST:$REMOTE_PROJ_DIR/app/build/outputs/apk/debug/app-debug.apk" "$APK_OUT"
ls -lh "$APK_OUT"

if [[ "${SKIP_INSTALL:-0}" != "1" ]]; then
    echo "[android-client] Installing onto connected Android phone..."
    export ADB_LIBUSB=1
    adb devices -l
    adb install -r "$APK_OUT"
    echo "[android-client] Installed successfully!"
fi
