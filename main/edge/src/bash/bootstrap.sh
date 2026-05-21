#!/bin/bash
# EchoVision — bootstrap.sh
# Watchdog: starts the BLE stack immediately on boot; defers inference/p2p/speak
# until Android explicitly requests engine start via BLE 'start_engines' command.
#
# Boot sequence:
#   Phase 1 (always): bt_manager.py + ble_server.py  — BLE + pairing only
#   Phase 2 (on demand): speak.sh + inference.py + p2p_bridge.py — heavy ML stack
#
# Signal files (written by ble_server.py):
#   /tmp/echovision/inference_start.signal  → start the inference stack
#   /tmp/echovision/inference_stop.signal   → stop the inference stack (BLE stays up)
#
# Exit codes:
#   0   = normal stop
#   42  = OTA update requested — apply update, then restart
#   *   = crash — restart after delay
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EDGE_DIR="$(realpath "$SCRIPT_DIR/../..")"          # edge/
CONFIG_DIR="$HOME/.config/echovision"
UPDATE_DIR="$CONFIG_DIR/pending_update"
BACKUP_DIR="$CONFIG_DIR/backup"

log() { echo "$(date '+%Y-%m-%d %H:%M:%S') [bootstrap] $*"; }

# ── Rollback Health Check ─────────────────────────────────────────────────────
check_health_and_rollback() {
    if [ -f "$CONFIG_DIR/ota_verifying" ]; then
        log "Verifying OTA startup health..."
        sleep 5
        # Only check BLE server — inference is now optional (deferred)
        if pgrep -f "ble_server.py" > /dev/null; then
            log "OTA verified successfully"
            rm -f "$CONFIG_DIR/ota_verifying"
        else
            log "OTA health check failed! Rolling back..."
            rm -f "$CONFIG_DIR/ota_verifying"
            local bk
            bk=$(ls -t "$BACKUP_DIR"/backup_*.tar.gz 2>/dev/null | head -1)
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
    local pub_key="$EDGE_DIR/ota_public.pem"
    if [ -f "$pub_key" ]; then
        local manifest_sig manifest_json
        manifest_sig=$(mktemp)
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
        log "OTA: FATAL — ota_public.pem not found at $pub_key, refusing to apply unsigned bundle"
        log "OTA: Generate the key pair with scripts/generate_signing_key.sh and commit ota_public.pem to the repo"
        rm -f "$bundle"
        return 1
    fi

    mkdir -p "$BACKUP_DIR"
    local bk="$BACKUP_DIR/backup_$(date +%s).tar.gz"
    tar -czf "$bk" -C "$SCRIPT_DIR/.." python/ 2>/dev/null || true
    log "OTA: backup saved to $bk"

    rm -rf "$UPDATE_DIR"; mkdir -p "$UPDATE_DIR"
    if tar -tzf "$bundle" | grep -qE '^\/|\.\.'; then
        log "OTA: bundle contains absolute paths or parent directory traversal — aborting"
        return 1
    fi
    tar -xzf "$bundle" -C "$UPDATE_DIR" 2>/dev/null

    local pre="$UPDATE_DIR/update/scripts/pre_install.sh"
    [ -f "$pre" ] && bash "$pre"

    local files_dir="$UPDATE_DIR/update/files"
    if [ -d "$files_dir" ]; then
        for fn in "$files_dir"/*; do
            local base; base=$(basename "$fn")
            [[ "$base" == "bootstrap.sh" || "$base" == "main.lua" ]] && continue
            cp -f "$fn" "$SCRIPT_DIR/../python/$base"
            log "OTA: updated $base"
        done
    fi

    local post="$UPDATE_DIR/update/scripts/post_install.sh"
    [ -f "$post" ] && bash "$post"

    rm -rf "$UPDATE_DIR" "$bundle"
    log "OTA: complete"
    return 0
}

# ── Main execution ────────────────────────────────────────────────────────────
mkdir -p "$CONFIG_DIR"
log "EchoVision bootstrap starting (edge dir: $EDGE_DIR)"
log "MODE: BLE-only boot — inference stack deferred until 'start_engines' command"

# ── Clean previous state ──────────────────────────────────────────────────────
log "Cleaning previous state..."
pkill -f "inference.py"  || true
pkill -f "ble_server.py" || true
pkill -f "bt_manager.py" || true
pkill -f "p2p_bridge.py" || true
pkill -f "speak.sh"      || true
rm -rf /tmp/echovision
mkdir -p /tmp/echovision

# ── Create named pipes ────────────────────────────────────────────────────────
log "Creating named pipes..."
mkfifo /tmp/echovision/detections.pipe 2>/dev/null || true
mkfifo /tmp/echovision/commands.pipe   2>/dev/null || true
mkfifo /tmp/echovision/tts.pipe        2>/dev/null || true

# ── Define paths ──────────────────────────────────────────────────────────────
PY_DIR="$EDGE_DIR/src/python"
BASH_DIR="$EDGE_DIR/src/bash"
VENV_PY="$HOME/.venv/echovision/bin/python3"

# PIDs of optional inference stack (0 = not running)
SPEAK_PID=0
INF_PID=0
P2P_PID=0

# ── Helper: start inference stack ─────────────────────────────────────────────
start_inference_stack() {
    if [ "$INF_PID" -ne 0 ] && kill -0 "$INF_PID" 2>/dev/null; then
        log "Inference stack already running (INF_PID=$INF_PID) — ignoring start signal"
        return
    fi
    log "▶ Starting inference stack (requested via Android)..."

    libcamerify $VENV_PY "$PY_DIR/inference.py" \
        --detections /tmp/echovision/detections.pipe \
        --commands   /tmp/echovision/commands.pipe \
        --tts        /tmp/echovision/tts.pipe \
        --config     "$CONFIG_DIR" \
        --pairing    /tmp/echovision/pairing.trigger &
    INF_PID=$!
    log "  Started inference.py (PID: $INF_PID)"

    $VENV_PY "$PY_DIR/p2p_bridge.py" &
    P2P_PID=$!
    log "  Started p2p_bridge.py (PID: $P2P_PID)"

    # Notify Android engines are now running via the detections pipe
    printf '{"type":"engines_status","running":true}\n' \
        > /tmp/echovision/detections.pipe 2>/dev/null || true
    log "▶ Inference stack up (INF=$INF_PID, P2P=$P2P_PID, SPEAK=$SPEAK_PID)"
}

# ── Helper: stop inference stack ──────────────────────────────────────────────
stop_inference_stack() {
    log "■ Stopping inference stack..."
    [ "$INF_PID"   -ne 0 ] && { kill "$INF_PID"   2>/dev/null || true; }
    [ "$P2P_PID"   -ne 0 ] && { kill "$P2P_PID"   2>/dev/null || true; }
    INF_PID=0; P2P_PID=0
    printf '{"type":"engines_status","running":false}\n' \
        > /tmp/echovision/detections.pipe 2>/dev/null || true
    log "■ Inference stack stopped. BLE stack remains active."
}

# ── Phase 1: Start Core Services (BLE, Pairing, TTS) ─────────────────────────
log "Phase 1: Starting Core Services..."

bash "$BASH_DIR/speak.sh" /tmp/echovision/tts.pipe &
SPEAK_PID=$!
log "  Started speak.sh (PID: $SPEAK_PID)"

if [ ! -f "$CONFIG_DIR/device_secret.hex" ]; then
    echo "No device paired. Please run QR pairing." > /tmp/echovision/tts.pipe
fi

$VENV_PY "$PY_DIR/bt_manager.py" &
BT_PID=$!
log "  Started bt_manager.py (PID: $BT_PID)"

$VENV_PY "$PY_DIR/ble_server.py" \
    --detections /tmp/echovision/detections.pipe \
    --commands   /tmp/echovision/commands.pipe \
    --tts        /tmp/echovision/tts.pipe \
    --config     "$CONFIG_DIR" \
    --pairing    /tmp/echovision/pairing.trigger &
BLE_PID=$!
log "  Started ble_server.py (PID: $BLE_PID)"

log "Phase 1 complete. Pi is discoverable via BLE. Inference stack idle."
log "Send 'start_engines' from Android (Settings) or SSH: touch /tmp/echovision/inference_start.signal"

# ── Signal / OTA monitor loop ─────────────────────────────────────────────────
(
    while true; do
        if [ -f "/tmp/echovision/inference_start.signal" ]; then
            rm -f "/tmp/echovision/inference_start.signal"
            start_inference_stack
        fi

        if [ -f "/tmp/echovision/inference_stop.signal" ]; then
            rm -f "/tmp/echovision/inference_stop.signal"
            stop_inference_stack
        fi

        if [ -f "$CONFIG_DIR/ota_signal.json" ]; then
            log "OTA signal detected!"
            rm -f "$CONFIG_DIR/ota_signal.json"
            kill "$SPEAK_PID" "$BT_PID" "$BLE_PID" 2>/dev/null || true
            stop_inference_stack
            exit 42
        fi

        sleep 2\r\n\r\n        if [ -f \"/tmp/echovision/git_restart.signal\" ]; then\r\n            log \"Git restart signal detected — restarting all services\"\r\n            rm -f \"/tmp/echovision/git_restart.signal\"\r\n            kill \"$SPEAK_PID\" \"$BT_PID\" \"$BLE_PID\" 2>/dev/null || true\r\n            stop_inference_stack\r\n            sleep 2\r\n            exec \"$0\" \"$@\"\r\n        fi
    done
) &
MONITOR_PID=$!

# ── Cleanup trap ──────────────────────────────────────────────────────────────
cleanup() {
    log "Received shutdown signal — terminating all components"
    kill "$MONITOR_PID" 2>/dev/null || true
    stop_inference_stack
    kill "$SPEAK_PID" "$BT_PID" "$BLE_PID" 2>/dev/null || true
    exit 0
}
trap cleanup SIGINT SIGTERM

log "Supervising BLE stack (BLE=$BLE_PID, BT=$BT_PID)..."

# ── Wait for BLE stack (core services — must stay alive) ─────────────────────
set +e
wait -n "$BT_PID" "$BLE_PID"
EXIT_CODE=$?
set -e

if [ -f "$CONFIG_DIR/ota_signal.json" ] || [ "$EXIT_CODE" -eq 42 ]; then
    log "OTA requested — applying update"
    kill "$MONITOR_PID" "$SPEAK_PID" "$BT_PID" "$BLE_PID" 2>/dev/null || true
    stop_inference_stack
    apply_ota || { log "OTA apply failed — continuing"; exit 1; }
    touch "$CONFIG_DIR/ota_verifying"
    log "Restarting after OTA for health check"
    sleep 2
    exec "$0" "$@"
else
    log "A core BLE process exited unexpectedly (code $EXIT_CODE). Triggering restart..."
    kill "$MONITOR_PID" "$SPEAK_PID" "$BT_PID" "$BLE_PID" 2>/dev/null || true
    stop_inference_stack
    exit 1
fi
