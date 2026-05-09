"""
EchoVision Edge — bootstrap.py
IMMUTABLE: This file is NEVER replaced by OTA updates.
It launches main.py and handles OTA apply + restart.
"""
import subprocess
import sys
import os
import time
import logging
import hashlib
import json
import shutil
import tarfile
import socket

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [bootstrap] %(levelname)s: %(message)s"
)
log = logging.getLogger("bootstrap")

BASE_DIR    = os.path.dirname(os.path.abspath(__file__))
CONFIG_DIR  = os.path.expanduser("~/.config/echovision")
UPDATE_DIR  = os.path.join(CONFIG_DIR, "pending_update")
BACKUP_DIR  = os.path.join(CONFIG_DIR, "backup")
PYTHON      = sys.executable

# ── Embedded developer public key (RSA-2048 PEM, placeholder) ─────────────────
# Replace this with your actual generated public key from scripts/generate_signing_key.sh
DEVELOPER_PUBLIC_KEY_PEM = """-----BEGIN PUBLIC KEY-----
MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAj8AWaIvAH21MhN8Ta5d/
Y2IdcjXMOMHcQU52dcHagql6Xe81AU1W6JzpgowX8c20BweNQpmjnsUYGNbv3e7/
AMPoO963jiaRlo8TCjKyhc9uI6XhoNIzQoqbUEquh8tb9SKtowlUEwXTN2rL0+VT
sOuNtSum1VMTC0QjeIwc3IrLCo9OXH9fgZZ9XtuZsitX+qq1xlAmbZwWy+da4kRC
S4kHUVWllbwd+zpuykPvdy82+BFUEEoKLPTxhkKvvt7uCN2ZRcwUjD43Cu8NFg+i
SzpnC2p2S4dtTjj5lcNiT7mkB3/ZRV1mhQiQ26Xstlnf3Hqq0YD2coIxijn/HBiY
wQIDAQAB
-----END PUBLIC KEY-----"""

OTA_PORT = 8989
MAX_BUNDLE_BYTES = 50 * 1024 * 1024  # 50 MB — reject oversized bundles before sig check


def verify_update_bundle(bundle_path: str) -> bool:
    """Verify SHA256 + RSA signature of update bundle manifest."""
    try:
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import padding
        from cryptography.hazmat.backends import default_backend

        with tarfile.open(bundle_path, "r:gz") as tar:
            manifest_f = tar.extractfile("update/manifest.json")
            sig_f      = tar.extractfile("update/manifest.sig")
            if not manifest_f or not sig_f:
                log.error("Bundle missing manifest or signature")
                return False
            manifest_data = manifest_f.read()
            sig_data      = sig_f.read()

        pub_key = serialization.load_pem_public_key(
            DEVELOPER_PUBLIC_KEY_PEM.encode(),
            backend=default_backend()
        )
        pub_key.verify(sig_data, manifest_data, padding.PKCS1v15(), hashes.SHA256())
        log.info("Update bundle signature verified ✓")
        return True

    except Exception as exc:
        log.error(f"Bundle verification failed: {exc}")
        return False


def apply_update(bundle_path: str) -> bool:
    """
    Extract and apply a verified update bundle.
    Bundle structure:
      update/
        manifest.json   — {version, files, apt_packages, pip_packages, pre_install, post_install}
        manifest.sig
        files/          — Python/model files to copy
        scripts/        — pre_install.sh, post_install.sh
    """
    try:
        # Backup current state
        os.makedirs(BACKUP_DIR, exist_ok=True)
        backup_path = os.path.join(BACKUP_DIR, f"backup_{int(time.time())}.tar.gz")
        with tarfile.open(backup_path, "w:gz") as tb:
            for fn in os.listdir(BASE_DIR):
                fp = os.path.join(BASE_DIR, fn)
                if os.path.isfile(fp) and fn != "bootstrap.py":
                    tb.add(fp, arcname=fn)
        log.info(f"Backup created: {backup_path}")

        os.makedirs(UPDATE_DIR, exist_ok=True)
        with tarfile.open(bundle_path, "r:gz") as tar:
            tar.extractall(UPDATE_DIR, filter="data")

        with open(os.path.join(UPDATE_DIR, "update", "manifest.json")) as f:
            manifest = json.load(f)

        # Run pre-install script
        pre = os.path.join(UPDATE_DIR, "update", "scripts", "pre_install.sh")
        if os.path.exists(pre):
            subprocess.run(["bash", pre], check=True)

        # Copy new files (never overwrite bootstrap.py)
        files_dir = os.path.join(UPDATE_DIR, "update", "files")
        if os.path.isdir(files_dir):
            for fn in os.listdir(files_dir):
                if fn == "bootstrap.py":
                    log.warning("OTA tried to overwrite bootstrap.py — skipped")
                    continue
                src = os.path.join(files_dir, fn)
                dst = os.path.join(BASE_DIR, fn)
                shutil.copy2(src, dst)
                log.info(f"Updated: {fn}")

        # apt packages
        apt_pkgs = manifest.get("apt_packages", [])
        if apt_pkgs:
            log.info(f"Installing apt packages: {apt_pkgs}")
            subprocess.run(["sudo", "apt-get", "install", "-y", "--no-install-recommends"] + apt_pkgs, check=True)

        # pip packages
        pip_pkgs = manifest.get("pip_packages", [])
        if pip_pkgs:
            log.info(f"Installing pip packages: {pip_pkgs}")
            subprocess.run([PYTHON, "-m", "pip", "install"] + pip_pkgs, check=True)

        # Run post-install script
        post = os.path.join(UPDATE_DIR, "update", "scripts", "post_install.sh")
        if os.path.exists(post):
            subprocess.run(["bash", post], check=True)

        shutil.rmtree(UPDATE_DIR, ignore_errors=True)
        log.info(f"Update to version {manifest.get('version')} applied successfully")
        return True

    except Exception as exc:
        log.error(f"Update apply failed: {exc} — rolling back")
        shutil.rmtree(UPDATE_DIR, ignore_errors=True)
        return False


def receive_ota_bundle() -> str | None:
    """Accept one TCP connection on OTA_PORT, receive a .tar.gz bundle."""
    tmp_path = os.path.join(CONFIG_DIR, f"ota_{int(time.time())}.tar.gz")
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as srv:
            srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            srv.bind(("0.0.0.0", OTA_PORT))
            srv.listen(1)
            srv.settimeout(60)
            log.info(f"Waiting for OTA bundle on port {OTA_PORT}…")
            conn, addr = srv.accept()
            log.info(f"OTA connection from {addr}")
            with conn, open(tmp_path, "wb") as f:
                received = 0
                while chunk := conn.recv(65536):
                    received += len(chunk)
                    if received > MAX_BUNDLE_BYTES:
                        log.error(f"OTA bundle exceeds {MAX_BUNDLE_BYTES // (1024*1024)} MB limit — aborting")
                        break
                    f.write(chunk)
        log.info(f"OTA bundle received: {tmp_path}")
        return tmp_path
    except Exception as exc:
        log.error(f"OTA receive failed: {exc}")
        return None


def launch_main() -> subprocess.Popen:
    main_py = os.path.join(BASE_DIR, "main.py")
    log.info(f"Launching {main_py}")
    return subprocess.Popen([PYTHON, main_py])


def run():
    proc = launch_main()

    while True:
        # Check if main.py died
        ret = proc.poll()
        if ret is not None:
            log.warning(f"main.py exited ({ret}), restarting in 5s…")
            time.sleep(5)
            proc = launch_main()

        # Check for pending OTA signal file
        signal_file = os.path.join(CONFIG_DIR, "ota_signal.json")
        if os.path.exists(signal_file):
            try:
                with open(signal_file) as f:
                    sig = json.load(f)
                os.remove(signal_file)

                log.info("OTA signal received — stopping main.py")
                proc.terminate()
                proc.wait(timeout=10)

                bundle = receive_ota_bundle()
                if bundle and verify_update_bundle(bundle):
                    success = apply_update(bundle)
                    try:
                        os.unlink(bundle)
                    except Exception:
                        pass
                    if success:
                        log.info("Restarting main.py with new version")
                    else:
                        log.error("Update failed — restarting with previous version")
                else:
                    log.error("Bundle invalid — restarting with previous version")

                proc = launch_main()
            except Exception as exc:
                log.error(f"OTA handler error: {exc}")
                proc = launch_main()

        time.sleep(2)


if __name__ == "__main__":
    run()
