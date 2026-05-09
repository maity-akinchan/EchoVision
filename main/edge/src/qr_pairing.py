"""
EchoVision Edge — qr_pairing.py
Generates a one-time pairing QR code containing the HMAC secret.
Run once during initial setup or after 'forget device'.
Serves the QR image for 5 minutes on port 8080 so Android can scan it.
"""
import os
import json
import secrets
import socket
import threading
import time
import logging
import http.server

log = logging.getLogger("qr_pairing")

CONFIG_DIR  = os.path.expanduser("~/.config/echovision")
SECRET_FILE = os.path.join(CONFIG_DIR, "device_secret.hex")
QR_FILE     = os.path.expanduser("~/echovision_pairing_qr.png")
HTTP_PORT   = 8080
SERVE_SECS  = 300  # 5 minutes


def get_or_create_secret() -> str:
    """Return the existing secret or generate a new 32-byte one."""
    if os.path.exists(SECRET_FILE):
        with open(SECRET_FILE) as f:
            return f.read().strip()
    secret = secrets.token_hex(32)
    os.makedirs(CONFIG_DIR, exist_ok=True)
    with open(SECRET_FILE, "w") as f:
        f.write(secret)
    os.chmod(SECRET_FILE, 0o600)
    log.info("New device secret generated")
    return secret


def reset_secret() -> str:
    """Generate a fresh secret (call on 'forget device')."""
    if os.path.exists(SECRET_FILE):
        os.remove(SECRET_FILE)
    return get_or_create_secret()


def get_local_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "0.0.0.0"


def generate_qr(secret: str) -> str:
    """
    Build QR payload and save PNG.
    Payload: {"s":"<hex_secret>","id":"<hostname>","v":"1.0.0","ip":"<lan_ip>"}
    """
    payload = json.dumps({
        "s":  secret,
        "id": socket.gethostname(),
        "v":  "1.0.0",
        "ip": get_local_ip(),
    })

    try:
        import qrcode
        qr = qrcode.make(payload)
        qr.save(QR_FILE)
        log.info(f"QR code saved to {QR_FILE}")
    except ImportError:
        log.warning("qrcode library not installed — install with: pip install qrcode[pil]")
        # Fallback: write payload to text file
        txt = QR_FILE.replace(".png", ".txt")
        with open(txt, "w") as f:
            f.write(payload)
        log.info(f"Fallback: QR payload written to {txt}")

    return payload


def serve_qr():
    """Serve QR image over HTTP for SERVE_SECS seconds so the user can scan."""
    qr_dir  = os.path.dirname(QR_FILE)
    qr_name = os.path.basename(QR_FILE)

    class Handler(http.server.SimpleHTTPRequestHandler):
        def __init__(self, *a, **kw):
            super().__init__(*a, directory=qr_dir, **kw)
        def log_message(self, *_):
            pass  # suppress default request logs

    server = http.server.HTTPServer(("0.0.0.0", HTTP_PORT), Handler)
    server.timeout = 2

    deadline = time.time() + SERVE_SECS
    log.info(f"Serving QR at http://{get_local_ip()}:{HTTP_PORT}/{qr_name} for {SERVE_SECS}s")
    while time.time() < deadline:
        server.handle_request()
    server.server_close()
    log.info("QR HTTP server stopped")


def setup_pairing(reset: bool = False):
    """Main entry point: generate QR and serve it."""
    secret = reset_secret() if reset else get_or_create_secret()
    generate_qr(secret)

    t = threading.Thread(target=serve_qr, daemon=True)
    t.start()
    log.info(f"Pairing ready. Scan QR with EchoVision Android app.")
    t.join()


if __name__ == "__main__":
    import sys
    logging.basicConfig(level=logging.INFO, format="%(asctime)s [qr_pairing] %(message)s")
    reset = "--reset" in sys.argv
    setup_pairing(reset=reset)
