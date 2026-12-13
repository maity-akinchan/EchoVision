#!/bin/bash
# Read-only deployment diagnostics. Avoid opening the camera while the service owns it.
set -uo pipefail
edge="$(realpath "$(dirname "${BASH_SOURCE[0]}")/../edge")"
py="$HOME/.venv/echovision/bin/python3"
errors=0
fail() { echo "[FAIL] $*" >&2; errors=1; }
warn() { echo "[WARN] $*"; }
echo "Architecture: $(uname -m), user: $(id -un)"
[[ $(uname -m) == aarch64 ]] || fail "Use a 64-bit Raspberry Pi OS or DietPi image"
[[ -d /run/systemd/system ]] || fail "systemd is not running"
grep -E '^(MemTotal|MemAvailable|SwapFree):' /proc/meminfo
df -h "$edge" /tmp
if command -v vcgencmd >/dev/null; then
    vcgencmd get_throttled || warn "Could not read power and thermal flags"
fi
for cmd in bluetoothctl bt-agent libcamerify espeak-ng jq flock systemd-notify git openssl; do
    command -v "$cmd" >/dev/null || fail "Missing $cmd"
done
if [[ -x "$py" ]]; then
    OPENBLAS_NUM_THREADS=1 "$py" - "$edge" <<'PY' || fail "Python environment or model check failed"
import json
from pathlib import Path
import sys
edge = Path(sys.argv[1])
sys.path.insert(0, str(edge / "src/python"))
import ble_server, cv2, gpiozero, numpy, pyzbar.pyzbar
from ai_edge_litert.interpreter import Interpreter
from settings_store import load
settings = Path.home() / ".config/echovision/settings.json"
if settings.exists() and not isinstance(json.loads(settings.read_text()), dict):
    sys.exit("Invalid settings.json")
name = load(settings, ble_server.DEFAULT)["inference_model"]
print("Python", sys.version.split()[0], "OpenCV", cv2.__version__, "model", name)
for directory in (edge.parent / "models", edge / "models", edge / "models" / name,
                  edge / "models" / f"{name}-tflite-float"):
    path = directory / f"{name}.tflite"
    if path.is_file():
        with path.open("rb") as handle:
            if handle.read(8)[4:] != b"TFL3":
                sys.exit(f"Invalid TFLite header: {path}")
        print("Model header OK:", path)
        break
else:
    sys.exit(f"Missing detector: {edge.parent}/models/{name}.tflite")
PY
else
    fail "Missing $py. Run install_pi_deps.sh as the service user"
fi
compgen -G '/dev/video*' >/dev/null || warn "No video devices detected. Check camera cable and overlay."
if [[ -d /run/systemd/system ]]; then
    systemctl is-active --quiet bluetooth || fail "Bluetooth service inactive"
    timeout 8 bluetoothctl show | grep -F 'Powered: yes' >/dev/null || warn "No powered Bluetooth controller"
    systemctl show echovision -p ActiveState -p Result -p NRestarts -p MemoryCurrent -p MemoryMax
    systemctl is-active --quiet echovision || warn "EchoVision service inactive"
    systemctl is-enabled --quiet echovision || warn "EchoVision not enabled at boot"
fi
exit "$errors"
