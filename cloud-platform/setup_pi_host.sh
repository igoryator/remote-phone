#!/usr/bin/env bash
set -euo pipefail

# One-time Raspberry Pi 5 host preparation for multi-user Remote Phone platform:
#  1. Stops legacy single-phone containers (redroid-1, remote-phone-server) without deleting data.
#  2. Expands v4l2loopback from 2 to 6 virtual cameras (/dev/video50..55 = 3 phone slots).
#  3. Moves existing /mnt/storage/cloud-phone/instance-1/data to /mnt/storage/remote-phone/users/admin/data
#     (leaving a symlink at the old path so nothing is lost).
#
# Run interactively on the Pi:
#   ssh -t <user>@<pi-ip> /mnt/storage/remote-phone/setup_pi_host.sh

DATA_ROOT="${DATA_ROOT:-/mnt/storage/remote-phone}"
LEGACY_DATA="${LEGACY_DATA:-/mnt/storage/cloud-phone/instance-1/data}"
OWNER_USER="${SUDO_USER:-$(id -un)}"

echo "[pi-setup] Stopping legacy single-phone containers (data will be preserved)..."
for c in redroid-1 remote-phone-server; do
    if docker ps -q -f "name=^/${c}$" | grep -q .; then
        docker stop "$c"
    fi
done

echo "[pi-setup] Updating v4l2loopback to 6 virtual cameras (/dev/video50..55 = 3 phone slots)..."
sudo tee /etc/modprobe.d/remote-phone-v4l2.conf >/dev/null <<'EOF'
options v4l2loopback devices=6 video_nr=50,51,52,53,54,55 card_label="RemotePhoneRear0,RemotePhoneFront0,RemotePhoneRear1,RemotePhoneFront1,RemotePhoneRear2,RemotePhoneFront2" exclusive_caps=0 max_buffers=4
EOF

sudo tee /etc/udev/rules.d/99-remote-phone-v4l2.rules >/dev/null <<'EOF'
KERNEL=="video5[0-5]", MODE="0666"
EOF

if lsmod | grep -q '^v4l2loopback'; then
    sudo modprobe -r v4l2loopback
fi
sudo modprobe v4l2loopback
sudo chmod 666 /dev/video50 /dev/video51 /dev/video52 /dev/video53 /dev/video54 /dev/video55
ls -la /dev/video5[0-5]

echo "[pi-setup] Preparing $DATA_ROOT directories..."
mkdir -p "$DATA_ROOT/platform/portal/static/player" \
         "$DATA_ROOT/platform/gateway" \
         "$DATA_ROOT/portal-data" \
         "$DATA_ROOT/users/admin" \
         "$DATA_ROOT/downloads" \
         "$DATA_ROOT/certs"

if [[ -d "$LEGACY_DATA" && ! -L "$LEGACY_DATA" && ! -e "$DATA_ROOT/users/admin/data" ]]; then
    echo "[pi-setup] Preserving existing redroid-1 Android /data as admin phone data..."
    mv "$LEGACY_DATA" "$DATA_ROOT/users/admin/data"
    ln -s "$DATA_ROOT/users/admin/data" "$LEGACY_DATA"
    echo "[pi-setup] Moved $LEGACY_DATA -> $DATA_ROOT/users/admin/data (symlink kept at old path)"
elif [[ -d "$DATA_ROOT/users/admin/data" ]]; then
    echo "[pi-setup] Admin phone data already present at $DATA_ROOT/users/admin/data"
fi

echo "[pi-setup] Ensuring Docker network 'phone-net' exists..."
docker network inspect phone-net >/dev/null 2>&1 || docker network create phone-net

echo "[pi-setup] Done! Virtual cameras and admin phone data are ready."
