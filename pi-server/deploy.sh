#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
PI_HOST="${PI_HOST:-igoryator@192.168.101.136}"
REMOTE_DIR="/mnt/storage/cloud-phone/remote-phone-server"

AGENT_JAR="$ROOT_DIR/device-agent/build/remote-phone-agent.jar"
X264_BIN="$ROOT_DIR/device-agent/build/remote-x264-enc"
if [[ ! -f "$AGENT_JAR" || ! -f "$X264_BIN" ]]; then
    echo "[deploy] Building device-agent + native x264 encoder first..."
    "$ROOT_DIR/device-agent/build.sh"
fi

echo "[deploy] Preparing $PI_HOST:$REMOTE_DIR..."
ssh "$PI_HOST" "mkdir -p $REMOTE_DIR"
scp -q \
    "$SCRIPT_DIR/Dockerfile" \
    "$SCRIPT_DIR/docker-compose.yml" \
    "$SCRIPT_DIR/server.py" \
    "$SCRIPT_DIR/v4l2_writer.py" \
    "$SCRIPT_DIR/placeholder_720p.jpg" \
    "$AGENT_JAR" \
    "$X264_BIN" \
    "$PI_HOST:$REMOTE_DIR/"

echo "[deploy] Building and starting remote-phone-server container..."
ssh "$PI_HOST" "cd $REMOTE_DIR && docker compose up -d --build"

sleep 2
ssh "$PI_HOST" "docker ps --filter name=remote-phone-server --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}' && docker logs --tail 25 remote-phone-server"
