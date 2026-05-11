#!/bin/bash
# EchoVision Pi — cleanup_pi.sh
# Full reset: stops and removes all services, venvs, tools, and caches.
# After running this, the Pi is back to a clean state — only the code remains.
# Run install_pi_deps.sh again to re-setup from scratch.
#
# Usage: bash cleanup_pi.sh
set -euo pipefail

echo ""
echo "╔══════════════════════════════════════════╗"
echo "║    EchoVision Pi — Full Reset Script     ║"
echo "╚══════════════════════════════════════════╝"
echo ""
echo "This will:"
echo "  • Stop and disable all EchoVision systemd services"
echo "  • Remove the Python venv (~/.venv/echovision)"
echo "  • Remove uv and Conda/Miniconda"
echo "  • Remove pip/uv caches and stale user packages"
echo "  • Remove heavy build tools installed during setup"
echo ""
echo "Your EchoVision SOURCE CODE and config files will NOT be touched."
echo ""
read -r -p "Continue? [y/N] " confirm
if [[ ! "$confirm" =~ ^[Yy]$ ]]; then
    echo "Aborted."
    exit 0
fi

# ── 1. Stop and disable all EchoVision systemd services ──────────────────────
echo ""
echo "[1/7] Stopping and removing systemd services…"
SERVICES=(
    echovision.service
    echovision-bt-agent.service
    echovision-p2p.service
    echovision-pairing.service
)

for svc in "${SERVICES[@]}"; do
    if systemctl list-unit-files "$svc" &>/dev/null; then
        sudo systemctl stop    "$svc" 2>/dev/null || true
        sudo systemctl disable "$svc" 2>/dev/null || true
        echo "  Stopped + disabled: $svc"
    else
        echo "  Not found: $svc (skipping)"
    fi
done

# Remove the unit files themselves
for svc in "${SERVICES[@]}"; do
    if [ -f "/etc/systemd/system/$svc" ]; then
        sudo rm -f "/etc/systemd/system/$svc"
        echo "  Removed: /etc/systemd/system/$svc"
    fi
done

sudo systemctl daemon-reload
echo "  systemd reloaded."

# ── 2. Remove Python venv ─────────────────────────────────────────────────────
echo ""
echo "[2/7] Removing Python venv…"
VENV_DIR="$HOME/.venv/echovision"
if [ -d "$VENV_DIR" ]; then
    rm -rf "$VENV_DIR"
    echo "  Removed: $VENV_DIR"
else
    echo "  Not found: $VENV_DIR (skipping)"
fi

# ── 3. Remove uv ─────────────────────────────────────────────────────────────
echo ""
echo "[3/7] Removing uv…"
UV_BIN=""
for candidate in "$HOME/.cargo/bin/uv" "$HOME/.local/bin/uv"; do
    if [ -f "$candidate" ]; then
        UV_BIN="$candidate"
        break
    fi
done

if [ -n "$UV_BIN" ]; then
    rm -f "$UV_BIN"
    echo "  Removed: $UV_BIN"
else
    echo "  uv binary not found (skipping)"
fi

# ── 4. Remove Conda / Miniconda ───────────────────────────────────────────────
echo ""
echo "[4/7] Removing Conda/Miniconda…"
if [ -d "$HOME/miniconda3" ]; then
    # Deactivate if currently in a conda env (ignore error if not in one)
    conda deactivate 2>/dev/null || true
    rm -rf "$HOME/miniconda3"
    echo "  Removed: ~/miniconda3"
else
    echo "  ~/miniconda3 not found (skipping)"
fi

# Remove conda init blocks from shell config files
for RC in "$HOME/.bashrc" "$HOME/.bash_profile" "$HOME/.profile" "$HOME/.zshrc"; do
    if [ -f "$RC" ] && grep -q "conda initialize" "$RC"; then
        python3 - "$RC" << 'PYEOF'
import sys
path = sys.argv[1]
with open(path) as f:
    content = f.read()
start = content.find("# >>> conda initialize >>>")
end   = content.find("# <<< conda initialize <<<")
if start != -1 and end != -1:
    end += len("# <<< conda initialize <<<") + 1
    content = content[:start] + content[end:]
    with open(path, "w") as f:
        f.write(content)
    print(f"  Cleaned conda init block from {path}")
PYEOF
    fi
done

# ── 5. Remove sudo rule and apt-installed build tools ────────────────────────
echo ""
echo "[5/7] Removing sudo rule and build tools…"
if [ -f /etc/sudoers.d/echovision ]; then
    sudo rm -f /etc/sudoers.d/echovision
    echo "  Removed: /etc/sudoers.d/echovision"
fi

BUILD_PKGS=(
    "gcc"
    "make"
    "libdbus-1-dev"
    "libglib2.0-dev"
    "pkg-config"
    "python3-dev"
    # Old installs that are no longer needed
    "net-tools"
    "wpasupplicant"
    "python3-pyzbar"
)
for pkg in "${BUILD_PKGS[@]}"; do
    if dpkg -l "$pkg" 2>/dev/null | grep -q "^ii"; then
        sudo apt-get remove -y "$pkg" 2>/dev/null && echo "  Removed apt: $pkg" || echo "  Could not remove: $pkg"
    fi
done
sudo apt-get autoremove -y -qq
sudo apt-get autoclean -qq
echo "  apt autoremove + autoclean done."

# ── 6. Clear caches ───────────────────────────────────────────────────────────
echo ""
echo "[6/7] Clearing caches…"
rm -rf "$HOME/.cache/pip"    && echo "  Cleared: ~/.cache/pip"
rm -rf "$HOME/.cache/uv"     && echo "  Cleared: ~/.cache/uv"
rm -rf "$HOME/.local/lib/python3."*"/site-packages" 2>/dev/null || true
echo "  Cleared: ~/.local/lib/python*/site-packages"

# ── 7. Reset swap to default ──────────────────────────────────────────────────
echo ""
echo "[7/7] Resetting swap…"
SWAP_FILE="/etc/dphys-swapfile"
if grep -q "CONF_SWAPSIZE=" "$SWAP_FILE" 2>/dev/null; then
    current_swap=$(grep "CONF_SWAPSIZE=" "$SWAP_FILE" | grep -o '[0-9]*')
    if [ "${current_swap:-0}" -gt 100 ]; then
        sudo dphys-swapfile swapoff
        sudo sed -i 's/CONF_SWAPSIZE=.*/CONF_SWAPSIZE=100/' "$SWAP_FILE"
        sudo dphys-swapfile setup
        sudo dphys-swapfile swapon
        echo "  Swap reset to 100 MB."
    else
        echo "  Swap already at default (skipping)."
    fi
fi

echo ""
echo "╔═══════════════════════════════════════════════╗"
echo "║   Full reset complete! ✓                      ║"
echo "╠═══════════════════════════════════════════════╣"
echo "║ The following were KEPT:                      ║"
echo "║   • EchoVision source code                    ║"
echo "║   • ~/.config/echovision/ (settings/secrets)  ║"
echo "║   • apt runtime packages (bluez, espeak-ng,   ║"
echo "║     libzbar0, libcamera-dev, pipewire, etc.)  ║"
echo "╠═══════════════════════════════════════════════╣"
echo "║ To re-setup, run:                             ║"
echo "║   bash scripts/install_pi_deps.sh             ║"
echo "╚═══════════════════════════════════════════════╝"
