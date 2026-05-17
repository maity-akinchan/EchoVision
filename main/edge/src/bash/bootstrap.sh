#!/bin/bash
# EchoVision — bootstrap.sh
# Watchdog: starts main.lua; handles OTA apply; restarts on crash.
# This is the ONLY persistent process started by systemd (echovision.service).
#
# Exit codes from main.lua:
#   0   = normal stop
#   42  = OTA update requested — apply update, then restart
#   *   = crash — restart after delay
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EDGE_DIR="$(realpath "$SCRIPT_DIR/../..")"          # edge/
LUA_MAIN="$SCRIPT_DIR/../lua/main.lua"
CONFIG_DIR="$HOME/.config/echovision"
UPDATE_DIR="$CONFIG_DIR/pending_update"
BACKUP_DIR="$CONFIG_DIR/backup"

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') [bootstrap] $*"; }

# ── Rollback Health Check ─────────────────────────────────────────────────────
check_health_and_rollback() {
    if [ -f "$CONFIG_DIR/ota_verifying" ]; then
        log "Verifying OTA startup health..."
        # Wait a few seconds for services to crash if there's a fatal issue
        sleep 5
        if pgrep -f "inference.py" > /dev/null && pgrep -f "ble_server.py" > /dev/null; then
            log "OTA verified successfully"
            rm -f "$CONFIG_DIR/ota_verifying"
        else
            log "OTA health check failed! Rolling back..."
            rm -f "$CONFIG_DIR/ota_verifying"
            local bk=$(ls -t "$BACKUP_DIR"/backup_*.tar.gz 2>/dev/null | head -1)
            if [ -n "$bk" ]; then
                log "Applying rollback from $bk"
                tar -xzf "$bk" -C "$SCRIPT_DIR/.." 2>/dev/null || true
                log "Rollback complete. Restarting..."
                exec "$0" "$@"
            else
                log "No backup found for rollback!"
            fi
        fi
    fi
}
check_health_and_rollback

# ── OTA apply ─────────────────────────────────────────────────────────────────
apply_ota() {
    local bundle
    bundle=$(ls -t "$CONFIG_DIR"/ota_*.tar.gz 2>/dev/null | head -1)
    [ -z "$bundle" ] && { log "OTA: no bundle found"; return 1; }

    log "OTA: verifying bundle $bundle"
    # Signature check via openssl (public key embedded in repo)
    local pub_key="$EDGE_DIR/ota_public.pem"
    if [ -f "$pub_key" ]; then
        local manifest_sig
        manifest_sig=$(mktemp)
        local manifest_json
        manifest_json=$(mktemp)
        tar -xzf "$bundle" -O "update/manifest.json" > "$manifest_json" 2>/dev/null
        tar -xzf "$bundle" -O "update/manifest.sig"  > "$manifest_sig"  2>/dev/null
        if ! openssl dgst -sha256 -verify "$pub_key" -signature "$manifest_sig" "$manifest_json" &>/dev/null; then
            log "OTA: signature INVALID — aborting"
            rm -f "$manifest_sig" "$manifest_json" "$bundle"
            return 1
        fi
        rm -f "$manifest_sig" "$manifest_json"
        log "OTA: signature OK"
    else
        log "OTA: no public key found at $pub_key — skipping signature check"
    fi

    # Backup current src/python/ (never overwrite bootstrap.sh)
    mkdir -p "$BACKUP_DIR"
    local bk="$BACKUP_DIR/backup_$(date +%s).tar.gz"
    tar -czf "$bk" -C "$SCRIPT_DIR/.." python/ 2>/dev/null || true
    log "OTA: backup saved to $bk"

    # Extract and apply securely
    rm -rf "$UPDATE_DIR"; mkdir -p "$UPDATE_DIR"
    
    # Check for path traversal vulnerabilities
    if tar -tzf "$bundle" | grep -qE '^\/|\.\.'; then
        log "OTA: bundle contains absolute paths or parent directory traversal — aborting"
        return 1
    fi
    
    tar -xzf "$bundle" -C "$UPDATE_DIR" 2>/dev/null

    # Pre-install hook
    local pre="$UPDATE_DIR/update/scripts/pre_install.sh"
    [ -f "$pre" ] && bash "$pre"

    # Copy new Python files (never touch bootstrap.sh or main.lua)
    local files_dir="$UPDATE_DIR/update/files"
    if [ -d "$files_dir" ]; then
        for fn in "$files_dir"/*; do
            local base; base=$(basename "$fn")
            [[ "$base" == "bootstrap.sh" || "$base" == "main.lua" ]] && continue
            cp -f "$fn" "$SCRIPT_DIR/../python/$base"
            log "OTA: updated $base"
        done
    fi

    # Post-install hook
    local post="$UPDATE_DIR/update/scripts/post_install.sh"
    [ -f "$post" ] && bash "$post"

    rm -rf "$UPDATE_DIR" "$bundle"
    log "OTA: complete"
    return 0
}

# ── Main execution ────────────────────────────────────────────────────────────
mkdir -p "$CONFIG_DIR"
log "EchoVision bootstrap starting (edge dir: $EDGE_DIR)"

# ── Clean previous state ──────────────────────────────────────────────────────
log "Cleaning previous state..."
pkill -f "inference.py" || true
pkill -f "ble_server.py" || true
pkill -f "bt_manager.py" || true
pkill -f "speak.sh" || true
rm -rf /tmp/echovision
mkdir -p /tmp/echovision

# ── Create named pipes ────────────────────────────────────────────────────────
log "Creating named pipes..."
mkfifo /tmp/echovision/detections.pipe 2>/dev/null || true
mkfifo /tmp/echovision/commands.pipe 2>/dev/null || true
mkfifo /tmp/echovision/tts.pipe 2>/dev/null || true

# ── Define paths ──────────────────────────────────────────────────────────────
PY_DIR="$EDGE_DIR/src/python"
BASH_DIR="$EDGE_DIR/src/bash"
VENV_PY="$HOME/.venv/echovision/bin/python3"

# ── Start components ──────────────────────────────────────────────────────────
log "Starting components..."

# 1. BT Manager
$VENV_PY "$PY_DIR/bt_manager.py" &
BT_PID=$!
log "Started bt_manager.py (PID: $BT_PID)"

# 2. Speak daemon
bash "$BASH_DIR/speak.sh" /tmp/echovision/tts.pipe &
SPEAK_PID=$!
log "Started speak.sh (PID: $SPEAK_PID)"

# 3. Inference engine (requires libcamerify for camera access)
libcamerify $VENV_PY "$PY_DIR/inference.py" \
    --detections /tmp/echovision/detections.pipe \
    --commands /tmp/echovision/commands.pipe \
    --tts /tmp/echovision/tts.pipe \
    --config "$CONFIG_DIR" \
    --pairing /tmp/echovision/pairing.trigger &
INF_PID=$!
log "Started inference.py (PID: $INF_PID)"

# 4. BLE Server
$VENV_PY "$PY_DIR/ble_server.py" \
    --detections /tmp/echovision/detections.pipe \
    --commands /tmp/echovision/commands.pipe \
    --tts /tmp/echovision/tts.pipe \
    --config "$CONFIG_DIR" \
    --pairing /tmp/echovision/pairing.trigger &
BLE_PID=$!
log "Started ble_server.py (PID: $BLE_PID)"

# 5. P2P Bridge
$VENV_PY "$PY_DIR/p2p_bridge.py" &
P2P_PID=$!
log "Started p2p_bridge.py (PID: $P2P_PID)"

# ── OTA Signal Monitor ────────────────────────────────────────────────────────
(
    while true; do
        if [ -f "$CONFIG_DIR/ota_signal.json" ]; then
            log "OTA signal detected!"
            rm -f "$CONFIG_DIR/ota_signal.json"
            kill $BT_PID $SPEAK_PID $INF_PID $BLE_PID $P2P_PID 2>/dev/null || true
            exit 42
        fi
        sleep 5
    done
) &
OTA_PID=$!

cleanup() {
    log "Received shutdown signal — terminating all components"
    kill $BT_PID $SPEAK_PID $INF_PID $BLE_PID $P2P_PID $OTA_PID 2>/dev/null || true
    exit 0
}
trap cleanup SIGINT SIGTERM

log "All components started. Supervising processes..."

# Wait for the FIRST component to exit
set +e
wait -n $BT_PID $SPEAK_PID $INF_PID $BLE_PID $P2P_PID
EXIT_CODE=$?
set -e

# If we reach here, check if it was an OTA exit
if [ -f "$CONFIG_DIR/ota_signal.json" ] || [ $EXIT_CODE -eq 42 ]; then
    log "OTA requested — applying update"
    kill $BT_PID $SPEAK_PID $INF_PID $BLE_PID $P2P_PID $OTA_PID 2>/dev/null || true
    apply_ota || { log "OTA apply failed — continuing"; exit 1; }
    touch "$CONFIG_DIR/ota_verifying"
    log "Restarting after OTA for health check"
    sleep 2
    exec "$0" "$@" # Restart bootstrap
else
    log "A supervised process exited unexpectedly (code $EXIT_CODE). Triggering system restart..."
    kill $BT_PID $SPEAK_PID $INF_PID $BLE_PID $P2P_PID $OTA_PID 2>/dev/null || true
    exit 1
fi
