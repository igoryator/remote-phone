#!/usr/bin/env bash
set -euo pipefail

# Run once on Raspberry Pi 5 (requires sudo) to install and persistently configure
# two v4l2loopback virtual cameras:
#   /dev/video50 = Remote Phone Rear Camera  (Android Camera 0, LENS_FACING_BACK)
#   /dev/video51 = Remote Phone Front Camera (Android Camera 1, LENS_FACING_FRONT)

sudo apt-get update -qq
sudo apt-get install -y v4l2loopback-dkms v4l-utils

cat << 'EOF' | sudo tee /etc/modprobe.d/remote-phone-v4l2.conf >/dev/null
options v4l2loopback devices=2 video_nr=50,51 card_label="RemotePhoneRear,RemotePhoneFront" exclusive_caps=0 max_buffers=4
EOF

echo "v4l2loopback" | sudo tee /etc/modules-load.d/remote-phone-v4l2.conf >/dev/null

cat << 'EOF' | sudo tee /etc/udev/rules.d/99-remote-phone-v4l2.rules >/dev/null
KERNEL=="video50", MODE="0666"
KERNEL=="video51", MODE="0666"
EOF

sudo modprobe -r v4l2loopback 2>/dev/null || true
sudo modprobe v4l2loopback
sudo udevadm control --reload-rules && sudo udevadm trigger /dev/video50 /dev/video51 || true
sudo chmod 0666 /dev/video50 /dev/video51

ls -la /dev/video50 /dev/video51
v4l2-ctl --list-devices | grep -A 3 RemotePhone || true
