"""
EchoVision Edge — p2p_bridge.py
Sends person-crop JPEG to Android via Wi-Fi Direct TCP.
Security: HMAC-SHA256 token handshake before image data.
"""
import socket
import os
import time
import hmac
import hashlib
import logging
import struct

log = logging.getLogger("p2p_bridge")

try:
    import netifaces
except ImportError:
    netifaces = None
    log.warning("netifaces not found — install with pip install netifaces")

CONFIG_DIR  = os.path.expanduser("~/.config/echovision")
SECRET_FILE = os.path.join(CONFIG_DIR, "device_secret.hex")
CROP_PATH_FILE = "/tmp/.ev_crop_path"

P2P_IFACE_PREFIX = "p2p"
PORT = 8988
IFACE_WAIT_TIMEOUT = 60   # seconds
CONNECT_RETRIES    = 3


def load_secret() -> bytes:
    try:
        with open(SECRET_FILE) as f:
            return bytes.fromhex(f.read().strip())
    except Exception:
        log.error("Device secret missing — run qr_pairing.py first")
        return b"\x00" * 32


def make_token(secret: bytes) -> bytes:
    """HMAC-SHA256 over current 10-second window timestamp."""
    ts = str(int(time.time()) // 10).encode()
    return hmac.new(secret, ts, hashlib.sha256).digest()


def get_p2p_iface() -> str | None:
    if not netifaces:
        return None
    for iface in netifaces.interfaces():
        if P2P_IFACE_PREFIX in iface:
            return iface
    return None


def wait_for_p2p_iface(timeout: float = IFACE_WAIT_TIMEOUT) -> str | None:
    log.info("Waiting for Wi-Fi Direct interface…")
    deadline = time.time() + timeout
    while time.time() < deadline:
        iface = get_p2p_iface()
        if iface and netifaces:
            addrs = netifaces.ifaddresses(iface)
            if netifaces.AF_INET in addrs:
                ip = addrs[netifaces.AF_INET][0]["addr"]
                log.info(f"P2P interface {iface} up at {ip}")
                return iface
        time.sleep(1)
    log.error(f"P2P interface did not appear within {timeout}s")
    return None


def get_go_ip(p2p_iface: str) -> str:
    """Determine Group Owner (Android) IP from gateway table."""
    if netifaces:
        gws = netifaces.gateways()
        for gw in gws.get(netifaces.AF_INET, []):
            if gw[1] == p2p_iface:
                return gw[0]
    log.warning("GO IP not found in gateways — defaulting to 192.168.49.1")
    return "192.168.49.1"


def send_image(p2p_iface: str) -> bool:
    # Read crop path written by main.py
    try:
        with open(CROP_PATH_FILE) as f:
            file_path = f.read().strip()
    except FileNotFoundError:
        log.info("No crop path file — nothing to send")
        return False

    if not os.path.exists(file_path):
        log.info("Crop file gone before send")
        try:
            os.remove(CROP_PATH_FILE)
        except Exception:
            pass
        return False

    secret = load_secret()
    token  = make_token(secret)
    go_ip  = get_go_ip(p2p_iface)

    log.info(f"Connecting to Android at {go_ip}:{PORT}")

    delay = 1.0
    for attempt in range(1, CONNECT_RETRIES + 1):
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
                s.settimeout(10.0)
                s.connect((go_ip, PORT))

                # ── Handshake: send 32-byte HMAC token ──────────────────────
                s.sendall(token)

                # ── Wait for ACK (1 byte) ────────────────────────────────────
                ack = s.recv(1)
                if ack != b"\x01":
                    log.error("Android rejected HMAC token — aborting")
                    return False

                # ── Send image length prefix + image data ────────────────────
                with open(file_path, "rb") as f:
                    data = f.read()
                length_prefix = struct.pack(">I", len(data))
                s.sendall(length_prefix + data)

                log.info(f"Image sent ({len(data)} bytes) — attempt {attempt}")

            # Cleanup
            try:
                os.unlink(file_path)
                os.remove(CROP_PATH_FILE)
            except Exception:
                pass

            # Tear down P2P group from Pi side
            os.system(f"wpa_cli -i {p2p_iface} p2p_group_remove {p2p_iface}")
            return True

        except Exception as exc:
            log.warning(f"Send attempt {attempt} failed: {exc}")
            if attempt < CONNECT_RETRIES:
                time.sleep(delay)
                delay *= 2   # exponential backoff
            continue

    log.error("All send attempts failed")
    # Cleanup on failure
    try:
        os.unlink(file_path)
        os.remove(CROP_PATH_FILE)
    except Exception:
        pass
    return False


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s [p2p_bridge] %(message)s")
    while True:
        iface = wait_for_p2p_iface()
        if iface:
            send_image(iface)
        # Wait for interface to go down before next cycle
        while get_p2p_iface() is not None:
            time.sleep(1)
