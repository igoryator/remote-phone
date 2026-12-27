#!/usr/bin/env bash
set -euo pipefail

# Builds android-client inside android-arm64-builder on Raspberry Pi (reusing cached Gradle/SDK)
# and installs the APK onto the USB-connected Android phone on this Mac.
#
# Usage:
#   ./build_and_install.sh            # builds & installs release APK (default)
#   ./build_and_install.sh debug      # builds & installs debug APK
#   SKIP_INSTALL=1 ./build_and_install.sh release

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PI_HOST="${PI_HOST:-igoryator@192.168.101.136}"
BUILD_TYPE="${1:-${BUILD_TYPE:-release}}"
REMOTE_PROJ_DIR="/mnt/storage/android-builder/remote-phone-client"

case "$BUILD_TYPE" in
    release)
        GRADLE_TASK="assembleRelease"
        APK_NAME="app-release.apk"
        ;;
    debug)
        GRADLE_TASK="assembleDebug"
        APK_NAME="app-debug.apk"
        ;;
    *)
        echo "[android-client] ERROR: Unknown build type '$BUILD_TYPE' (use 'release' or 'debug')" >&2
        exit 1
        ;;
esac

APK_OUT_DIR="$SCRIPT_DIR/app/build/outputs/apk/$BUILD_TYPE"
APK_OUT="$APK_OUT_DIR/$APK_NAME"
mkdir -p "$APK_OUT_DIR"

# Auto-create a local gitignored release keystore once if building release and none exists yet
if [[ "$BUILD_TYPE" == "release" && ! -f "$SCRIPT_DIR/keystore.properties" ]]; then
    echo "[android-client] Generating local release signing keystore (gitignored)..."
    KEY_PASS="$(openssl rand -hex 16)"
    ssh "$PI_HOST" "mkdir -p $REMOTE_PROJ_DIR && docker run --rm -v $REMOTE_PROJ_DIR:/work --entrypoint keytool android-arm64-builder:latest \
        -genkeypair -v -keystore /work/release.keystore -alias remotephone \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass '$KEY_PASS' -keypass '$KEY_PASS' \
        -dname 'CN=Remote Phone, OU=Mobile, O=igoryator, C=US'"
    scp -q "$PI_HOST:$REMOTE_PROJ_DIR/release.keystore" "$SCRIPT_DIR/release.keystore"
    ssh "$PI_HOST" "docker run --rm -v $REMOTE_PROJ_DIR:/work --entrypoint rm android-arm64-builder:latest -f /work/release.keystore"
    chmod 600 "$SCRIPT_DIR/release.keystore"
    cat > "$SCRIPT_DIR/keystore.properties" <<EOF
storeFile=release.keystore
storePassword=$KEY_PASS
keyAlias=remotephone
keyPassword=$KEY_PASS
EOF
    chmod 600 "$SCRIPT_DIR/keystore.properties"
fi

echo "[android-client] Syncing project to $PI_HOST:$REMOTE_PROJ_DIR ($BUILD_TYPE)..."
ssh "$PI_HOST" "mkdir -p $REMOTE_PROJ_DIR"
rsync -az --delete \
    --exclude '.gradle' \
    --exclude 'build' \
    --exclude 'app/build' \
    "$SCRIPT_DIR/" "$PI_HOST:$REMOTE_PROJ_DIR/"

echo "[android-client] Building $APK_NAME via android-arm64-builder on Pi..."
ssh "$PI_HOST" "docker run --rm \
    -v $REMOTE_PROJ_DIR:/work \
    -v /mnt/storage/android-builder/gradle-cache:/root/.gradle \
    -v /mnt/storage/android-builder/android-home:/root/.android \
    -e GRADLE_USER_HOME=/root/.gradle \
    -e ANDROID_USER_HOME=/root/.android \
    android-arm64-builder:latest \
    gradle $GRADLE_TASK --no-daemon --stacktrace -Pandroid.aapt2FromMavenOverride=/opt/arm64-tools/aapt2"

echo "[android-client] Pulling $APK_NAME..."
scp -q "$PI_HOST:$REMOTE_PROJ_DIR/app/build/outputs/apk/$BUILD_TYPE/$APK_NAME" "$APK_OUT"
ls -lh "$APK_OUT"

if [[ "${SKIP_INSTALL:-0}" != "1" ]]; then
    echo "[android-client] Installing $APK_NAME onto connected Android phone..."
    export ADB_LIBUSB=1
    adb devices -l
    if ! adb install -r "$APK_OUT" 2>&1; then
        echo "[android-client] Signature changed (e.g. debug -> release); reinstalling cleanly..."
        adb uninstall com.igoryator.remotephone || true
        adb install "$APK_OUT"
    fi
    echo "[android-client] Installed successfully!"
fi
