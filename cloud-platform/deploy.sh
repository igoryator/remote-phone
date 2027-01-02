#!/usr/bin/env bash
set -euo pipefail

# Deploy or update Remote Phone Cloud Platform (Caddy HTTPS + Portal + TLS Gateway + APK)
# on a provisioned ARM64 cloud host (e.g. Hetzner CAX21).
#
# Usage:
#   CLOUD_HOST=root@<YOUR_SERVER_IP> DOMAIN=remotephone.example.com ./deploy.sh
#   CLOUD_HOST=root@<YOUR_SERVER_IP> DOMAIN=myphone.duckdns.org ./deploy.sh

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

CLOUD_HOST="${CLOUD_HOST:?Set CLOUD_HOST=root@<YOUR_SERVER_IP>}"
REMOTE_DIR="${REMOTE_DIR:-/opt/remote-phone/platform}"
DOMAIN="${DOMAIN:-}"
HOST_IP="${CLOUD_HOST#*@}"
ADMIN_USER="${ADMIN_USER:-admin}"
ADMIN_PASS="${ADMIN_PASS:-}"

AGENT_JAR="$ROOT_DIR/device-agent/build/remote-phone-agent.jar"
X264_BIN="$ROOT_DIR/device-agent/build/remote-x264-enc"
APK_FILE="$ROOT_DIR/android-client/app/build/outputs/apk/release/app-release.apk"

if [[ ! -f "$AGENT_JAR" || ! -f "$X264_BIN" ]]; then
    echo "[deploy] Building device-agent + native x264 encoder first..."
    "$ROOT_DIR/device-agent/build.sh"
fi

echo "[deploy] Preparing directories on $CLOUD_HOST..."
ssh "$CLOUD_HOST" "mkdir -p $REMOTE_DIR/portal/static/player $REMOTE_DIR/gateway /opt/remote-phone/portal-data /opt/remote-phone/users /opt/remote-phone/downloads"

echo "[deploy] Syncing cloud-platform files..."
scp -q "$SCRIPT_DIR/docker-compose.yml" "$SCRIPT_DIR/Caddyfile" "$SCRIPT_DIR/.env.example" "$CLOUD_HOST:$REMOTE_DIR/"
scp -q "$SCRIPT_DIR/portal/Dockerfile" "$SCRIPT_DIR/portal/requirements.txt" \
    "$SCRIPT_DIR/portal/db.py" "$SCRIPT_DIR/portal/docker_mgr.py" \
    "$SCRIPT_DIR/portal/app.py" "$SCRIPT_DIR/portal/admin_cli.py" \
    "$CLOUD_HOST:$REMOTE_DIR/portal/"
scp -q "$SCRIPT_DIR/portal/static/index.html" "$CLOUD_HOST:$REMOTE_DIR/portal/static/"
scp -q "$SCRIPT_DIR/portal/static/player/"* "$CLOUD_HOST:$REMOTE_DIR/portal/static/player/"

scp -q "$SCRIPT_DIR/gateway/Dockerfile" "$SCRIPT_DIR/gateway/gateway.py" \
    "$ROOT_DIR/pi-server/v4l2_writer.py" "$ROOT_DIR/pi-server/placeholder_720p.jpg" \
    "$AGENT_JAR" "$X264_BIN" \
    "$CLOUD_HOST:$REMOTE_DIR/gateway/"

if [[ -f "$APK_FILE" ]]; then
    echo "[deploy] Uploading release APK ($(du -h "$APK_FILE" | cut -f1))..."
    scp -q "$APK_FILE" "$CLOUD_HOST:/opt/remote-phone/downloads/remote-phone.apk"
else
    echo "[deploy] Note: Release APK not found at $APK_FILE (skipping APK upload)"
fi

echo "[deploy] Ensuring .env exists on $CLOUD_HOST..."
ssh "$CLOUD_HOST" "REMOTE_DIR='$REMOTE_DIR' DOMAIN='$DOMAIN' HOST_IP='$HOST_IP' ADMIN_USER='$ADMIN_USER' ADMIN_PASS='$ADMIN_PASS' bash -s" <<'ENV_EOF'
set -euo pipefail
ENV_FILE="$REMOTE_DIR/.env"
if [[ ! -f "$ENV_FILE" ]]; then
    GEN_PASS="${ADMIN_PASS:-$(openssl rand -base64 15 | tr -dc 'A-Za-z0-9' | head -c 16)}"
    GEN_SECRET="$(openssl rand -hex 24)"
    EFF_DOMAIN="${DOMAIN:-remotephone.${HOST_IP}.sslip.io}"
    cat >"$ENV_FILE" <<EOF
DOMAIN=${EFF_DOMAIN}
STREAM_PORT=9443
MAX_SLOTS=4
VIDEO_START=60
IDLE_HIBERNATE_SEC=900
INTERNAL_API_SECRET=${GEN_SECRET}
ADMIN_USER=${ADMIN_USER}
ADMIN_PASS=${GEN_PASS}
REDROID_IMAGE=redroid:custom-cam
REDROID_GPU_MODE=guest
REDROID_MEM_LIMIT=3g
REDROID_CPUS=0
EOF
    chmod 600 "$ENV_FILE"
    echo "[deploy] Created $ENV_FILE (DOMAIN=${EFF_DOMAIN}, ADMIN_USER=${ADMIN_USER}, ADMIN_PASS=${GEN_PASS})"
else
    if [[ -n "$DOMAIN" ]]; then
        sed -i "s|^DOMAIN=.*|DOMAIN=${DOMAIN}|" "$ENV_FILE"
        echo "[deploy] Updated DOMAIN=${DOMAIN} in $ENV_FILE"
    fi
    if ! grep -q '^INTERNAL_API_SECRET=' "$ENV_FILE"; then
        echo "INTERNAL_API_SECRET=$(openssl rand -hex 24)" >>"$ENV_FILE"
    fi
    if ! grep -q '^IDLE_HIBERNATE_SEC=' "$ENV_FILE"; then
        echo "IDLE_HIBERNATE_SEC=900" >>"$ENV_FILE"
    fi
    if ! grep -q '^REDROID_CPUS=' "$ENV_FILE"; then
        echo "REDROID_CPUS=0" >>"$ENV_FILE"
    fi
fi
ENV_EOF

echo "[deploy] Building and starting Caddy + Portal + TLS Gateway..."
ssh "$CLOUD_HOST" "cd $REMOTE_DIR && docker compose up -d --build && docker exec rp-caddy caddy reload --config /etc/caddy/Caddyfile >/dev/null 2>&1 || true"

echo "[deploy] Waiting for services & Let's Encrypt TLS certificate..."
sleep 6
ssh "$CLOUD_HOST" "docker ps --filter 'name=rp-' --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}' && echo '=== Gateway logs ===' && docker logs --tail 15 rp-gateway"
