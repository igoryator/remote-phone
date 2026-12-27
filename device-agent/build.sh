#!/usr/bin/env bash
set -euo pipefail

# Builds remote-phone-agent.jar (DEX inside JAR) using android-arm64-builder on the Raspberry Pi.
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PI_HOST="${PI_HOST:-igoryator@192.168.101.136}"
REMOTE_BUILD_DIR="/tmp/remote-phone-agent-build"

mkdir -p "$SCRIPT_DIR/build"

echo "[device-agent] Syncing sources to $PI_HOST:$REMOTE_BUILD_DIR..."
ssh "$PI_HOST" "docker run --rm -v /tmp:/hosttmp android-arm64-builder:latest rm -rf /hosttmp/remote-phone-agent-build && mkdir -p $REMOTE_BUILD_DIR/src"
rsync -az "$SCRIPT_DIR/src/" "$PI_HOST:$REMOTE_BUILD_DIR/src/"

echo "[device-agent] Compiling Java -> DEX inside android-arm64-builder..."
ssh "$PI_HOST" "docker run --rm -u \$(id -u):\$(id -g) -v $REMOTE_BUILD_DIR:/work android-arm64-builder:latest bash -c '
set -euo pipefail
mkdir -p /work/classes /work/out
find /work/src -name \"*.java\" > /work/sources.txt
javac --release 11 -cp /opt/android-sdk/platforms/android-34/android.jar -d /work/classes @/work/sources.txt
/opt/android-sdk/build-tools/34.0.0/d8 --min-api 26 --output /work/out/remote-phone-agent.jar \$(find /work/classes -name \"*.class\")
ls -lh /work/out/remote-phone-agent.jar
'"

echo "[device-agent] Fetching built JAR..."
scp -q "$PI_HOST:$REMOTE_BUILD_DIR/out/remote-phone-agent.jar" "$SCRIPT_DIR/build/remote-phone-agent.jar"
ls -lh "$SCRIPT_DIR/build/remote-phone-agent.jar"
