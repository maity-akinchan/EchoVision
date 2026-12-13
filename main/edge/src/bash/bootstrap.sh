#!/bin/bash
# Keep all worker PIDs in the supervisor shell. systemd restarts failed services.
set -euo pipefail
BASH_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
EDGE_DIR="$(realpath "$BASH_DIR/../..")"
PY_DIR="$EDGE_DIR/src/python"
PY="$HOME/.venv/echovision/bin/python3"
CONFIG="$HOME/.config/echovision"
RUN=/tmp/echovision
umask 077
mkdir -p "$CONFIG"
exec 9>"$CONFIG/bootstrap.lock"
flock -n 9 || { echo "EchoVision already running"; exit 1; }
[[ ! -L "$RUN" ]] || exit 1
mkdir -p "$RUN"
[[ -O "$RUN" ]] || exit 1
chmod 700 "$RUN"
rm -f "$RUN"/*.signal "$RUN"/*.pipe "$RUN"/*.jpg "$RUN"/.sending "$RUN"/*.trigger
mkfifo "$RUN"/{detections,commands,tts}.pipe
args=(--detections "$RUN/detections.pipe" --commands "$RUN/commands.pipe"
      --tts "$RUN/tts.pipe" --config "$CONFIG" --pairing "$RUN/pairing.trigger")
core=()
engines=()
stop_workers() {
    if (( $# )); then
        kill "$@" 2>/dev/null || true
        for _ in {1..20}; do
            kill -0 "$@" 2>/dev/null || break
            sleep 0.1
        done
        kill -KILL "$@" 2>/dev/null || true
        wait "$@" 2>/dev/null || true
    fi
}
cleanup() {
    stop_workers "${engines[@]}" "${core[@]}"
    engines=()
    core=()
}
trap cleanup EXIT
trap 'exit 0' TERM INT
restart() {
    cleanup
    exec 9>&-
    exec bash "$BASH_DIR/bootstrap.sh"
}
status() {
    # A missing BLE reader must never block shutdown.
    timeout 1 bash -c 'echo "$1" > "$2"' _ \
        "{\"type\":\"engines_status\",\"running\":$1}" "$RUN/detections.pipe" || true
}
rollback() {
    tar -xzf "$CONFIG/backup.tar.gz" -C "$EDGE_DIR/src"
    rm -f "$CONFIG/ota_verifying"
}
update() {
    rm -f "$CONFIG/ota_signal.json"
    local bundles=("$CONFIG"/ota_*.tar.gz)
    [[ ${#bundles[@]} == 1 && -f ${bundles[0]} ]] || {
        echo "Expected exactly one OTA bundle"
        return
    }
    cleanup
    tar -czf "$CONFIG/backup.tar.gz" -C "$EDGE_DIR/src" python/
    touch "$CONFIG/ota_verifying"
    if "$PY" "$PY_DIR/ota.py" "${bundles[0]}" "$EDGE_DIR/ota_public.pem" "$PY_DIR"; then
        rm -f "${bundles[0]}"
    else
        rollback
    fi
    restart
}

bash "$BASH_DIR/speak.sh" "$RUN/tts.pipe" 9>&- &
core+=("$!")
"$PY" "$PY_DIR/bt_manager.py" 9>&- &
core+=("$!")
"$PY" "$PY_DIR/ble_server.py" "${args[@]}" 9>&- &
core+=("$!")
started=$SECONDS
while true; do
    for pid in "${core[@]}"; do
        if ! kill -0 "$pid" 2>/dev/null; then
            echo "Core worker $pid exited"
            if [[ -f "$CONFIG/ota_verifying" ]]; then
                cleanup
                rollback
                restart
            fi
            exit 1
        fi
    done
    if [[ -f "$CONFIG/ota_verifying" ]] && (( SECONDS - started >= 5 )); then
        rm -f "$CONFIG/ota_verifying"
    fi
    if [[ -f "$RUN/git_restart.signal" ]]; then restart; fi
    if [[ -f "$CONFIG/ota_signal.json" ]]; then update; fi
    for pid in "${engines[@]}"; do
        if ! kill -0 "$pid" 2>/dev/null; then
            echo "Engine worker $pid exited"
            touch "$RUN/inference_stop.signal"
        fi
    done
    if [[ -f "$RUN/inference_stop.signal" ]]; then
        rm -f "$RUN"/inference_{start,stop}.signal
        stop_workers "${engines[@]}"
        engines=()
        rm -f "$RUN"/*.jpg "$RUN"/.sending
        status false
    elif [[ -f "$RUN/inference_start.signal" ]]; then
        rm -f "$RUN/inference_start.signal"
        if (( ! ${#engines[@]} )); then
            libcamerify "$PY" "$PY_DIR/inference.py" "${args[@]}" 9>&- &
            engines+=("$!")
            "$PY" "$PY_DIR/p2p_bridge.py" 9>&- &
            engines+=("$!")
        fi
        status true
    fi
    sleep 0.5
done
