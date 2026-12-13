#!/bin/bash
# This part always runs as the service account.
set -euo pipefail
EDGE_DIR=$1
VENV_DIR="$HOME/.venv/echovision"
export UV_CONCURRENT_DOWNLOADS=1 UV_CONCURRENT_INSTALLS=1 OPENBLAS_NUM_THREADS=1
act() { echo "$*"; }
ok() { echo "$*"; }
export PATH="$HOME/.cargo/bin:$HOME/.local/bin:$PATH"
# Ensure uv is available
if ! command -v uv &>/dev/null; then
    act "Installing uv"
    curl -LsSf https://astral.sh/uv/install.sh | sh
fi
ok "uv $(uv --version)"

if [[ ! -x "$VENV_DIR/bin/python3" ]]; then
    uv venv "$VENV_DIR" --python /usr/bin/python3 --system-site-packages
fi
uv pip install --python "$VENV_DIR/bin/python3" --only-binary :all: -r "$EDGE_DIR/requirements-pi.txt"
"$VENV_DIR/bin/python3" -c 'import cv2, gpiozero, pyzbar.pyzbar, cryptography; from ai_edge_litert.interpreter import Interpreter; from bless import BlessServer, GATTCharacteristicProperties, GATTAttributePermissions'
