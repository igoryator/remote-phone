#!/usr/bin/env bash
set -euo pipefail

# Provision an Ubuntu 24.04 ARM64 cloud host (e.g. Hetzner CAX21/CAX31) for multi-tenant
# Remote Phone (Redroid 14 + v4l2loopback camera pairs + Docker + TCP BBR + swap).
#
# Run as root on the target server:
#   CAMERA_PAIRS=6 SWAP_GB=4 bash setup_host.sh

CAMERA_PAIRS="${CAMERA_PAIRS:-4}"  # Ubuntu 24.04 v4l2loopback 0.12.7 supports up to 8 devices (4 pairs) statically
VIDEO_START="${VIDEO_START:-60}"   # Host uses video60..71 so privileged containers never collide on /dev/video50..51
SWAP_GB="${SWAP_GB:-12}"
KVER="$(uname -r)"

echo "[setup_host] Kernel: ${KVER} ($(uname -m))"
echo "[setup_host] Configuring ${CAMERA_PAIRS} camera pairs starting at /dev/video${VIDEO_START}"

export DEBIAN_FRONTEND=noninteractive

echo "[setup_host] Installing base packages, kernel modules, headers, and build tools..."
apt-get update -qq
apt-get install -y -qq \
    ca-certificates curl gnupg lsb-release jq zstd git make gcc \
    "linux-modules-extra-${KVER}" \
    "linux-headers-${KVER}" \
    dkms v4l-utils

# Install upstream v4l2loopback v0.15.3 via DKMS (Ubuntu 24.04's 0.12.7 rejects Android External Camera HAL DQBUF with EINVAL)
V4L2_VER="0.15.3"
V4L2_SRC="/usr/src/v4l2loopback-${V4L2_VER}"
if ! dkms status "v4l2loopback/${V4L2_VER}" 2>/dev/null | grep -q "installed"; then
    echo "[setup_host] Building v4l2loopback v${V4L2_VER} via DKMS..."
    apt-get remove -y -qq v4l2loopback-dkms 2>/dev/null || true
    modprobe -r v4l2loopback 2>/dev/null || true
    rm -rf "${V4L2_SRC}"
    git clone --depth 1 --branch "v${V4L2_VER}" https://github.com/v4l2loopback/v4l2loopback.git "${V4L2_SRC}"
    dkms remove -m v4l2loopback -v "${V4L2_VER}" --all 2>/dev/null || true
    dkms add -m v4l2loopback -v "${V4L2_VER}"
    dkms build -m v4l2loopback -v "${V4L2_VER}"
    dkms install -m v4l2loopback -v "${V4L2_VER}"
fi

# 1. Configure binder_linux (required for Redroid binderfs)
echo "[setup_host] Enabling binder_linux..."
cat <<'EOF' >/etc/modules-load.d/redroid.conf
binder_linux
EOF
cat <<'EOF' >/etc/modprobe.d/redroid-binder.conf
options binder_linux devices="binder,hwbinder,vndbinder"
EOF
modprobe binder_linux
grep -q binder /proc/filesystems || { echo "[setup_host] ERROR: binderfs missing in /proc/filesystems" >&2; exit 1; }

# 2. Configure multi-tenant v4l2loopback virtual cameras (2 per phone)
TOTAL_DEVS=$((CAMERA_PAIRS * 2))
VIDEO_NRS=""
LABELS=""
for ((i = 0; i < CAMERA_PAIRS; i++)); do
    BACK=$((VIDEO_START + i * 2))
    FRONT=$((BACK + 1))
    SLOT=$((i + 1))
    [[ -n "${VIDEO_NRS}" ]] && VIDEO_NRS+=","
    VIDEO_NRS+="${BACK},${FRONT}"
    [[ -n "${LABELS}" ]] && LABELS+=","
    LABELS+="RP${SLOT}_Rear,RP${SLOT}_Front"
done

echo "[setup_host] Configuring v4l2loopback: devices=${TOTAL_DEVS} video_nr=${VIDEO_NRS}"
cat <<EOF >/etc/modprobe.d/remote-phone-v4l2.conf
options v4l2loopback devices=${TOTAL_DEVS} video_nr=${VIDEO_NRS} card_label="${LABELS}" exclusive_caps=0 max_buffers=4
EOF
cat <<'EOF' >/etc/modules-load.d/remote-phone-v4l2.conf
v4l2loopback
EOF
cat <<EOF >/etc/udev/rules.d/99-remote-phone-v4l2.rules
SUBSYSTEM=="video4linux", KERNEL=="video[6-9][0-9]", MODE="0666"
EOF

modprobe -r v4l2loopback 2>/dev/null || true
modprobe v4l2loopback
udevadm control --reload-rules || true
for ((n = VIDEO_START; n < VIDEO_START + TOTAL_DEVS; n++)); do
    chmod 0666 "/dev/video${n}" 2>/dev/null || true
done

# 3. Install Docker CE + Compose plugin if missing
if ! command -v docker >/dev/null 2>&1; then
    echo "[setup_host] Installing Docker CE..."
    install -m 0755 -d /etc/apt/keyrings
    curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
    chmod a+r /etc/apt/keyrings/docker.asc
    echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "${VERSION_CODENAME}") stable" \
        >/etc/apt/sources.list.d/docker.list
    apt-get update -qq
    apt-get install -y -qq docker-ce docker-ce-cli containerd.io docker-compose-plugin
    systemctl enable --now docker
fi

# 4. Enable TCP BBR + fq for low-latency WAN video streaming
echo "[setup_host] Enabling TCP BBR + fq..."
modprobe tcp_bbr || true
cat <<'EOF' >/etc/sysctl.d/99-remote-phone.conf
net.core.default_qdisc = fq
net.ipv4.tcp_congestion_control = bbr
vm.swappiness = 20
EOF
sysctl --system >/dev/null

# 5. Create swapfile safety cushion if not already active
if [[ "${SWAP_GB}" -gt 0 ]] && ! swapon --show | grep -q '/swapfile'; then
    echo "[setup_host] Creating ${SWAP_GB}G swapfile..."
    fallocate -l "${SWAP_GB}G" /swapfile
    chmod 600 /swapfile
    mkswap /swapfile >/dev/null
    swapon /swapfile
    grep -q '^/swapfile ' /etc/fstab || echo '/swapfile none swap sw 0 0' >>/etc/fstab
fi

# 6. Configure Docker-safe atomic nftables firewall (allows only 22, 80, 443 TCP+UDP, 9443)
echo "[setup_host] Configuring nftables firewall (table inet rp_firewall)..."
ufw disable >/dev/null 2>&1 || true
echo "nft_ct" >/etc/modules-load.d/rp-firewall.conf
modprobe nft_ct
WAN_IF="$(ip -o -4 route show to default | awk '{print $5; exit}')"
WAN_IF="${WAN_IF:-eth0}"
cat >/etc/nftables-rp.conf <<NFT
#!/usr/sbin/nft -f
table inet rp_firewall
delete table inet rp_firewall

table inet rp_firewall {
    chain input {
        type filter hook input priority 0; policy drop;

        iifname "lo" accept
        ct state established,related accept
        ct state invalid drop

        iifname { "docker0", "br-*" } accept

        ip protocol icmp accept
        ip6 nexthdr icmpv6 accept

        udp sport 67 udp dport 68 accept

        tcp dport { 22, 80, 443, 9443 } accept
        udp dport 443 accept
    }

    chain forward {
        type filter hook forward priority -5; policy accept;

        iifname "${WAN_IF}" ct state established,related accept
        iifname "${WAN_IF}" tcp dport { 80, 443, 9443 } accept
        iifname "${WAN_IF}" udp dport 443 accept
        iifname "${WAN_IF}" drop
    }
}
NFT
chmod 600 /etc/nftables-rp.conf
nft -c -f /etc/nftables-rp.conf
nft -f /etc/nftables-rp.conf

cat >/etc/systemd/system/rp-firewall.service <<'UNIT'
[Unit]
Description=Remote Phone Cloud nftables Firewall
After=network-pre.target
Before=network.target

[Service]
Type=oneshot
RemainAfterExit=yes
ExecStartPre=/sbin/modprobe nft_ct
ExecStart=/usr/sbin/nft -f /etc/nftables-rp.conf
ExecReload=/usr/sbin/nft -f /etc/nftables-rp.conf
ExecStop=/usr/sbin/nft delete table inet rp_firewall

[Install]
WantedBy=multi-user.target
UNIT
systemctl daemon-reload
systemctl enable --now rp-firewall.service

# 7. Prepare workspace & Docker network
mkdir -p /opt/remote-phone
docker network inspect phone-net >/dev/null 2>&1 || docker network create phone-net >/dev/null

echo ""
echo "=== Provisioning Summary ==="
echo "Binderfs : $(grep binder /proc/filesystems | tr -s ' ')"
echo "TCP CC   : $(sysctl -n net.ipv4.tcp_congestion_control) (qdisc: $(sysctl -n net.core.default_qdisc))"
echo "Docker   : $(docker --version)"
echo "Memory   :"
free -h
echo "Cameras  :"
ls -la "/dev/video${VIDEO_START}" "/dev/video$((VIDEO_START + TOTAL_DEVS - 1))"
v4l2-ctl --list-devices | grep -A 1 "RP1_\|RP2_" || true
echo "[setup_host] Done!"
