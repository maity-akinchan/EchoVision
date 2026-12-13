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
mkfifo "$RUN"/{detections,commands,tts,health}.pipe
export ECHOVISION_HEALTH_PIPE="$RUN/health.pipe"
exec 8<>"$ECHOVISION_HEALTH_PIPE"
export OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1 MALLOC_ARENA_MAX=2
[[ -x "$PY" ]] || { echo "Missing $PY. Run main/scripts/install_pi_deps.sh"; exit 1; }
args=(--detections "$RUN/detections.pipe" --commands "$RUN/commands.pipe"
      --tts "$RUN/tts.pipe" --config "$CONFIG" --pairing "$RUN/pairing.trigger")
core=()
engines=()
stop_workers() {
    if (( $# )); then
        kill -- "$@" 2>/dev/null || true
        for _ in {1..20}; do
            kill -0 -- "$@" 2>/dev/null || break
            sleep 0.1
        done
        if kill -KILL -- "$@" 2>/dev/null; then sleep 0.1; fi
        # Do not wait indefinitely on a process stuck in a kernel driver.
        for target in "$@"; do
            if kill -0 -- "$target" 2>/dev/null; then
                echo "Worker $target did not exit after SIGKILL" >&2
            fi
        done
    fi
}
cleanup() {
    if (( ${#engines[@]} )); then
        stop_workers "-${engines[0]}" "${engines[1]}" "${core[@]}"
    else
        stop_workers "${core[@]}"
    fi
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

bash "$BASH_DIR/speak.sh" "$RUN/tts.pipe" 8>&- 9>&- &
core+=("$!")
"$PY" "$PY_DIR/bt_manager.py" 8>&- 9>&- &
core+=("$!")
"$PY" "$PY_DIR/ble_server.py" "${args[@]}" 8>&- 9>&- &
core+=("$!")
started=$SECONDS
ble=$started
bt=$started
last_notify=-10
retries=0
retry_at=0
generation=0
engine_started=0
inference=0
bridge=0
fail_core() {
    echo "Core failure: $1" >&2
    if [[ -f "$CONFIG/ota_verifying" ]]; then
        cleanup
        rollback
        restart
    fi
    exit 1
}
stop_engines() {
    if (( ${#engines[@]} )); then stop_workers "-${engines[0]}" "${engines[1]}"; fi
    engines=()
    rm -f "$RUN"/*.jpg "$RUN"/.sending
    status false
}
start_engines() {
    retry_at=0
    engine_started=$SECONDS
    inference=$SECONDS
    bridge=$SECONDS
    generation=$((generation + 1))
    ECHOVISION_GENERATION=$generation setsid libcamerify "$PY" "$PY_DIR/inference.py" "${args[@]}" 8>&- 9>&- &
    engines+=("$!")
    "$PY" "$PY_DIR/p2p_bridge.py" 8>&- 9>&- &
    engines+=("$!")
    echo "Camera stack starting (PIDs ${engines[*]})"
}
while true; do
    if [[ -n "${WATCHDOG_USEC:-}" ]] && (( SECONDS - last_notify >= 10 )); then
        systemd-notify WATCHDOG=1 || echo "Could not notify systemd" >&2
        last_notify=$SECONDS
    fi
    for pid in "${core[@]}"; do
        if ! kill -0 "$pid" 2>/dev/null; then fail_core "worker $pid exited"; fi
    done
    if (( SECONDS - ble > 60 || SECONDS - bt > 60 )); then
        fail_core "Bluetooth worker stalled"
    fi
    if [[ -f "$CONFIG/ota_verifying" ]] && (( ble > started && bt > started )); then
        rm -f "$CONFIG/ota_verifying"
    fi
    if [[ -f "$RUN/git_restart.signal" ]]; then restart; fi
    if [[ -f "$CONFIG/ota_signal.json" ]]; then update; fi

    if [[ -f "$RUN/inference_stop.signal" ]]; then
        rm -f "$RUN"/inference_{start,stop}.signal
        retry_at=0
        retries=0
        stop_engines
    elif (( ${#engines[@]} )); then
        if [[ -f "$RUN/inference_start.signal" ]]; then
            rm -f "$RUN/inference_start.signal"
            if (( inference > engine_started )); then status true; fi
        fi
        if ! kill -0 "${engines[0]}" 2>/dev/null || ! kill -0 "${engines[1]}" 2>/dev/null ||
           (( SECONDS - inference > 60 || SECONDS - bridge > 120 )); then
            echo "Camera stack exited or stalled" >&2
            stop_engines
            if (( retries < 3 )); then
                delay=$((5 << retries))
                retry_at=$((SECONDS + delay))
                retries=$((retries + 1))
                echo "Camera retry $retries/3 in $delay seconds"
            else
                echo "Camera retries exhausted. BLE remains available for a manual start." >&2
            fi
        elif (( SECONDS - engine_started >= 300 )); then
            retries=0
        fi
    elif [[ -f "$RUN/inference_start.signal" ]]; then
        rm -f "$RUN/inference_start.signal"
        retries=0
        start_engines
    elif (( retry_at && SECONDS >= retry_at )); then
        start_engines
    fi

    # Ignore queued heartbeats from an earlier generation of the stack.
    if read -r -t 0.5 worker pid <&8; then
        case "$worker:$pid" in
            "bt:${core[1]}") bt=$SECONDS ;;
            "ble:${core[2]}") ble=$SECONDS ;;
            "bridge:${engines[1]:-}") bridge=$SECONDS ;;
            "inference:$generation")
                if (( ! ${#engines[@]} )); then continue; fi
                if (( inference == engine_started )); then status true; fi
                inference=$SECONDS ;;
        esac
    fi
done
