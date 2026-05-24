#!/bin/bash
set -euo pipefail

echo "======================================================"
echo " Installing BlueALSA for TWS Audio Mode"
echo "======================================================"

echo "Updating apt repositories..."
sudo apt-get update

echo "Installing bluez-alsa-utils..."
sudo apt-get install -y bluez-alsa-utils

# We manage these services dynamically from Python, so we disable them from starting automatically on boot
echo "Configuring systemd services for dynamic toggle..."
sudo systemctl disable bluealsa 2>/dev/null || true

# Create a service for bluealsa-aplay to route bluetooth audio to the speakers
cat << 'EOF' | sudo tee /etc/systemd/system/bluealsa-aplay.service
[Unit]
Description=BlueALSA aplay daemon
Requires=bluealsa.service
After=bluealsa.service

[Service]
Type=simple
User=root
# 00:00:00:00:00:00 means it will accept and play audio from ANY connected Bluetooth device
ExecStart=/usr/bin/bluealsa-aplay 00:00:00:00:00:00
Restart=on-failure
RestartSec=3

[Install]
WantedBy=multi-user.target
EOF

sudo systemctl daemon-reload
sudo systemctl disable bluealsa-aplay 2>/dev/null || true

echo "======================================================"
echo " Installation Complete!"
echo " The EchoVision python services will now be able to"
echo " dynamically start/stop these services when you toggle"
echo " the TWS setting from the Android app."
echo "======================================================"
