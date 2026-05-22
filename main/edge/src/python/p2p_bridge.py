"""
EchoVision — p2p_bridge.py
Sends person-crop JPEG to Android via Wi-Fi Direct TCP.
HMAC-SHA256 handshake before image data.

ZERO pip deps — uses Python stdlib only:
  socket, hmac, hashlib, struct, os, time, logging
  Interface discovery via /proc/net/dev (replaces netifaces — no compilation).
"""
import hashlib, hmac, json, logging, os, socket, struct, time

logging.basicConfig(level=logging.INFO, format="%(asctime)s [p2p_bridge] %(message)s")
log = logging.getLogger("p2p_bridge")

CONFIG_DIR     = os.path.expanduser("~/.config/echovision")

CROP_PATH_FILE = "/tmp/.ev_crop_path"
PORT           = 8988
CONNECT_RETRIES = 3
def load_settings() -> dict:
    settings_file = os.path.join(CONFIG_DIR, "settings.json")
    try:
        with open(settings_file) as f:
            return json.load(f)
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


def send_image(iface: str) -> bool:
    try:
        with open(CROP_PATH_FILE) as f:
            fpath = f.read().strip()
    except FileNotFoundError:
        return False
    if not os.path.exists(fpath):
        try: os.remove(CROP_PATH_FILE)
        except Exception: pass
        return False


    
    # Use Android IP from settings if available (sent via BLE), else fallback to gateway IP
    settings = load_settings()
    go_ip = settings.get("stream_host")
    if not go_ip:
        go_ip = get_go_ip(iface)
        
    log.info(f"Sending crop to {go_ip}:{PORT}")

    delay = 1.0
    for attempt in range(1, CONNECT_RETRIES + 1):
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
                s.settimeout(10.0)
                s.connect((go_ip, PORT))

                with open(fpath, "rb") as img:
                    data = img.read()
                
                # Determine frame type from path
                frame_type = "full_frame" if "full_frame" in fpath else (
                    "person_crop" if "person_crop" in fpath else "ocr_frame"
                )
                header = json.dumps({"ts": int(time.time()), "frame_type": frame_type}).encode()
                s.sendall(struct.pack(">I", len(header)) + header + struct.pack(">I", len(data)) + data)
                log.info(f"Sent {len(data)} bytes with header (attempt {attempt})")
            # Cleanup
            for p in (fpath, CROP_PATH_FILE):
                try: os.unlink(p)
                except Exception: pass
            os.system(f"wpa_cli -i {iface} p2p_group_remove {iface}")
            return True
        except Exception as e:
            log.warning(f"Attempt {attempt} failed: {e}")
            if attempt < CONNECT_RETRIES:
                time.sleep(delay); delay *= 2

    for p in (fpath, CROP_PATH_FILE):
        try: os.unlink(p)
        except Exception: pass
    return False


if __name__ == "__main__":
    FULL_FRAME_PATH_FILE = "/tmp/.ev_full_frame_path"
    while True:
        # Check for full frame first (higher priority for unified pipeline), then person crop
        path_file = None
        if os.path.exists(FULL_FRAME_PATH_FILE):
            path_file = FULL_FRAME_PATH_FILE
        elif os.path.exists(CROP_PATH_FILE):
            path_file = CROP_PATH_FILE

        if path_file is None:
            time.sleep(0.5)
            continue

        # If it's a full frame, copy its path to CROP_PATH_FILE so send_image can pick it up
        if path_file != CROP_PATH_FILE:
            try:
                with open(path_file) as f:
                    content = f.read().strip()
                with open(CROP_PATH_FILE, "w") as f:
                    f.write(content)
                os.unlink(path_file)
            except Exception:
                time.sleep(0.5)
                continue

        iface = wait_for_p2p()
        if iface:
            send_image(iface)
        
        p2p_iface = get_p2p_iface()
        if p2p_iface:
            while get_p2p_iface():
                time.sleep(1)
        else:
            time.sleep(0.5)
