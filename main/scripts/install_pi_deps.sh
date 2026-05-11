#!/bin/bash
# EchoVision Pi — install_pi_deps.sh
# Target: DietPi (Bookworm, 64-bit) on Pi Zero 2W with PWM audio (BCM/ALSA)
#
# Usage : bash install_pi_deps.sh
# Safe to re-run — acts as a health-check on subsequent runs.
#   • Each step prints [OK] if already satisfied or [INSTALLING/FIXING] if action is needed.
#   • Services are written to /etc/systemd/system/ but NOT enabled.
#     Enable manually once you have confirmed headless WiFi is stable:
#       sudo systemctl enable echovision-bt-agent echovision echovision-p2p echovision-pairing
#
# PWM Audio note:
#   DietPi uses ALSA + snd_bcm2835 by default (no PipeWire/PulseAudio).
#   Volume is controlled via `amixer` not `pactl`.
#   GPIO PWM pins 12/13/18/19 are reserved for audio — see main.py comments.

set -euo pipefail

# ── Paths ─────────────────────────────────────────────────────────────────────
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EDGE_DIR="$(realpath "${SCRIPT_DIR}/../edge/src")"
CONFIG_DIR="$HOME/.config/echovision"
VENV_DIR="$HOME/.venv/echovision"
LOG_FILE="/tmp/echovision_install.log"

# ── Colour helpers ────────────────────────────────────────────────────────────
GREEN='\033[0;32m'; YELLOW='\033[1;33m'; RED='\033[0;31m'; NC='\033[0m'
ok()      { echo -e "  ${GREEN}[OK]${NC}        $*"; }
action()  { echo -e "  ${YELLOW}[INSTALLING]${NC} $*"; }
warn()    { echo -e "  ${RED}[WARN]${NC}      $*"; }
header()  { echo ""; echo "━━━ $* ━━━"; }

# ── Detect DietPi ─────────────────────────────────────────────────────────────
IS_DIETPI=false
if [ -f /boot/dietpi.txt ] || [ -f /boot/firmware/dietpi.txt ] || [ -f /DietPi/dietpi.txt ]; then
    IS_DIETPI=true
fi

echo ""
echo "╔══════════════════════════════════════════════╗"
echo "║   EchoVision Pi Setup — Health Check Mode   ║"
echo "╚══════════════════════════════════════════════╝"
echo ""
echo "  Edge dir : $EDGE_DIR"
echo "  Venv     : $VENV_DIR"
echo "  Config   : $CONFIG_DIR"
$IS_DIETPI && echo "  Platform : DietPi (detected)" || echo "  Platform : Raspberry Pi OS"
echo "  Log      : $LOG_FILE"
echo ""

mkdir -p "$CONFIG_DIR"
exec > >(tee -a "$LOG_FILE") 2>&1

# ═══════════════════════════════════════════════════════════════════════════════
# STEP 0 — Swap / Memory
# DietPi uses zramswap by default, not dphys-swapfile.
# We only touch zram; never break DietPi's boot-time zram service.
# ═══════════════════════════════════════════════════════════════════════════════
header "0/7  Swap / Memory"

if $IS_DIETPI; then
    # DietPi: ensure zramswap is active (it is by default — just verify)
    if swapon --show | grep -q zram 2>/dev/null; then
        SWAP_MB=$(free -m | awk '/Swap:/{print $2}')
        ok "zram swap active (${SWAP_MB} MB)"
    else
        warn "No swap detected — enable via dietpi-config > Performance Options > Zram"
    fi
else
    # Raspberry Pi OS: bump dphys-swapfile to 1 GB for compilation
    SWAP_FILE="/etc/dphys-swapfile"
    if grep -q "CONF_SWAPSIZE=" "$SWAP_FILE" 2>/dev/null; then
        current_swap=$(grep "CONF_SWAPSIZE=" "$SWAP_FILE" | grep -o '[0-9]*')
        if [ "${current_swap:-0}" -lt 1024 ]; then
            action "Bumping dphys-swapfile to 1024 MB"
            sudo sed -i 's/CONF_SWAPSIZE=.*/CONF_SWAPSIZE=1024/' "$SWAP_FILE"
            sudo dphys-swapfile setup
            sudo dphys-swapfile swapon
        else
            ok "Swap already >= 1 GB (${current_swap} MB)"
        fi
    fi
fi

# ═══════════════════════════════════════════════════════════════════════════════
# STEP 1 — System packages (apt health-check)
# Groups: core python | camera | audio | bluetooth | build (pruned after pip)
# No GUI / display / X11 packages — headless only.
# ═══════════════════════════════════════════════════════════════════════════════
header "1/7  System Packages"

apt_need=()

check_pkg() {
    # Returns 0 (true) if package is installed, 1 if not.
    dpkg-query -W -f='${Status}' "$1" 2>/dev/null | grep -q "install ok installed"
}

install_if_missing() {
    local label="$1"; shift
    local missing=()
    for pkg in "$@"; do
        check_pkg "$pkg" || missing+=("$pkg")
    done
    if [ ${#missing[@]} -eq 0 ]; then
        ok "$label"
    else
        action "$label — missing: ${missing[*]}"
        apt_need+=("${missing[@]}")
    fi
}

# Core Python (runtime only — no full python3-pip since we use uv)
install_if_missing "Python 3 runtime" \
    python3 python3-dev

# Camera stack (libcamera + picamera2 Python bindings via apt — avoids
# heavy build on the Pi; pyzbar Python wrapper installed via pip)
install_if_missing "Camera stack" \
    libcamera-apps libcamera-dev python3-picamera2 libzbar0

# Audio — ALSA only (DietPi PWM audio = snd_bcm2835 + ALSA userspace tools)
# alsa-utils provides aplay, amixer, arecord.
# espeak-ng is the TTS engine. No PipeWire — not needed for PWM audio headless.
# pulseaudio-utils is NOT installed; main.py's pactl call is replaced by amixer.
install_if_missing "Audio (ALSA + TTS)" \
    alsa-utils espeak-ng espeak-ng-data

# Bluetooth — classic + BLE (bluez), DBus Python bindings for bt_agent.py
# python3-dbus and python3-gi are system packages (not pip) to avoid build pain.
install_if_missing "Bluetooth + DBus" \
    bluez bluez-tools \
    python3-dbus python3-gi gir1.2-glib-2.0

# Build tools — needed only during pip compilation; removed after (step 4b).
install_if_missing "Build tools (temp)" \
    gcc make libdbus-1-dev libglib2.0-dev pkg-config

# Network tools for P2P/WiFi Direct
install_if_missing "Network tools" \
    wpasupplicant iw

# Misc runtime tools
install_if_missing "Runtime misc" \
    git curl openssl

# Run apt install for anything missing
if [ ${#apt_need[@]} -gt 0 ]; then
    echo ""
    echo "  Running: apt-get install ${apt_need[*]}"
    sudo apt-get update -qq
    sudo apt-get install -y --no-install-recommends "${apt_need[@]}"
    ok "apt install done"
else
    ok "All system packages present — skipping apt-get update"
fi

# ═══════════════════════════════════════════════════════════════════════════════
# STEP 2 — Audio configuration (ALSA / PWM BCM)
# DietPi activates snd_bcm2835 via dietpi-config; we just verify & tweak.
# ═══════════════════════════════════════════════════════════════════════════════
header "2/7  Audio (ALSA PWM)"

# Verify the BCM audio kernel module is loaded
if lsmod | grep -q snd_bcm2835 2>/dev/null; then
    ok "snd_bcm2835 module loaded"
else
    warn "snd_bcm2835 not loaded — enable PWM audio via dietpi-config > Sound Card > bcm2835"
    # Attempt non-destructive load (may fail on some kernels, ignore)
    sudo modprobe snd_bcm2835 2>/dev/null || true
    lsmod | grep -q snd_bcm2835 && ok "snd_bcm2835 loaded now" || warn "Could not load snd_bcm2835 — run dietpi-config to enable it"
fi

# Ensure ALSA default card is set (write only if not already present)
ASOUND_CONF="$HOME/.asoundrc"
if grep -q "pcm.!default" "$ASOUND_CONF" 2>/dev/null; then
    ok "~/.asoundrc already configured"
else
    action "Writing ~/.asoundrc for BCM PWM default output"
    cat > "$ASOUND_CONF" << 'ALSA_EOF'
# EchoVision: default ALSA output to BCM2835 headphone (PWM)
pcm.!default {
    type hw
    card 0
}
ctl.!default {
    type hw
    card 0
}
ALSA_EOF
fi

# Set a sane default volume (50%) — idempotent, safe to re-run
amixer -q sset PCM 50% 2>/dev/null && ok "ALSA master volume set to 50%" || warn "amixer sset failed — check audio card"

# ═══════════════════════════════════════════════════════════════════════════════
# STEP 3 — Bluetooth configuration
# ═══════════════════════════════════════════════════════════════════════════════
header "3/7  Bluetooth"

BT_CONF="/etc/bluetooth/main.conf"

# Set device class to audio/handsfree (0x20041C) for A2DP sink advertising
if grep -q "^Class = 0x20041C" "$BT_CONF" 2>/dev/null; then
    ok "Bluetooth class already set (0x20041C)"
else
    action "Setting Bluetooth device class to 0x20041C (audio sink)"
    sudo sed -i 's/^#*Class\s*=.*/Class = 0x20041C/' "$BT_CONF" 2>/dev/null || \
        echo "" | sudo tee -a "$BT_CONF" > /dev/null && \
        echo "Class = 0x20041C" | sudo tee -a "$BT_CONF" > /dev/null
fi

# Ensure bluetoothd is running (not enabled for boot — user does that manually)
if systemctl is-active --quiet bluetooth 2>/dev/null; then
    ok "bluetooth.service is active"
else
    warn "bluetooth.service is not running — start with: sudo systemctl start bluetooth"
fi

# ═══════════════════════════════════════════════════════════════════════════════
# STEP 4 — uv + Python venv
# ═══════════════════════════════════════════════════════════════════════════════
header "4/7  Python venv (uv)"

# 4a. Install uv if missing
if command -v uv &>/dev/null; then
    ok "uv already installed ($(uv --version))"
else
    action "Installing uv"
    curl -LsSf https://astral.sh/uv/install.sh | sh
    export PATH="$HOME/.cargo/bin:$HOME/.local/bin:$PATH"
    ok "uv installed ($(uv --version))"
fi
# Always ensure uv is on PATH for this shell
export PATH="$HOME/.cargo/bin:$HOME/.local/bin:$PATH"

# 4b. Health-check: does the venv exist with required packages?
VENV_OK=true
if [ ! -f "$VENV_DIR/bin/python" ]; then
    VENV_OK=false
    action "Venv missing — creating $VENV_DIR"
fi

# List of pip packages we expect (names only, for quick check)
EXPECTED_PKGS=(
    numpy tflite_runtime cv2
    bleak bless
    gpiozero lgpio RPi
    picamera2 pyzbar
    cryptography PIL
    netifaces
)

if $VENV_OK; then
    for pkg in "${EXPECTED_PKGS[@]}"; do
        if ! "$VENV_DIR/bin/python" -c "import $pkg" 2>/dev/null; then
            warn "Package missing from venv: $pkg"
            VENV_OK=false
        fi
    done
fi

if $VENV_OK; then
    ok "Python venv healthy — all packages present"
else
    action "Building/repairing Python venv"

    # Recreate venv cleanly only if it does not exist; otherwise repair in-place
    if [ ! -f "$VENV_DIR/bin/python" ]; then
        uv venv "$VENV_DIR" --python python3
    fi

    # shellcheck source=/dev/null
    source "$VENV_DIR/bin/activate"

    echo "  → ML / CV"
    uv pip install \
        "numpy==1.26.4" \
        "tflite-runtime==2.14.0" \
        "opencv-python-headless==4.9.0.80"

    echo "  → Bluetooth BLE"
    # bleak pinned: bless 0.2.2 imports bleak internals removed in 0.21+
    uv pip install \
        "bleak==0.20.2" \
        "bless==0.2.2"

    echo "  → GPIO"
    uv pip install \
        "gpiozero==2.0.1" \
        "lgpio" \
        "RPi.GPIO==0.7.1"

    echo "  → Camera / QR"
    # picamera2 system binding used via apt (python3-picamera2); pip wrapper
    # adds any missing Python extras. pyzbar needs system libzbar0 (apt above).
    uv pip install \
        "picamera2" \
        "pyzbar"

    echo "  → Security + misc"
    uv pip install \
        "cryptography==42.0.5" \
        "Pillow==10.3.0"

    echo "  → Networking (P2P bridge)"
    # netifaces: used by p2p_bridge.py to discover the Wi-Fi Direct interface
    uv pip install "netifaces"

    ok "All pip packages installed"

    deactivate 2>/dev/null || true

    # 4c. Remove build tools now that compilation is done (keeps footprint small)
    BUILD_PKGS=(gcc make libdbus-1-dev libglib2.0-dev pkg-config python3-dev)
    REMOVABLE=()
    for pkg in "${BUILD_PKGS[@]}"; do
        check_pkg "$pkg" && REMOVABLE+=("$pkg")
    done
    if [ ${#REMOVABLE[@]} -gt 0 ]; then
        action "Removing build tools to shrink footprint: ${REMOVABLE[*]}"
        sudo apt-get remove -y --purge "${REMOVABLE[@]}" -qq
        sudo apt-get autoremove -y -qq
        ok "Build tools removed"
    fi
fi

# ═══════════════════════════════════════════════════════════════════════════════
# STEP 5 — ML models
# ═══════════════════════════════════════════════════════════════════════════════
header "5/7  ML Models"

MODELS_DIR="${SCRIPT_DIR}/../edge/models"
if [ -d "$MODELS_DIR" ] && find "$MODELS_DIR" -name "*.tflite" | grep -q .; then
    MODEL_COUNT=$(find "$MODELS_DIR" -name "*.tflite" | wc -l)
    ok "Models present ($MODEL_COUNT .tflite file(s))"
else
    action "Downloading ML models"
    bash "${SCRIPT_DIR}/download_models.sh"
fi

# ═══════════════════════════════════════════════════════════════════════════════
# STEP 6 — sudo rule (for OTA apt installs)
# ═══════════════════════════════════════════════════════════════════════════════
header "6/7  Sudo Rule"

SUDOERS_FILE="/etc/sudoers.d/echovision"
SUDOERS_LINE="$USER ALL=(ALL) NOPASSWD: /usr/bin/apt-get"
if sudo grep -qF "$SUDOERS_LINE" "$SUDOERS_FILE" 2>/dev/null; then
    ok "Sudoers rule already present"
else
    action "Writing sudoers rule for OTA apt installs"
    echo "$SUDOERS_LINE" | sudo tee "$SUDOERS_FILE" > /dev/null
    sudo chmod 0440 "$SUDOERS_FILE"
    ok "Sudoers rule written"
fi

# ═══════════════════════════════════════════════════════════════════════════════
# STEP 7 — systemd service files
# Services are WRITTEN but NOT ENABLED.
# Enabling services on DietPi headless can delay/block WiFi on boot.
# Enable manually after verifying network stability:
#   sudo systemctl enable echovision-bt-agent echovision echovision-p2p echovision-pairing
# ═══════════════════════════════════════════════════════════════════════════════
header "7/7  systemd Services (install only, not enabled)"

PYTHON_BIN="$VENV_DIR/bin/python"
RELOAD_NEEDED=false

write_service_if_changed() {
    local unit="$1"
    local content="$2"
    local dest="/etc/systemd/system/${unit}"
    local tmpfile
    tmpfile=$(mktemp)
    echo "$content" > "$tmpfile"
    if [ -f "$dest" ] && diff -q "$dest" "$tmpfile" > /dev/null 2>&1; then
        ok "$unit (unchanged)"
        rm -f "$tmpfile"
    else
        action "$unit (writing)"
        sudo cp "$tmpfile" "$dest"
        rm -f "$tmpfile"
        RELOAD_NEEDED=true
    fi
}

# ── echovision-bt-agent.service ───────────────────────────────────────────────
write_service_if_changed "echovision-bt-agent.service" \
"[Unit]
Description=EchoVision Custom BT Agent
After=bluetooth.service
PartOf=bluetooth.service

[Service]
Type=simple
User=$USER
ExecStart=${PYTHON_BIN} ${EDGE_DIR}/bt_agent.py
Restart=on-failure
RestartSec=5
StandardOutput=journal
StandardError=journal

[Install]
WantedBy=bluetooth.target"

# ── echovision.service ────────────────────────────────────────────────────────
write_service_if_changed "echovision.service" \
"[Unit]
Description=EchoVision Edge Engine
After=network-online.target bluetooth.service
Wants=network-online.target

[Service]
Type=simple
User=$USER
WorkingDirectory=${EDGE_DIR}
ExecStart=${PYTHON_BIN} ${EDGE_DIR}/bootstrap.py
Restart=on-failure
RestartSec=10
Environment=PYTHONUNBUFFERED=1
StandardOutput=journal
StandardError=journal

[Install]
WantedBy=multi-user.target"

# ── echovision-p2p.service ────────────────────────────────────────────────────
write_service_if_changed "echovision-p2p.service" \
"[Unit]
Description=EchoVision P2P Bridge
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$USER
WorkingDirectory=${EDGE_DIR}
ExecStart=${PYTHON_BIN} ${EDGE_DIR}/p2p_bridge.py
Restart=on-failure
RestartSec=5
StandardOutput=journal
StandardError=journal

[Install]
WantedBy=multi-user.target"

# ── echovision-pairing.service ────────────────────────────────────────────────
write_service_if_changed "echovision-pairing.service" \
"[Unit]
Description=EchoVision QR Pairing (one-shot, runs once until paired)
After=echovision.service

[Service]
Type=oneshot
User=$USER
WorkingDirectory=${EDGE_DIR}
ExecStart=${PYTHON_BIN} ${EDGE_DIR}/qr_pairing.py
StandardOutput=journal
StandardError=journal
ConditionPathExists=!${CONFIG_DIR}/device_secret.hex

[Install]
WantedBy=multi-user.target"

if $RELOAD_NEEDED; then
    sudo systemctl daemon-reload
    ok "systemd daemon reloaded"
fi

# Explicitly ensure NO service is auto-enabled (guard against re-runs
# where they might have been partially enabled by a previous version of this script).
for svc in echovision-bt-agent echovision echovision-p2p echovision-pairing; do
    if systemctl is-enabled --quiet "$svc" 2>/dev/null; then
        warn "$svc was enabled — disabling (you must enable manually)"
        sudo systemctl disable "$svc" 2>/dev/null || true
    fi
done

# ═══════════════════════════════════════════════════════════════════════════════
# Summary
# ═══════════════════════════════════════════════════════════════════════════════
echo ""
echo "╔══════════════════════════════════════════════════════════════╗"
echo "║   EchoVision Setup Complete ✓                               ║"
echo "╠══════════════════════════════════════════════════════════════╣"
echo "║ Venv   : ~/.venv/echovision                                 ║"
echo "║ Config : ~/.config/echovision/                              ║"
echo "║ Log    : /tmp/echovision_install.log                        ║"
echo "╠══════════════════════════════════════════════════════════════╣"
echo "║ SERVICES (not yet enabled):                                 ║"
echo "║   echovision-bt-agent  — Bluetooth pairing agent            ║"
echo "║   echovision           — Main inference + BLE engine        ║"
echo "║   echovision-p2p       — Wi-Fi Direct image bridge          ║"
echo "║   echovision-pairing   — One-shot QR pairing (first boot)   ║"
echo "╠══════════════════════════════════════════════════════════════╣"
echo "║ To start manually (without enabling at boot):               ║"
echo "║   sudo systemctl start echovision-bt-agent echovision       ║"
echo "╠══════════════════════════════════════════════════════════════╣"
echo "║ To enable at boot AFTER confirming WiFi works headless:     ║"
echo "║   sudo systemctl enable echovision-bt-agent echovision      ║"
echo "║   sudo systemctl enable echovision-p2p echovision-pairing   ║"
echo "╠══════════════════════════════════════════════════════════════╣"
echo "║ First-time pairing (SSH):                                   ║"
echo "║   source ~/.venv/echovision/bin/activate                    ║"
echo "║   python qr_pairing.py          # scan Android QR           ║"
echo "║   python qr_pairing.py --key X  # manual key entry          ║"
echo "╚══════════════════════════════════════════════════════════════╝"
