#!/usr/bin/env bash
set -euo pipefail

# Builds the android-arm64-builder Docker image on the Raspberry Pi (or locally on Linux arm64).
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PI_HOST="${PI_HOST:-igoryator@192.168.101.136}"
REMOTE_DIR="/mnt/storage/android-builder"

echo "[android-builder] Syncing Dockerfile to $PI_HOST:$REMOTE_DIR..."
ssh "$PI_HOST" "mkdir -p $REMOTE_DIR/gradle-cache $REMOTE_DIR/android-home"
scp -q "$SCRIPT_DIR/Dockerfile" "$PI_HOST:$REMOTE_DIR/Dockerfile"

echo "[android-builder] Building android-arm64-builder:latest on $PI_HOST..."
ssh "$PI_HOST" "cd $REMOTE_DIR && docker build -t android-arm64-builder:latest ."
