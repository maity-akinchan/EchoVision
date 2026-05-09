#!/bin/bash
# EchoVision Pi Zero 2W — install_pi_deps.sh
# Run once on a fresh Raspberry Pi OS Lite (64-bit) install.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EDGE_DIR="$(realpath "${SCRIPT_DIR}/../edge/src")"
CONFIG_DIR="$HOME/.config/echovision"

echo "=== EchoVision Pi Setup ==="
mkdir -p "$CONFIG_DIR"

# ── 1. System packages ────────────────────────────────────────────────────────
sudo apt-get update -qq
sudo apt-get install -y --no-install-recommends \
    pipewire pipewire-audio-client-libraries wireplumber \
    bluez bluez-tools \
    python3-dbus python3-gi gir1.2-glib-2.0 \
    libdbus-1-dev libglib2.0-dev pkg-config \
    espeak-ng espeak-ng-data \
    git curl wget net-tools wpasupplicant \
    libzbar0 python3-pyzbar \
    libcamera-dev python3-picamera2 \
    openssl

# ── 2. Bluetooth A2DP class + PipeWire ducking ────────────────────────────────
echo "Configuring Bluetooth…"
sudo sed -i 's/^#Class = 0x000100/Class = 0x20041C/' /etc/bluetooth/main.conf

# PipeWire: give espeak-ng highest priority so it ducks A2DP streams
PIPEWIRE_CONF_DIR="$HOME/.config/pipewire/media-session.d"
mkdir -p "$PIPEWIRE_CONF_DIR"
cat > "$PIPEWIRE_CONF_DIR/alsa-monitor.conf" << 'EOF'
# EchoVision: TTS ducking over A2DP
monitor.alsa.rules = [
  { matches = [ { node.name = "~alsa_output.*" } ]
    actions = { update-props = {
        audio.allowed-rates = "48000"
        priority.session = 100
    }}
  }
  { matches = [ { application.name = "espeak-ng" } ]
    actions = { update-props = {
        priority.session = 9999
        node.latency = "64/48000"
    }}
  }
]
EOF

# ── 3. Miniconda ──────────────────────────────────────────────────────────────
if [ ! -d "$HOME/miniconda3" ]; then
    echo "Installing Miniconda…"
    wget -q https://repo.anaconda.com/miniconda/Miniconda3-latest-Linux-aarch64.sh -O /tmp/miniconda.sh
    bash /tmp/miniconda.sh -b -p "$HOME/miniconda3"
    rm /tmp/miniconda.sh
fi

# shellcheck source=/dev/null
source "$HOME/miniconda3/bin/activate"
conda env remove -n echovision -y 2>/dev/null || true
conda env create -f "${SCRIPT_DIR}/../edge/environment.yaml"
conda activate echovision

# ── 4. Download models ────────────────────────────────────────────────────────
bash "${SCRIPT_DIR}/download_models.sh"

# ── 5. Initial QR pairing ─────────────────────────────────────────────────────
# Pairing is triggered on first boot by echovision-pairing.service (see step 7).
# To re-pair via SSH at any time run:
#   sudo systemctl start echovision-pairing.service
# Or press the physical pairing button (GPIO pin 25) while the main service is running.

# ── 6. sudo rule for OTA apt installs ─────────────────────────────────────────
SUDOERS_LINE="$USER ALL=(ALL) NOPASSWD: /usr/bin/apt-get"
if ! sudo grep -qF "$SUDOERS_LINE" /etc/sudoers.d/echovision 2>/dev/null; then
    echo "$SUDOERS_LINE" | sudo tee /etc/sudoers.d/echovision > /dev/null
    sudo chmod 0440 /etc/sudoers.d/echovision
fi

# ── 7. systemd services ───────────────────────────────────────────────────────
PYTHON_BIN="$HOME/miniconda3/envs/echovision/bin/python"

sudo tee /etc/systemd/system/echovision-bt-agent.service > /dev/null << EOF
[Unit]
Description=EchoVision Custom BT Agent
After=bluetooth.service
PartOf=bluetooth.service

[Service]
Type=simple
User=$USER
ExecStart=${PYTHON_BIN} ${EDGE_DIR}/bt_agent.py
Restart=always
RestartSec=5

[Install]
WantedBy=bluetooth.target
EOF

sudo tee /etc/systemd/system/echovision.service > /dev/null << EOF
[Unit]
Description=EchoVision Edge Engine (Bootstrap)
After=network.target bluetooth.service

[Service]
Type=simple
User=$USER
WorkingDirectory=${EDGE_DIR}
ExecStart=${PYTHON_BIN} ${EDGE_DIR}/bootstrap.py
Restart=always
RestartSec=10
Environment=PYTHONUNBUFFERED=1

[Install]
WantedBy=multi-user.target
EOF

sudo tee /etc/systemd/system/echovision-p2p.service > /dev/null << EOF
[Unit]
Description=EchoVision P2P Bridge
After=network.target

[Service]
Type=simple
User=$USER
WorkingDirectory=${EDGE_DIR}
ExecStart=${PYTHON_BIN} ${EDGE_DIR}/p2p_bridge.py
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF

sudo tee /etc/systemd/system/echovision-pairing.service > /dev/null << EOF
[Unit]
Description=EchoVision QR Pairing (Pi scans phone QR)
After=echovision.service

[Service]
Type=oneshot
User=$USER
WorkingDirectory=${EDGE_DIR}
ExecStart=${PYTHON_BIN} ${EDGE_DIR}/qr_pairing.py
StandardOutput=journal
StandardError=journal
# Run automatically on first boot if not yet paired
ConditionPathExists=!${CONFIG_DIR}/device_secret.hex

[Install]
WantedBy=multi-user.target
EOF

sudo systemctl daemon-reload
sudo systemctl enable echovision-bt-agent.service echovision.service echovision-p2p.service echovision-pairing.service
sudo systemctl disable bt-agent.service 2>/dev/null || true

echo ""
echo "=== Setup complete ==="
echo ""
echo "PAIRING:"
echo "  First boot: echovision-pairing.service will auto-run and wait for QR scan."
echo "  Re-pair via SSH:     sudo systemctl start echovision-pairing.service"
echo "  Re-pair via button:  Press GPIO pin 25 while main service is running."
echo ""
echo "Start services: sudo systemctl start echovision echovision-p2p echovision-bt-agent"
