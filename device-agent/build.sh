#!/usr/bin/env bash
set -euo pipefail

# Builds:
#   1. device-agent/build/remote-phone-agent.jar (DEX inside JAR) via android-arm64-builder on Pi
#   2. device-agent/build/remote-x264-enc        (static ARM64 NEON libx264 binary) on Pi
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PI_HOST="${PI_HOST:-igoryator@192.168.101.136}"
REMOTE_BUILD_DIR="/tmp/remote-phone-agent-build"

mkdir -p "$SCRIPT_DIR/build"

echo "[device-agent] Syncing Java & native sources to $PI_HOST:$REMOTE_BUILD_DIR..."
ssh "$PI_HOST" "docker run --rm -v /tmp:/hosttmp android-arm64-builder:latest rm -rf /hosttmp/remote-phone-agent-build && mkdir -p $REMOTE_BUILD_DIR/src $REMOTE_BUILD_DIR/native"
rsync -az "$SCRIPT_DIR/src/" "$PI_HOST:$REMOTE_BUILD_DIR/src/"
rsync -az "$SCRIPT_DIR/native/" "$PI_HOST:$REMOTE_BUILD_DIR/native/"

echo "[device-agent] Compiling Java -> DEX inside android-arm64-builder..."
ssh "$PI_HOST" "docker run --rm -u \$(id -u):\$(id -g) -v $REMOTE_BUILD_DIR:/work android-arm64-builder:latest bash -c '
set -euo pipefail
mkdir -p /work/classes /work/out
find /work/src -name \"*.java\" > /work/sources.txt
javac --release 11 -cp /opt/android-sdk/platforms/android-34/android.jar -d /work/classes @/work/sources.txt
/opt/android-sdk/build-tools/34.0.0/d8 --min-api 26 --output /work/out/remote-phone-agent.jar \$(find /work/classes -name \"*.class\")
ls -lh /work/out/remote-phone-agent.jar
'"

echo "[device-agent] Building static ARM64 NEON remote-x264-enc..."
ssh "$PI_HOST" "
if ! docker image inspect remote-x264-builder:latest >/dev/null 2>&1; then
    docker build -t remote-x264-builder:latest -f $REMOTE_BUILD_DIR/native/Dockerfile.x264-builder $REMOTE_BUILD_DIR/native
fi
docker run --rm -u \$(id -u):\$(id -g) -v $REMOTE_BUILD_DIR:/work remote-x264-builder:latest bash -c '
set -euo pipefail
gcc -O3 -static -Wall -Wextra /work/native/remote_x264_enc.c -lx264 -lm -lpthread -o /work/out/remote-x264-enc
strip /work/out/remote-x264-enc || true
ls -lh /work/out/remote-x264-enc
'
"

echo "[device-agent] Fetching built artifacts..."
scp -q "$PI_HOST:$REMOTE_BUILD_DIR/out/remote-phone-agent.jar" "$SCRIPT_DIR/build/remote-phone-agent.jar"
scp -q "$PI_HOST:$REMOTE_BUILD_DIR/out/remote-x264-enc" "$SCRIPT_DIR/build/remote-x264-enc"
chmod +x "$SCRIPT_DIR/build/remote-x264-enc"
ls -lh "$SCRIPT_DIR/build/remote-phone-agent.jar" "$SCRIPT_DIR/build/remote-x264-enc"
