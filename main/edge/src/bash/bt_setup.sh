#!/bin/bash
# EchoVision — bt_setup.sh
# Initialises Bluetooth via bluetoothctl: powers on, sets discoverable,
# registers a NoInputNoOutput agent (auto-accept link-layer pairing).
# Application-layer security is handled by the HMAC secret in ble_server.py.
# Run once at startup by main.lua.

set -euo pipefail

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') [bt_setup] $*"; }

# Wait for bluetoothd to be ready (up to 15s)
for i in $(seq 1 15); do
    bluetoothctl show 2>/dev/null | grep -q "Controller" && break
    log "Waiting for bluetoothd ($i/15)…"
    sleep 1
done

log "Configuring Bluetooth"

# Run a sequence of bluetoothctl commands
bluetoothctl <<'BT_EOF'
power on
discoverable yes
pairable yes
BT_EOF

# The bluetoothctl agent dies when the script exits, which causes pairing to be rejected!
# Instead, we run the persistent bt-agent (from bluez-tools) in the background.
pkill -f bt-agent 2>/dev/null || true
bt-agent -c NoInputNoOutput &

log "Bluetooth configured: powered on, discoverable, agent=NoInputNoOutput"

# Set friendly device name
bluetoothctl system-alias "EchoVision" 2>/dev/null || true

log "bt_setup done"
