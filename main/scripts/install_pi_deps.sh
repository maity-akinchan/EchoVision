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
    qrencode libzbar0 \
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
echo "Generating pairing QR code…"
"$HOME/miniconda3/envs/echovision/bin/python" "${EDGE_DIR}/qr_pairing.py" &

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

sudo systemctl daemon-reload
sudo systemctl enable echovision-bt-agent.service echovision.service echovision-p2p.service
sudo systemctl disable bt-agent.service 2>/dev/null || true

echo ""
echo "=== Setup complete ==="
echo "Scan the QR code at: ~/echovision_pairing_qr.png"
echo "Or visit http://$(hostname -I | awk '{print $1}'):8080/echovision_pairing_qr.png"
echo ""
echo "Start services: sudo systemctl start echovision echovision-p2p echovision-bt-agent"
