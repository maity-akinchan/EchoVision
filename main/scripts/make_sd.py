#!/usr/bin/env python3
"""Build a private DietPi image without mounting it. Flash only on explicit request."""
import argparse
import getpass
import hashlib
import json
import lzma
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import tempfile
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
URL = "https://dietpi.com/downloads/images/DietPi_RPi234-ARMv8-Bookworm.img.xz"
CHUNK = 4 * 1024 * 1024


def run(*args):
    return subprocess.check_output(args, text=True, cwd=ROOT).strip()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha(path):
    digest = hashlib.sha256()
    with path.open("rb") as src:
        for chunk in iter(lambda: src.read(CHUNK), b""):
            digest.update(chunk)
    return digest.hexdigest()


def setting(text, key, value):
    pattern = "^" + re.escape(key) + "=.*$"
    result, count = re.subn(pattern, lambda _: key + "=" + value, text, flags=re.M)
    require(count == 1, f"Missing or duplicate DietPi option {key}")
    return result


def configure(directory, pins, country, ssid, wifi, login):
    require(re.fullmatch("[A-Z]{2}", country), "Enter a two-letter Wi-Fi country code")
    require(1 <= len(ssid.encode()) <= 32 and ssid.isprintable(), "Invalid SSID")
    require(8 <= len(wifi) <= 63 and wifi.isascii() and wifi.isprintable(), "Expected a WPA2 passphrase")
    require(re.fullmatch(r"[A-Za-z0-9._@+-]{12,96}", login),
            "DietPi password must be 12–96 letters, digits or ._@+-")
    require(login != wifi, "Choose a separate DietPi password")
    require(pins in ("18_19", "12_13"), "Unsupported PWM pin pair")
    path = directory / "dietpi.txt"
    text = path.read_text()
    for key, value in {
        "AUTO_SETUP_AUTOMATED": "1", "AUTO_SETUP_CUSTOM_SCRIPT_EXEC": "0",
        "AUTO_SETUP_NET_WIFI_ENABLED": "1", "AUTO_SETUP_NET_ETHERNET_ENABLED": "0",
        "AUTO_SETUP_NET_WIFI_COUNTRY_CODE": country, "AUTO_SETUP_NET_HOSTNAME": "echovision",
        "AUTO_SETUP_GLOBAL_PASSWORD": login, "CONFIG_SERIAL_CONSOLE_ENABLE": "0",
        "CONFIG_SOUNDCARD": "rpi-bcm2835-3.5mm",
    }.items():
        text = setting(text, key, value)
    path.write_text(text + "\nAUTO_SETUP_INSTALL_SOFTWARE_ID=alsa\nAUTO_SETUP_APT_INSTALLS=git ca-certificates\n")
    path = directory / "dietpi-wifi.txt"
    psk = hashlib.pbkdf2_hmac("sha1", wifi.encode(), ssid.encode(), 4096, 32).hex()
    quoted = "'" + ssid.replace("'", "'\\''") + "'"
    text = setting(path.read_text(), "aWIFI_SSID[0]", quoted)
    path.write_text(setting(text, "aWIFI_KEY[0]", "'" + psk + "'"))
    path = directory / "config.txt"
    text = re.sub(r"(?m)^(?:dtparam=audio=|camera_auto_detect=|dtoverlay=audremap).*\n?", "", path.read_text())
    path.write_text(text + f"\n[all]\ncamera_auto_detect=1\ndtparam=audio=on\ndtoverlay=audremap,pins_{pins}\n")


def boot_volume(image):
    with image.open("rb") as f:
        sector = f.read(512)
    require(sector[510:] == b"\x55\xaa" and sector[450] in (6, 11, 12, 14), "Expected MBR with FAT boot partition")
    offset = 512 * int.from_bytes(sector[454:458], "little")
    require(0 < offset < image.stat().st_size, "Invalid boot partition offset")
    return f"{image}@@{offset}"


def build(args):
    require(shutil.which("mcopy") and shutil.which("mdir"), "Install mtools first")
    output = args.output.absolute()
    require(not output.exists() and output.suffix == ".img", "Choose a new .img output file")
    branch = run("git", "branch", "--show-current")
    require(re.fullmatch(r"[A-Za-z0-9_./-]+", branch), "Check out a named branch first")
    require(not run("git", "status", "--porcelain", "--untracked-files=no"), "Commit tracked edits before building")
    revision = run("git", "rev-parse", "HEAD")
    if args.model:
        with args.model.open("rb") as model:
            require(model.read(8)[4:] == b"TFL3", "Expected a YOLO11n Float16 TFLite model")
    else:
        print("No weights supplied. Detection needs main/models/yolo11n_float16.tflite.")
    with tempfile.TemporaryDirectory(dir=output.parent) as tmp:
        work = Path(tmp)
        archive = args.base or work / "dietpi.img.xz"
        if args.base:
            require(args.sha256, "Provide --sha256 for a local DietPi archive")
            expected = args.sha256
        else:
            print("Downloading DietPi ARM64 Bookworm and checking SHA-256…")
            with urllib.request.urlopen(URL + ".sha256", timeout=60) as response:
                expected = response.read().decode().split()[0]
            with urllib.request.urlopen(URL, timeout=120) as response, archive.open("xb") as dest:
                shutil.copyfileobj(response, dest, CHUNK)
        require(sha(archive) == expected.lower(), "DietPi checksum mismatch")
        image = work / "echovision.img"
        with lzma.open(archive) as src, image.open("xb") as dest:
            shutil.copyfileobj(src, dest, CHUNK)
        image.chmod(0o600)
        volume = boot_volume(image)
        for name in ("bcm2710-rpi-zero-2-w.dtb", "overlays/audremap.dtbo", "kernel8.img"):
            run("mdir", "-i", volume, "::/" + name)
        files = {name: work / name for name in ("dietpi.txt", "dietpi-wifi.txt", "config.txt")}
        for name, path in files.items():
            run("mcopy", "-i", volume, "::/" + name, path)
        ssid = input("2.4 GHz Wi-Fi SSID: ")
        wifi = getpass.getpass("WPA2 passphrase: ")
        login = getpass.getpass("New DietPi login password (12–96 characters, letters/digits/._@+-): ")
        require(login == getpass.getpass("Confirm DietPi password: "), "Password confirmation failed")
        configure(work, args.pins, args.country.upper(), ssid, wifi, login)
        bundle = work / "echo.bundle"
        run("git", "bundle", "create", bundle, "refs/heads/" + branch)
        require(run("git", "bundle", "list-heads", bundle).split()[0] == revision, "Checkout changed during build")
        files[bundle.name] = bundle
        if args.model:
            files["echo.tflite"] = args.model.resolve()
        hook = work / "Automation_Custom_Script.sh"
        script = (ROOT / "main/scripts/dietpi/firstboot.sh").read_text()
        hook.write_text(script.replace("@BRANCH@", branch).replace("@COMMIT@", revision)
                        .replace("@BUNDLE_SHA@", sha(bundle))
                        .replace("@MODEL_SHA@", sha(args.model) if args.model else "absent"))
        run("bash", "-n", hook)
        files[hook.name] = hook
        for name, path in files.items():
            run("mcopy", "-o", "-i", volume, path, "::/" + name)
            check = work / ("verify-" + name)
            run("mcopy", "-i", volume, "::/" + name, check)
            require(sha(check) == sha(path), f"Boot file verification failed for {name}")
        os.link(image, output)
    print(f"Verified {output} at {revision[:10]} with PWM GPIO {args.pins.replace('_', '/')}")
    print("This image contains login and Wi-Fi credentials. Keep it private.")


def flash(image, target):
    device = target.resolve(strict=True)
    require(stat.S_ISBLK(device.stat().st_mode), "Expected a removable block device")
    require(image.is_file(), "Input must be a regular image file")
    run("mdir", "-i", boot_volume(image), "::/echo.bundle")

    def inspect():
        disk, = json.loads(run("lsblk", "-Jbp", "-o", "NAME,TYPE,RM,RO,SIZE,MOUNTPOINTS,MODEL", device))["blockdevices"]
        require(disk["type"] == "disk" and disk["rm"] and not disk["ro"], "Only writable removable whole disks are allowed")
        require(disk["size"] >= image.stat().st_size, "Card too small")
        for node in [disk, *disk.get("children", [])]:
            require(node["type"] in ("disk", "part") and not any(node["mountpoints"]) and
                    (node is disk or not node.get("children")), "Unmount the card and close all mappings first")
        return disk
    disk = inspect()
    print(f"ERASE {device} {disk['model']} ({disk['size']} bytes)")
    require(input("Type the exact device path to erase: ") == str(device), "Cancelled")
    require(inspect() == disk, "Device changed")
    digest = hashlib.sha256()
    with image.open("rb") as src, os.fdopen(os.open(device, os.O_RDWR | os.O_EXCL), "r+b") as dest:
        for chunk in iter(lambda: src.read(CHUNK), b""):
            digest.update(chunk)
            dest.write(chunk)
        dest.flush()
        os.fsync(dest.fileno())
        dest.seek(0)
        verify = hashlib.sha256()
        remaining = src.tell()
        while remaining:
            chunk = dest.read(min(CHUNK, remaining))
            require(chunk, "Card read failed")
            verify.update(chunk)
            remaining -= len(chunk)
        require(verify.digest() == digest.digest(), "Card verification failed")
    print("Image written and verified. Eject the card.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    make = commands.add_parser("build")
    make.add_argument("--country", required=True)
    make.add_argument("--pins", choices=["18_19", "12_13"], default="18_19")
    make.add_argument("--base", type=Path)
    make.add_argument("--sha256")
    make.add_argument("--model", type=Path)
    make.add_argument("--output", type=Path, default=Path("EchoVision.img"))
    writer = commands.add_parser("flash")
    writer.add_argument("image", type=Path)
    writer.add_argument("device", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "build":
            build(args)
        else:
            flash(args.image, args.device)
    except (OSError, ValueError, subprocess.CalledProcessError, EOFError, KeyboardInterrupt) as exc:
        parser.exit(1, f"Stopped: {exc}\n")
