"""Send queued JPEGs over plain TCP on a trusted network."""
from health import pulse
import json
import logging
import os
import socket
import struct
import time

import frames

logging.basicConfig(level=logging.INFO, format="%(asctime)s [p2p_bridge] %(message)s")
log = logging.getLogger("p2p_bridge")

CONFIG_DIR     = os.path.expanduser("~/.config/echovision")


PORT           = 8988
CONNECT_RETRIES = 3
def load_settings() -> dict:
    settings_file = os.path.join(CONFIG_DIR, "settings.json")
    try:
        with open(settings_file) as f:
            settings = json.load(f)
            return settings if isinstance(settings, dict) else {}
    except Exception:
        return {}



# ── Interface discovery via /proc (replaces netifaces) ────────────────────────

def _proc_net_dev_ifaces():
    """Return list of interface names from /proc/net/dev."""
    try:
        with open("/proc/net/dev") as f:
            lines = f.readlines()[2:]  # skip 2 header lines
        return [l.split(":")[0].strip() for l in lines if ":" in l]
    except Exception:
        return []


def get_p2p_iface() -> str | None:
    for iface in _proc_net_dev_ifaces():
        if "p2p" in iface:
            return iface
    return None


def get_p2p_ip(iface: str) -> str | None:
    """Return IPv4 address of the given interface via `ip addr` (iproute2, always on DietPi)."""
    import subprocess
    try:
        out = subprocess.check_output(
            ["ip", "-4", "addr", "show", iface], stderr=subprocess.DEVNULL
        ).decode()
        for tok in out.split():
            if "/" in tok and not tok.startswith("peer"):
                return tok.split("/")[0]
    except Exception:
        pass
    return None


def get_go_ip(iface: str) -> str:
    """Wi-Fi Direct Group Owner IP from /proc/net/route (replaces netifaces.gateways)."""
    try:
        with open("/proc/net/route") as f:
            for line in f.readlines()[1:]:
                parts = line.split()
                # parts[0]=iface, parts[1]=dest, parts[2]=gateway, parts[7]=mask
                if parts[0] == iface and parts[1] == "00000000":
                    # Gateway in hex little-endian
                    gw_hex = parts[2]
                    gw = ".".join(str(int(gw_hex[i:i+2], 16))
                                  for i in (6, 4, 2, 0))
                    return gw
    except Exception:
        pass
    log.warning("GO IP not found in /proc/net/route — defaulting to 192.168.49.1")
    return "192.168.49.1"


def wait_for_p2p(timeout: float = 60.0) -> str | None:
    log.info("Waiting for Wi-Fi Direct interface (or wlan0 fallback)…")
    deadline = time.time() + timeout
    while time.time() < deadline:
        iface = get_p2p_iface()
        if not iface:
            iface = "wlan0" # Fallback to default wifi interface
            
        if iface and get_p2p_ip(iface):
            log.info(f"Using interface: {iface}")
            return iface
        time.sleep(1)
    log.error("No valid network interface appeared in time")
    return None


def send_image(iface: str, path) -> bool:
    go_ip = load_settings().get("stream_host")
    if not go_ip:
        if not iface.startswith("p2p"):
            log.warning("No Android stream_host configured on LAN")
            return False
        go_ip = get_go_ip(iface)
    data = frames.claim(path)
    if not 0 < len(data) <= frames.MAX_BYTES:
        return False
    frame_type = path.stem
    delay = 1.0
    for attempt in range(1, CONNECT_RETRIES + 1):
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
                s.settimeout(10.0)
                s.connect((go_ip, PORT))

                header = json.dumps({"ts": int(time.time()), "frame_type": frame_type}).encode()
                s.sendall(struct.pack(">I", len(header)) + header + struct.pack(">I", len(data)) + data)
                log.info(f"Sent {len(data)} bytes with header (attempt {attempt})")
            return True
        except Exception as e:
            log.warning(f"Attempt {attempt} failed: {e}")
            if attempt < CONNECT_RETRIES:
                time.sleep(delay); delay *= 2

    return False


if __name__ == "__main__":
    while True:
        try:
            pulse("bridge")
            if frames.pending():
                iface = wait_for_p2p()
                if iface:
                    for path in frames.pending():
                        if not send_image(iface, path):
                            break
        except OSError as exc:
            log.warning("Frame transfer failed: %s", exc)
        time.sleep(0.5)
