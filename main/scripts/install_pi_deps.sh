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
#   sudo systemctl enable echovision echovision-p2p echovision-pairing

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EDGE_DIR="$(realpath "$SCRIPT_DIR/../edge")"
SRC_DIR="$EDGE_DIR/src"
CONFIG_DIR="$HOME/.config/echovision"
VENV_DIR="$HOME/.venv/echovision"
LOG_FILE="/tmp/echovision_install.log"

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
if $IS_DIETPI; then
    if swapon --show 2>/dev/null | grep -q .; then
        ok "Swap active ($(free -m | awk '/Swap:/{print $2}') MB)"
    else
        warn "No swap detected — enable via: dietpi-config > Performance Options > Zram"
    fi
else
    SFILE="/etc/dphys-swapfile"
    if grep -q "CONF_SWAPSIZE=" "$SFILE" 2>/dev/null; then
        csw=$(grep "CONF_SWAPSIZE=" "$SFILE" | grep -o '[0-9]*')
        if [ "${csw:-0}" -lt 512 ]; then
            act "Bumping swap to 512 MB"
            sudo sed -i 's/CONF_SWAPSIZE=.*/CONF_SWAPSIZE=512/' "$SFILE"
            sudo dphys-swapfile setup; sudo dphys-swapfile swapon
        else ok "Swap ${csw} MB"; fi
    fi
fi

# ─────────────────────────────────────────────────────────────────────────────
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
chk "Camera"             libcamera-apps-lite libcamera-dev python3-picamera2 libzbar0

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

# Lua runtime + modules (coordinator + settings)
chk "Lua"                lua5.4 lua-cjson

# Network / misc tools
chk "Network tools"      iw wpasupplicant iproute2 jq openssl curl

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
if grep -q "pcm.!default" "$ASOUND" 2>/dev/null; then ok "~/.asoundrc present"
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
# Ensure uv is available
if ! command -v uv &>/dev/null; then
    act "Installing uv"
    curl -LsSf https://astral.sh/uv/install.sh | sh
fi
export PATH="$HOME/.cargo/bin:$HOME/.local/bin:$PATH"
ok "uv $(uv --version)"

# Packages to verify inside venv
VERIFY_PKGS=(ai_edge_litert cv2 bless bleak cryptography)

VENV_OK=true
[ ! -f "$VENV_DIR/bin/python3" ] && VENV_OK=false
if $VENV_OK; then
    for pkg in "${VERIFY_PKGS[@]}"; do
        "$VENV_DIR/bin/python3" -c "import $pkg" 2>/dev/null || { VENV_OK=false; break; }
    done
fi

if $VENV_OK; then
    # Also check pyzbar (may be in venv)
    "$VENV_DIR/bin/python3" -c "import pyzbar" 2>/dev/null || VENV_OK=false
fi

if $VENV_OK; then
    ok "Python venv healthy — all packages present"
else
    act "Creating/repairing venv at $VENV_DIR"

    # --system-site-packages: inherits apt packages (python3-lgpio, python3-gpiozero,
    # python3-picamera2, python3-pil, python3-dbus, python3-gi) — zero compilation.
    if [ ! -f "$VENV_DIR/bin/python3" ]; then
        uv venv "$VENV_DIR" --python python3 --system-site-packages
    fi

    echo ""
    echo "  Installing pip packages (all pre-built wheels or pure Python):"

    # ai-edge-litert (LiteRT): Google's successor to tflite-runtime. Has native Python 3.13 wheels.
    echo "  → ai-edge-litert (Google aarch64 wheel)"
    uv pip install --python "$VENV_DIR/bin/python3" \
        "ai-edge-litert"

    # OpenCV headless: manylinux aarch64 wheel — NO compilation
    echo "  → opencv-python-headless (manylinux aarch64 wheel)"
    uv pip install --python "$VENV_DIR/bin/python3" \
        "opencv-python-headless" "numpy<2"

    # BLE stack: pure Python — NO compilation
    echo "  → bleak + bless (pure Python BLE)"
    uv pip install --python "$VENV_DIR/bin/python3" \
        "bleak" \
        "bless"

    # GPIO + Security + Imaging
    echo "  → gpiozero, cryptography, Pillow"
    uv pip install --python "$VENV_DIR/bin/python3" \
        "gpiozero==2.0.1" \
        "cryptography" \
        "Pillow"

    # pyzbar: pure Python (ctypes → system libzbar0) — NO compilation
    echo "  → pyzbar (pure Python, uses system libzbar0)"
    uv pip install --python "$VENV_DIR/bin/python3" \
        "pyzbar"

    ok "pip packages installed — zero compilation used"
fi

# # ─────────────────────────────────────────────────────────────────────────────
# hdr "4/6  ML Models"
# # ─────────────────────────────────────────────────────────────────────────────
# MODELS_DIR="$EDGE_DIR/models"
# if find "$MODELS_DIR" -name "*.tflite" 2>/dev/null | grep -q .; then
#     ok "Models present ($(find "$MODELS_DIR" -name "*.tflite" | wc -l) .tflite file(s))"
# else
#     act "Downloading ML models"
#     bash "$SCRIPT_DIR/download_models.sh"
# fi

# ─────────────────────────────────────────────────────────────────────────────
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
#   sudo systemctl enable echovision echovision-p2p echovision-pairing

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
        sudo cp "$tmp" "$dest"
        RELOAD=true
    fi
    rm -f "$tmp"
}

write_unit "echovision.service" "[Unit]
Description=EchoVision Edge (Lua coordinator)
After=network-online.target bluetooth.service
Wants=network-online.target

[Service]
Type=simple
User=$USER
ExecStart=/bin/bash $BOOT_SH
Restart=on-failure
RestartSec=10
StandardOutput=journal
StandardError=journal

[Install]
WantedBy=multi-user.target"

write_unit "echovision-p2p.service" "[Unit]
Description=EchoVision P2P Bridge
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$USER
ExecStart=$VENV_PY $SRC_DIR/python/p2p_bridge.py
Restart=on-failure
RestartSec=5
StandardOutput=journal
StandardError=journal

[Install]
WantedBy=multi-user.target"

write_unit "echovision-pairing.service" "[Unit]
Description=EchoVision QR Pairing (one-shot)
After=echovision.service

[Service]
Type=oneshot
User=$USER
ExecStart=$VENV_PY $SRC_DIR/python/qr_pairing.py
StandardOutput=journal
StandardError=journal
ConditionPathExists=!$CONFIG_DIR/device_secret.hex

[Install]
WantedBy=multi-user.target"

$RELOAD && sudo systemctl daemon-reload && ok "systemd reloaded"

# Guard: disable any service accidentally enabled by older script versions
for svc in echovision echovision-p2p echovision-pairing echovision-bt-agent; do
    if systemctl is-enabled --quiet "$svc" 2>/dev/null; then
        warn "$svc was enabled — disabling (enable manually after testing)"
        sudo systemctl disable "$svc" 2>/dev/null || true
    fi
done

# Make all scripts executable
chmod +x "$SRC_DIR/bash/"*.sh "$SRC_DIR/lua/"*.lua 2>/dev/null || true

# Ensure user is in necessary groups for hardware access without sudo (fixes GPIO/camera permission denied)
act "Ensuring $USER is in hardware groups (gpio, video, render, i2c, bluetooth)"
for grp in gpio video render i2c bluetooth; do
    if getent group "$grp" >/dev/null 2>&1; then
        sudo usermod -a -G "$grp" "$USER" 2>/dev/null || true
    fi
done

echo ""
echo "╔══════════════════════════════════════════════════════════════════╗"
echo "║   EchoVision Setup Complete ✓  (zero compilation)              ║"
echo "╠══════════════════════════════════════════════════════════════════╣"
echo "║ Venv     : ~/.venv/echovision  (--system-site-packages)        ║"
echo "║ Log      : /tmp/echovision_install.log                         ║"
echo "╠══════════════════════════════════════════════════════════════════╣"
echo "║ Quick start (test before enabling at boot):                    ║"
echo "║   sudo systemctl start bluetooth                               ║"
echo "║   bash $SRC_DIR/bash/bootstrap.sh          ║"
echo "╠══════════════════════════════════════════════════════════════════╣"
echo "║ Enable at boot AFTER confirming headless WiFi works:           ║"
echo "║   sudo systemctl enable echovision echovision-p2p              ║"
echo "╠══════════════════════════════════════════════════════════════════╣"
echo "║ First-time pairing (via SSH):                                  ║"
echo "║   $VENV_PY $SRC_DIR/python/qr_pairing.py   ║"
echo "╚══════════════════════════════════════════════════════════════════╝"
