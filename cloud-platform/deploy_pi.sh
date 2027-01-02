#!/usr/bin/env bash
set -euo pipefail

# Deploy or update the full Remote Phone Cloud Platform (Caddy + Portal + Browser Player + TLS Gateway)
# on a local Raspberry Pi 5 using /mnt/storage/remote-phone and a DNS-01 Let's Encrypt certificate.
#
# Usage:
#   PI_HOST=igoryator@<PI_IP> DOMAIN=pi.example.com ./cloud-platform/deploy_pi.sh

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

PI_HOST="${PI_HOST:?Set PI_HOST=user@<PI_IP>}"
DOMAIN="${DOMAIN:?Set DOMAIN=pi.example.com}"
DATA_ROOT="${DATA_ROOT:-/mnt/storage/remote-phone}"
REMOTE_DIR="$DATA_ROOT/platform"
ADMIN_USER="${ADMIN_USER:-admin}"
ADMIN_PASS="${ADMIN_PASS:-}"

AGENT_JAR="$ROOT_DIR/device-agent/build/remote-phone-agent.jar"
X264_BIN="$ROOT_DIR/device-agent/build/remote-x264-enc"
APK_FILE="$ROOT_DIR/android-client/app/build/outputs/apk/release/app-release.apk"

if [[ ! -f "$AGENT_JAR" || ! -f "$X264_BIN" ]]; then
    echo "[deploy-pi] Building device-agent + native x264 encoder first..."
    "$ROOT_DIR/device-agent/build.sh"
fi

echo "[deploy-pi] Verifying DNS-01 TLS certificate exists on $PI_HOST..."
ssh "$PI_HOST" "docker run --rm -v '$DATA_ROOT/certs:/certs:ro' debian:bookworm-slim test -r '/certs/live/$DOMAIN/fullchain.pem' -a -r '/certs/live/$DOMAIN/privkey.pem'" || {
    echo "[deploy-pi] ERROR: Missing TLS cert at $DATA_ROOT/certs/live/$DOMAIN/{fullchain.pem,privkey.pem}"
    echo "Run certbot DNS-01 first on the Pi."
    exit 1
}

echo "[deploy-pi] Preparing directories on $PI_HOST..."
ssh "$PI_HOST" "mkdir -p $REMOTE_DIR/portal/static/player $REMOTE_DIR/gateway $DATA_ROOT/portal-data $DATA_ROOT/users $DATA_ROOT/downloads"

echo "[deploy-pi] Syncing platform files..."
scp -q "$SCRIPT_DIR/docker-compose.yml" "$SCRIPT_DIR/docker-compose.pi.yml" \
    "$SCRIPT_DIR/Caddyfile" "$SCRIPT_DIR/Caddyfile.local" "$SCRIPT_DIR/.env.example" \
    "$PI_HOST:$REMOTE_DIR/"
scp -q "$SCRIPT_DIR/portal/Dockerfile" "$SCRIPT_DIR/portal/requirements.txt" \
    "$SCRIPT_DIR/portal/db.py" "$SCRIPT_DIR/portal/docker_mgr.py" \
    "$SCRIPT_DIR/portal/app.py" "$SCRIPT_DIR/portal/admin_cli.py" \
    "$PI_HOST:$REMOTE_DIR/portal/"
scp -q "$SCRIPT_DIR/portal/static/index.html" "$PI_HOST:$REMOTE_DIR/portal/static/"
scp -q "$SCRIPT_DIR/portal/static/player/"* "$PI_HOST:$REMOTE_DIR/portal/static/player/"

scp -q "$SCRIPT_DIR/gateway/Dockerfile" "$SCRIPT_DIR/gateway/gateway.py" \
    "$ROOT_DIR/pi-server/v4l2_writer.py" "$ROOT_DIR/pi-server/placeholder_720p.jpg" \
    "$AGENT_JAR" "$X264_BIN" \
    "$PI_HOST:$REMOTE_DIR/gateway/"

if [[ -f "$APK_FILE" ]]; then
    echo "[deploy-pi] Uploading release APK ($(du -h "$APK_FILE" | cut -f1))..."
    scp -q "$APK_FILE" "$PI_HOST:$DATA_ROOT/downloads/remote-phone.apk"
fi

echo "[deploy-pi] Ensuring .env exists on $PI_HOST..."
ssh "$PI_HOST" "REMOTE_DIR='$REMOTE_DIR' DATA_ROOT='$DATA_ROOT' DOMAIN='$DOMAIN' ADMIN_USER='$ADMIN_USER' ADMIN_PASS='$ADMIN_PASS' bash -s" <<'ENV_EOF'
set -euo pipefail
ENV_FILE="$REMOTE_DIR/.env"
if [[ ! -f "$ENV_FILE" ]]; then
    GEN_PASS="${ADMIN_PASS:-$(openssl rand -base64 15 | tr -dc 'A-Za-z0-9' | head -c 16)}"
    GEN_SECRET="$(openssl rand -hex 24)"
    cat >"$ENV_FILE" <<EOF
DATA_ROOT=${DATA_ROOT}
DOMAIN=${DOMAIN}
STREAM_PORT=9443
MAX_SLOTS=3
VIDEO_START=50
IDLE_HIBERNATE_SEC=900
INTERNAL_API_SECRET=${GEN_SECRET}
ADMIN_USER=${ADMIN_USER}
ADMIN_PASS=${GEN_PASS}
REDROID_IMAGE=redroid:custom-cam
REDROID_GPU_MODE=host
REDROID_MEM_LIMIT=3g
REDROID_CPUS=0
EOF
    chmod 600 "$ENV_FILE"
    echo "[deploy-pi] Created $ENV_FILE (DOMAIN=${DOMAIN}, ADMIN_USER=${ADMIN_USER}, ADMIN_PASS=${GEN_PASS})"
else
    sed -i "s|^DOMAIN=.*|DOMAIN=${DOMAIN}|" "$ENV_FILE"
    grep -q '^DATA_ROOT=' "$ENV_FILE" || echo "DATA_ROOT=${DATA_ROOT}" >>"$ENV_FILE"
fi
ENV_EOF

echo "[deploy-pi] Building and starting Caddy + Portal + TLS Gateway on Pi..."
ssh "$PI_HOST" "docker network inspect phone-net >/dev/null 2>&1 || docker network create phone-net; cd $REMOTE_DIR && docker compose -f docker-compose.yml -f docker-compose.pi.yml up -d --build"

echo "[deploy-pi] Ensuring admin phone is deployed with preserved /data..."
sleep 4
ssh "$PI_HOST" "docker exec rp-portal python3 -c \"
import db, docker_mgr, os
uname = os.environ.get('ADMIN_USER', 'admin')
matches = [x for x in db.list_users() if x['username'] == uname]
if matches:
    u = matches[0]
    dev = db.get_device_for_user(u['id'])
    if not dev:
        dev = db.allocate_device_record(u['id'], u['username'], int(os.environ.get('MAX_SLOTS','3')), int(os.environ.get('VIDEO_START','50')))
    docker_mgr.deploy_device(u['username'], dev['container_name'], dev['video_back'], dev['video_front'])
    print('Admin device ready:', dev['container_name'], 'slot', dev['slot'], 'cams', dev['video_back'], dev['video_front'])
\""

echo "[deploy-pi] Checking running services..."
ssh "$PI_HOST" "docker ps --filter 'name=rp-' --format 'table {{.Names}}\t{{.Status}}\t{{.Ports}}' && echo '=== Gateway logs ===' && docker logs --tail 15 rp-gateway"
