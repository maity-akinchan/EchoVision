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

    # Extract and apply
    rm -rf "$UPDATE_DIR"; mkdir -p "$UPDATE_DIR"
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

# ── Main watchdog loop ────────────────────────────────────────────────────────
mkdir -p "$CONFIG_DIR"
log "EchoVision bootstrap starting (edge dir: $EDGE_DIR)"

cleanup() {
    log "Received shutdown signal — terminating coordinator"
    kill "$LUA_PID" 2>/dev/null || true
    # Kill any background children (inference, ble, speak) that Lua spawned
    for pid_file in /tmp/echovision/*.pid; do
        [ -f "$pid_file" ] && kill "$(cat "$pid_file")" 2>/dev/null || true
    done
    exit 0
}
trap cleanup SIGINT SIGTERM

while true; do
    lua5.4 "$LUA_MAIN" &
    LUA_PID=$!
    
    # Wait for Lua to finish. If a signal arrives, wait is interrupted and trap runs.
    wait "$LUA_PID" || true
    # wait does not return the exit code if interrupted, but we can get it by wait again or from the variable if it exited naturally
    # Actually, we can just get the exit code from a non-interrupted wait:
    wait "$LUA_PID" 2>/dev/null
    EXIT_CODE=$?

    if [ "$EXIT_CODE" -eq 42 ]; then
        log "OTA requested — applying update"
        apply_ota || log "OTA apply failed — continuing with current version"
        log "Restarting after OTA"
        sleep 2
    elif [ "$EXIT_CODE" -eq 0 ]; then
        log "Clean exit — stopping"
        break
    else
        log "main.lua crashed (exit $EXIT_CODE) — restarting in 5s"
        sleep 5 & wait $!
    fi
done
