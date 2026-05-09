#!/bin/bash
# EchoVision — setup_p2p.sh
# Configures wpa_supplicant for Wi-Fi Direct (P2P) on the Pi.
set -euo pipefail

WPA_CONF="/etc/wpa_supplicant/wpa_supplicant-p2p.conf"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EDGE_DIR="$(realpath "${SCRIPT_DIR}/../edge/src")"
PYTHON_BIN="$HOME/miniconda3/envs/echovision/bin/python"

echo "Configuring Wi-Fi Direct (P2P)…"

# ── wpa_supplicant P2P configuration ─────────────────────────────────────────
sudo tee "$WPA_CONF" > /dev/null << 'EOF'
ctrl_interface=DIR=/var/run/wpa_supplicant GROUP=netdev
update_config=1
device_name=EchoVision-Pi
device_type=1-0050F204-1
p2p_go_intent=0
p2p_listen_reg_class=81
p2p_listen_channel=6
p2p_oper_reg_class=81
p2p_oper_channel=6
p2p_go_ht40=1
country=US
EOF

# ── systemd p2p_bridge service ────────────────────────────────────────────────
sudo tee /etc/systemd/system/echovision-p2p.service > /dev/null << EOF
[Unit]
Description=EchoVision P2P Image Bridge
After=network.target wpa_supplicant.service

[Service]
Type=simple
User=$USER
WorkingDirectory=${EDGE_DIR}
ExecStart=${PYTHON_BIN} ${EDGE_DIR}/p2p_bridge.py
Restart=always
RestartSec=5
Environment=PYTHONUNBUFFERED=1

[Install]
WantedBy=multi-user.target
EOF

# ── systemd bt_agent service ──────────────────────────────────────────────────
sudo tee /etc/systemd/system/echovision-bt-agent.service > /dev/null << EOF
[Unit]
Description=EchoVision Custom BT Agent (MAC allowlist)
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

sudo systemctl daemon-reload
sudo systemctl enable echovision-p2p.service echovision-bt-agent.service

echo "Wi-Fi Direct configured. Services enabled."
echo "Run: sudo systemctl start echovision-p2p echovision-bt-agent"
