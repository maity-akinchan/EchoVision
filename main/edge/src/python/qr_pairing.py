"""
EchoVision — qr_pairing.py
Pi scans a QR code shown on the Android phone to exchange the HMAC secret.

Deps (ALL via apt — zero pip compilation):
  python3-picamera2   — apt pre-built
  python3-pyzbar      — apt pre-built (or pip pyzbar, pure Python ctypes)
  python3-pil         — apt pre-built
"""
import json, logging, os, secrets, sys, time

logging.basicConfig(level=logging.INFO, format="%(asctime)s [qr_pairing] %(message)s")
log = logging.getLogger("qr_pairing")

CONFIG_DIR          = os.path.expanduser("~/.config/echovision")
SECRET_FILE         = os.path.join(CONFIG_DIR, "device_secret.hex")
PAIRED_DEVICES_FILE = os.path.join(CONFIG_DIR, "paired_devices.json")
SCAN_TIMEOUT_SECS   = 120


# ── Secret management ──────────────────────────────────────────────────────────

def get_secret() -> str | None:
    if os.path.exists(SECRET_FILE):
        with open(SECRET_FILE) as f:
            return f.read().strip() or None
    return None

def save_secret(secret: str):
    os.makedirs(CONFIG_DIR, exist_ok=True)
    with open(SECRET_FILE, "w") as f: f.write(secret)
    os.chmod(SECRET_FILE, 0o600)
    log.info("Device secret saved")

def reset_secret():
    for p in (SECRET_FILE, PAIRED_DEVICES_FILE):
        try: os.remove(p); log.info(f"Removed {p}")
        except FileNotFoundError: pass

def save_paired_phone(phone_id: str):
    os.makedirs(CONFIG_DIR, exist_ok=True)
    try:
        with open(PAIRED_DEVICES_FILE) as f: data = json.load(f)
    except Exception: data = {"phones": []}
    if phone_id not in data.get("phones", []):
        data.setdefault("phones", []).append(phone_id)
    with open(PAIRED_DEVICES_FILE, "w") as f: json.dump(data, f)


# ── QR scan ────────────────────────────────────────────────────────────────────

def speak_sync(text: str):
    import subprocess
    try:
        subprocess.run(["sudo", "espeak-ng", "-v", "en", text], stderr=subprocess.DEVNULL)
    except Exception as e:
        log.warning(f"speak error: {e}")

def scan_qr(timeout: float = SCAN_TIMEOUT_SECS) -> dict | None:
    try:
        from picamera2 import Picamera2
        from pyzbar.pyzbar import decode as pyzbar_decode
        from PIL import Image
    except ImportError as e:
        log.error(f"Missing camera/QR library: {e}")
        log.error("Install: sudo apt install python3-picamera2 python3-pyzbar python3-pil")
        return None

    log.info(f"Opening camera — show Android QR (timeout: {timeout}s)")
    speak_sync("Ready for pairing. Please show the QR code to the camera.")
    cam = Picamera2()
    cam.configure(cam.create_still_configuration(main={"size": (1280, 720)}))
    cam.start(); time.sleep(1.5)
    deadline = time.time() + timeout
    result = None
    try:
        while time.time() < deadline:
            frame = cam.capture_array()
            codes = pyzbar_decode(Image.fromarray(frame))
            for code in codes:
                raw = code.data.decode("utf-8", errors="ignore")
                try:
                    payload = json.loads(raw)
                    if "s" in payload:
                        log.info(f"QR decoded — device: {payload.get('id','?')}")
                        result = payload; break
                except (json.JSONDecodeError, KeyError):
                    pass
            if result: break
            time.sleep(0.15)
    finally:
        cam.stop(); cam.close()
    return result


# ── Pairing flow ───────────────────────────────────────────────────────────────

def run_pairing(reset: bool = False, manual_key: str = None) -> bool:
    if reset:
        log.info("Reset — clearing secret and paired devices")
        reset_secret()

    if manual_key:
        payload = {"s": manual_key, "id": "ssh_manual"}
    else:
        payload = scan_qr()

    if payload is None:
        log.warning("No QR scanned — pairing aborted")
        speak_sync("Pairing failed. No QR code detected.")
        return False

    save_secret(payload["s"])
    save_paired_phone(payload.get("id", "android"))
    log.info("Paired successfully")
    speak_sync("Pairing successful.")
    return True


def print_status():
    secret = get_secret()
    if secret:
        try:
            with open(PAIRED_DEVICES_FILE) as f: phones = json.load(f).get("phones", [])
        except Exception: phones = []
        print(f"[PAIRED] Phones: {phones or '(none)'}")
    else:
        print("[UNPAIRED] Run: python qr_pairing.py")


# ── Entry point ────────────────────────────────────────────────────────────────

if __name__ == "__main__":
    if "--status" in sys.argv:
        print_status(); sys.exit(0)
    reset = "--reset" in sys.argv
    manual_key = None
    if "--key" in sys.argv:
        idx = sys.argv.index("--key")
        manual_key = sys.argv[idx + 1] if idx + 1 < len(sys.argv) else None
    sys.exit(0 if run_pairing(reset=reset, manual_key=manual_key) else 1)
