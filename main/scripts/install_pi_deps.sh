#!/bin/bash
# EchoVision Pi — install_pi_deps.sh
# Target  : DietPi (Bookworm 64-bit) on Pi Zero 2W, PWM audio (snd_bcm2835/ALSA)
# Approach: ZERO on-device compilation.
#             C extensions → apt pre-built .deb
#             Python pip   → pre-built aarch64 wheels or pure-Python only
# Re-run safely — acts as a health-check; prints [OK] / [INSTALL] per step.
#
# Services are WRITTEN but NOT ENABLED.
# Enable manually after confirming headless WiFi is stable:
#   sudo systemctl enable echovision echovision-pairing

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EDGE_DIR="$(realpath "$SCRIPT_DIR/../edge")"
SRC_DIR="$EDGE_DIR/src"
CONFIG_DIR="$HOME/.config/echovision"
VENV_DIR="$HOME/.venv/echovision"
LOG_FILE="$CONFIG_DIR/install.log"
if [[ ${1:-} == --check ]]; then exec bash "$SCRIPT_DIR/check_pi.sh"; fi
[[ $# == 0 ]] || { echo "Usage: bash $0 [--check]"; exit 2; }
[[ $EUID != 0 ]] || { echo "Run as the service user, without sudo. The installer calls sudo as needed."; exit 1; }
[[ $(uname -m) == aarch64 && -d /run/systemd/system ]] || {
    echo "Requires 64-bit ARM Linux with systemd. Use --check for diagnostics."
    exit 1
}
USER=$(id -un)
[[ "$SRC_DIR" =~ ^/[a-zA-Z0-9_./-]+$ && "$HOME" =~ ^/[a-zA-Z0-9_./-]+$ ]] || {
    echo "Use a checkout and home path without spaces or special characters"
    exit 1
}
sudo -v
export UV_CONCURRENT_DOWNLOADS=1 UV_CONCURRENT_INSTALLS=1 OPENBLAS_NUM_THREADS=1

GREEN='\033[0;32m'; YELLOW='\033[1;33m'; RED='\033[0;31m'; NC='\033[0m'
ok()     { echo -e "  ${GREEN}[OK]${NC}      $*"; }
act()    { echo -e "  ${YELLOW}[INSTALL]${NC} $*"; }
warn()   { echo -e "  ${RED}[WARN]${NC}    $*"; }
hdr()    { echo ""; echo "━━━ $* ━━━"; }

IS_DIETPI=false
[[ -f /boot/dietpi.txt || -f /boot/firmware/dietpi.txt ]] && IS_DIETPI=true

echo ""
echo "╔══════════════════════════════════════════════════╗"
echo "║   EchoVision Pi Setup — Zero-Compile Edition    ║"
echo "╚══════════════════════════════════════════════════╝"
echo ""
echo "  Edge : $EDGE_DIR"
echo "  Venv : $VENV_DIR"
$IS_DIETPI && echo "  Platform : DietPi" || echo "  Platform : Raspberry Pi OS"
echo ""

mkdir -p "$CONFIG_DIR"
exec > >(tee -a "$LOG_FILE") 2>&1

# ─────────────────────────────────────────────────────────────────────────────
hdr "0/6  Swap"
# ─────────────────────────────────────────────────────────────────────────────
if swapon --noheadings --show | grep . >/dev/null; then
    ok "Swap active"
else
    warn "No swap detected. Consider zram on a 512 MB board."
fi

hdr "1/6  System Packages (apt — zero compilation)"
# ─────────────────────────────────────────────────────────────────────────────
pkg_ok() { dpkg-query -W -f='${Status}' "$1" 2>/dev/null | grep -q "install ok installed"; }

need=()
chk() {
    local label="$1"; shift; local miss=()
    for p in "$@"; do pkg_ok "$p" || miss+=("$p"); done
    if [ ${#miss[@]} -eq 0 ]; then ok "$label"
    else act "$label — ${miss[*]}"; need+=("${miss[@]}"); fi
}

# Python runtime (no pip, no build tools needed)
chk "Python 3"           python3

# Camera (system python3-picamera2 avoids pip picamera2 build)
chk "Camera"             libcamera-v4l2 libcamera-tools python3-picamera2 libzbar0

# GPIO — pre-built .deb for lgpio C extension
chk "GPIO"               python3-lgpio

# DBus/GLib for future use (bt_agent dropped, kept for bless internals)
chk "DBus/GLib"          python3-dbus python3-gi gir1.2-glib-2.0

# pyzbar: NOT in Bookworm apt repos. Installed via pip (pure Python, ctypes → libzbar0).
# libzbar0 (the C library) IS in apt and is checked above.

# Audio: ALSA only (DietPi PWM = snd_bcm2835 + amixer/espeak)
chk "Audio (ALSA + TTS)" alsa-utils espeak-ng espeak-ng-data

# Bluetooth
chk "Bluetooth"          bluez bluez-tools


# Network / misc tools
chk "Network tools"      iw wpasupplicant iproute2 jq openssl curl util-linux coreutils git

if [ ${#need[@]} -gt 0 ]; then
    act "Running apt-get install"
    sudo apt-get update -qq
    sudo apt-get install -y --no-install-recommends "${need[@]}"
    ok "apt install complete"
else
    ok "All system packages present — skipping apt-get update"
fi


# ─────────────────────────────────────────────────────────────────────────────
hdr "2/6  Audio (ALSA / snd_bcm2835 PWM)"
# ─────────────────────────────────────────────────────────────────────────────
if lsmod | grep -q snd_bcm2835 2>/dev/null; then
    ok "snd_bcm2835 loaded"
else
    sudo modprobe snd_bcm2835 2>/dev/null || true
    lsmod | grep -q snd_bcm2835 \
        && ok "snd_bcm2835 loaded now" \
        || warn "snd_bcm2835 not loaded — enable PWM audio via dietpi-config > Sound Card"
fi

ASOUND="$HOME/.asoundrc"
if [[ -e "$ASOUND" ]]; then ok "~/.asoundrc present"
else
    act "Writing ~/.asoundrc (BCM PWM default output)"
    cat > "$ASOUND" << 'EOF'
pcm.!default { type hw; card 0 }
ctl.!default { type hw; card 0 }
EOF
fi

amixer -q sset PCM 50% 2>/dev/null && ok "ALSA PCM volume 50%" \
    || warn "amixer sset failed — verify audio card is active"

# ─────────────────────────────────────────────────────────────────────────────
hdr "3/6  Python venv (uv, pre-built wheels only)"
# ─────────────────────────────────────────────────────────────────────────────
export PATH="$HOME/.cargo/bin:$HOME/.local/bin:$PATH"
# Ensure uv is available
if ! command -v uv &>/dev/null; then
    act "Installing uv"
    curl -LsSf https://astral.sh/uv/install.sh | sh
fi
export PATH="$HOME/.cargo/bin:$HOME/.local/bin:$PATH"
ok "uv $(uv --version)"

if [[ ! -x "$VENV_DIR/bin/python3" ]]; then
    uv venv "$VENV_DIR" --python /usr/bin/python3 --system-site-packages
fi
uv pip install --python "$VENV_DIR/bin/python3" --only-binary :all: -r "$EDGE_DIR/requirements-pi.txt"
"$VENV_DIR/bin/python3" -c 'import cv2, gpiozero, pyzbar.pyzbar, cryptography; from ai_edge_litert.interpreter import Interpreter; from bless import BlessServer, GATTCharacteristicProperties, GATTAttributePermissions'
for tool in libcamerify bt-agent systemd-notify; do
    command -v "$tool" >/dev/null || { echo "Missing required tool: $tool"; exit 1; }
done

hdr "4/6  ML Models"
mkdir -p "$EDGE_DIR/../models"
if ! find "$EDGE_DIR/models" "$EDGE_DIR/../models" -name '*.tflite' -size +8c -print -quit 2>/dev/null | grep . >/dev/null; then
    warn "No weights detected. Supply main/models/yolo11n_float16.tflite before inference."
fi

hdr "5/6  Bluetooth"
# ─────────────────────────────────────────────────────────────────────────────
BT_CONF="/etc/bluetooth/main.conf"
if grep -q "^Class = 0x20041C" "$BT_CONF" 2>/dev/null; then
    ok "Bluetooth class set (0x20041C)"
else
    act "Setting Bluetooth class to 0x20041C"
    sudo sed -i 's/^#*\s*Class\s*=.*/Class = 0x20041C/' "$BT_CONF" 2>/dev/null || \
        echo "Class = 0x20041C" | sudo tee -a "$BT_CONF" >/dev/null
fi
systemctl is-active --quiet bluetooth 2>/dev/null \
    && ok "bluetooth.service running" \
    || warn "bluetooth.service not running — start with: sudo systemctl start bluetooth"

# Write D-Bus policy to allow non-root users to host the EchoVision BLE GATT server
DBUS_POLICY="/etc/dbus-1/system.d/echovision_ble.conf"
act "Writing D-Bus policy for EchoVision BLE"
cat << 'EOF' | sudo tee "$DBUS_POLICY" >/dev/null
<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-BUS Bus Configuration 1.0//EN"
 "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig>
  <policy group="bluetooth">
    <allow own="org.bluez.EchoVision"/>
    <allow send_destination="org.bluez.EchoVision"/>
  </policy>
  <policy context="default">
    <allow send_destination="org.bluez.EchoVision"/>
  </policy>
</busconfig>
EOF
sudo systemctl reload dbus 2>/dev/null || true
ok "D-Bus policy written and reloaded"

# ─────────────────────────────────────────────────────────────────────────────
hdr "6/6  systemd Services (written, NOT enabled)"
# ─────────────────────────────────────────────────────────────────────────────
# IMPORTANT: Services are NOT enabled here.
# DietPi headless: enabling services before confirming WiFi works can
# block the network from starting at boot, making the device unreachable.
# After testing, enable with:
#   sudo systemctl enable echovision echovision-pairing

VENV_PY="$VENV_DIR/bin/python3"
BOOT_SH="$SRC_DIR/bash/bootstrap.sh"
RELOAD=false

write_unit() {
    local unit="$1"
    local content="$2"
    local dest="/etc/systemd/system/$unit"
    local tmp; tmp=$(mktemp)
    printf '%s' "$content" > "$tmp"
    if [ -f "$dest" ] && diff -q "$dest" "$tmp" >/dev/null 2>&1; then
        ok "$unit (unchanged)"
    else
        act "$unit"
        sudo install -m 0644 "$tmp" "$dest"
        RELOAD=true
    fi
    rm -f "$tmp"
}

unit=$(sed -e "s|@USER@|$USER|g" -e "s|@BOOT@|$BOOT_SH|g" "$EDGE_DIR/echovision.service.in")
write_unit "echovision.service" "$unit"

write_unit "echovision-pairing.service" "[Unit]
Description=EchoVision QR Pairing (one-shot)
After=echovision.service
ConditionPathExists=!$CONFIG_DIR/device_secret.hex

[Service]
Type=oneshot
User=$USER
ExecStart=$VENV_PY $SRC_DIR/python/qr_pairing.py
StandardOutput=journal
StandardError=journal

[Install]
WantedBy=multi-user.target"


# Guard: disable and clean up any service accidentally enabled/created by older script versions
if [ -f "/etc/systemd/system/echovision-p2p.service" ]; then
    act "Cleaning up obsolete echovision-p2p.service"
    sudo systemctl stop echovision-p2p 2>/dev/null || true
    sudo systemctl disable echovision-p2p 2>/dev/null || true
    sudo rm -f "/etc/systemd/system/echovision-p2p.service"
    RELOAD=true
fi

if $RELOAD; then
    sudo systemctl daemon-reload
    ok "systemd reloaded"
fi

# Ensure user is in necessary groups for hardware access without sudo (fixes GPIO/camera permission denied)
act "Ensuring $USER is in hardware groups (gpio, video, render, i2c, bluetooth, audio)"
for grp in gpio video render i2c bluetooth audio; do
    if getent group "$grp" >/dev/null 2>&1; then
        sudo usermod -a -G "$grp" "$USER"
    fi
done

echo ""
echo "╔══════════════════════════════════════════════════════════════════╗"
echo "║   EchoVision Setup Complete ✓  (zero compilation)              ║"
echo "╠══════════════════════════════════════════════════════════════════╣"
echo "║ Venv     : ~/.venv/echovision  (--system-site-packages)        ║"
echo "║ Log      : ~/.config/echovision/install.log                         ║"
echo "╠══════════════════════════════════════════════════════════════════╣"
echo "║ Quick start (test before enabling at boot):                    ║"
echo "║   sudo systemctl start bluetooth                               ║"
echo "║   bash $SRC_DIR/bash/bootstrap.sh          ║"
echo "╠══════════════════════════════════════════════════════════════════╣"
echo "║ Enable at boot AFTER confirming headless WiFi works:           ║"
echo "║   sudo systemctl enable echovision                             ║"
echo "╠══════════════════════════════════════════════════════════════════╣"
echo "║ First-time pairing (via SSH):                                  ║"
echo "║   $VENV_PY $SRC_DIR/python/qr_pairing.py   ║"
echo "╚══════════════════════════════════════════════════════════════════╝"
