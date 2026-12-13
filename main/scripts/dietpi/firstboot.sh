#!/bin/bash
# DietPi imports this hook from the firmware partition and runs it as root.
set -euo pipefail
export HOME=/root DEBIAN_FRONTEND=noninteractive
state=/var/lib/echovision-setup
boot=/boot/firmware
dest=/home/dietpi/EchoVision
branch='@BRANCH@'
install -d -m 0755 "$state"
[[ ! -e "$state/complete" ]] || exit 0
if [[ ${1:-} != --install ]]; then
    install -m 0700 "$0" "$state/setup.sh"
    cat > /etc/systemd/system/echovision-setup.service <<'UNIT'
[Unit]
Description=Complete EchoVision installation
After=network-online.target
Wants=network-online.target
ConditionPathExists=!/var/lib/echovision-setup/complete
StartLimitIntervalSec=3600
StartLimitBurst=4

[Service]
Type=oneshot
ExecStart=/bin/bash /var/lib/echovision-setup/setup.sh --install
TimeoutStartSec=45min
Restart=on-failure
RestartSec=120

[Install]
WantedBy=multi-user.target
UNIT
    systemctl daemon-reload
    systemctl enable echovision-setup.service
    # Let DietPi finish its normal first-run sequence even on a network error.
    systemctl start echovision-setup.service || echo "Check journalctl -u echovision-setup"
    exit 0
fi

cd "$state"
grep -aq 'Raspberry Pi Zero 2' /proc/device-tree/model || { echo "Wrong board"; exit 1; }
id dietpi >/dev/null
if ! command -v git >/dev/null; then
    apt-get update
    apt-get install -y --no-install-recommends git ca-certificates
fi
echo '@BUNDLE_SHA@  /boot/firmware/echo.bundle' | sha256sum -c -
# The firmware FAT mount may be root-only. Copy verified files to a readable staging area.
install -m 0644 "$boot/echo.bundle" "$state/echo.bundle"
if [[ ! -d source/.git ]]; then
    git clone -b "$branch" "$state/echo.bundle" source
fi
test "$(git -C source rev-parse HEAD)" = '@COMMIT@'
as_user() { runuser -u dietpi -- "$@"; }
if [[ ! -d "$dest/.git" ]]; then
    as_user git clone -b "$branch" "$state/echo.bundle" "$dest"
fi
as_user git -C "$dest" remote set-url origin https://github.com/maity-akinchan/EchoVision.git
as_user git -C "$dest" branch --set-upstream-to="origin/$branch" "$branch"
as_user mkdir -p "$dest/main/models"
if [[ -f "$boot/echo.tflite" ]]; then
    echo '@MODEL_SHA@  /boot/firmware/echo.tflite' | sha256sum -c -
    as_user tee "$dest/main/models/yolo11n_float16.tflite" < "$boot/echo.tflite" >/dev/null
fi
/boot/dietpi/func/dietpi-set_hardware bluetooth enable
bash source/main/scripts/install_pi_deps.sh --dietpi-first-boot
# ALSA plug converts the sample format and duplicates mono speech to both channels.
as_user tee /home/dietpi/.asoundrc >/dev/null <<'ALSA'
pcm.!default {
    type plug
    slave.pcm "hw:CARD=Headphones,DEV=0"
    slave.channels 2
    route_policy duplicate
}
ctl.!default {
    type hw
    card "Headphones"
}
ALSA
install -m 0755 source/main/scripts/dietpi/audio-check.sh /usr/local/bin/echovision-audio-check
systemctl enable --now bluetooth echovision
sleep 10
systemctl is-active --quiet echovision
touch "$state/complete"
echo "EchoVision installed at @COMMIT@. Test PWM after DietPi finishes rebooting."
