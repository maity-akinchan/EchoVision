import hashlib
import io
import json
import os
from pathlib import Path
import signal
import socket
import struct
import subprocess
import sys
import tarfile
import tempfile
import time
import unittest
from unittest.mock import patch

SRC = Path(__file__).resolve().parents[1] / "src"
sys.path.insert(0, str(SRC / "python"))
import frames
import ota
import settings_store
import p2p_bridge as bridge


class EdgeTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.enterContext(patch.object(frames, "ROOT", self.root))

    def test_claim_keeps_other_requests_and_replacement(self):
        crop = self.root / "person_crop.jpg"
        full = self.root / "full_frame.jpg"
        crop.write_bytes(b"crop")
        full.write_bytes(b"full")
        self.assertEqual(set(frames.pending()), {crop, full})
        self.assertEqual(frames.claim(full), b"full")
        full.write_bytes(b"new")
        self.assertEqual(frames.claim(crop), b"crop")
        self.assertEqual(frames.claim(full), b"new")

    def test_wire_format(self):
        with socket.socket() as server:
            server.bind(("127.0.0.1", 0))
            server.listen()
            server.settimeout(2)
            self.enterContext(patch.object(bridge, "PORT", server.getsockname()[1]))
            self.enterContext(patch.object(bridge, "load_settings", return_value={"stream_host": "127.0.0.1"}))
            for kind in frames.KINDS:
                path = self.root / (kind + ".jpg")
                path.write_bytes(b"jpeg")
                self.assertTrue(bridge.send_image("wlan0", path))
                with server.accept()[0] as client, client.makefile("rb") as stream:
                    def block():
                        return stream.read(struct.unpack(">I", stream.read(4))[0])
                    self.assertEqual(json.loads(block())["frame_type"], kind)
                    self.assertEqual(block(), b"jpeg")
                    self.assertEqual(stream.read(), b"")

    def test_no_lan_gateway_fallback(self):
        with patch.object(bridge, "load_settings", return_value={}):
            self.assertFalse(bridge.send_image("wlan0", self.root / "ocr_frame.jpg"))

    def test_model_recovery_and_settings_merge(self):
        path = self.root / "settings.json"
        defaults = {"inference_model": "yolo11n_float16"}
        path.write_text('{"inference_model":"gpt2_64-8bits","volume":42}')
        self.assertEqual(settings_store.load(path, defaults)["inference_model"], "yolo11n_float16")
        settings_store.update(path, defaults, {"inference_model": "yolox"})
        settings_store.update(path, defaults, {"language": "hi"})
        self.assertEqual(json.loads(path.read_text()), {
            "inference_model": "yolox", "language": "hi", "volume": 42
        })

    def test_signed_payload(self):
        target = self.root / "module.py"
        target.write_bytes(b"old")
        key = self.root / "private"
        pub = self.root / "public"
        def openssl(*args, data=None):
            return subprocess.check_output(["openssl", *args], input=data, stderr=subprocess.DEVNULL)
        openssl("genrsa", "-out", key, "2048")
        openssl("rsa", "-in", key, "-pubout", "-out", pub)
        payload = b"value = 1"
        manifest = json.dumps({"files": {target.name: hashlib.sha256(payload).hexdigest()}}).encode()
        sig = openssl("dgst", "-sha256", "-sign", key, data=manifest)
        bundle = self.root / "ota.tar.gz"
        def pack(content):
            with tarfile.open(bundle, "w:gz") as archive:
                for name, data in [("manifest.json", manifest), ("manifest.sig", sig),
                                   ("files/module.py", content)]:
                    entry = tarfile.TarInfo("update/" + name)
                    entry.size = len(data)
                    archive.addfile(entry, io.BytesIO(data))
        pack(b"value = 2")
        with self.assertRaises(ValueError):
            ota.install(bundle, pub, self.root)
        self.assertEqual(target.read_bytes(), b"old")
        pack(payload)
        ota.install(bundle, pub, self.root)
        self.assertEqual(target.read_bytes(), payload)

    def test_supervision(self):
        self.exercise_service("crash")

    def test_engine_stall(self):
        self.exercise_service("stall")

    def test_bounded_retries(self):
        self.exercise_service("exhaust")

    def test_healthy_workers(self):
        self.exercise_service("healthy")

    def test_core_stall(self):
        self.exercise_service("core")

    def test_duplicate_start(self):
        self.exercise_service("duplicate")

    def exercise_service(self, fault):
        run = self.root / "runtime"
        bash = self.root / "edge/src/bash"
        bash.mkdir(parents=True)
        script = (SRC / "bash/bootstrap.sh").read_text().replace("RUN=/tmp/echovision", f"RUN={run}")
        script = script.replace("5 << retries", "1 << retries")
        if fault == "stall":
            script = script.replace("SECONDS - inference > 60", "SECONDS - inference > 1")
        if fault == "healthy":
            script = script.replace("> 60", "> 1").replace("> 120", "> 1")
        if fault == "exhaust":
            script = script.replace("1 << retries", "1")
        if fault == "core":
            script = script.replace("SECONDS - ble > 60", "SECONDS - ble > 1")
        (bash / "bootstrap.sh").write_text(script)
        (bash / "speak.sh").write_text('exec sleep 60')
        worker = self.root / ".venv/echovision/bin/python3"
        worker.parent.mkdir(parents=True)
        worker.write_text('#!/bin/bash\necho $$ > "$HOME/${1##*/}.pid"\nexec sleep 60\n')
        if fault == "exhaust":
            worker.write_text("""#!/bin/bash
echo $$ > "$HOME/${1##*/}.pid"
if [[ $1 == */inference.py ]]; then echo attempt >> "$HOME/attempts"; exit 1; fi
exec sleep 60
""")
        if fault == "healthy":
            worker.write_text("""#!/bin/bash
echo $$ > "$HOME/${1##*/}.pid"
case "$1" in
    */inference.py) kind=inference ;;
    */p2p_bridge.py) kind=bridge ;;
    */ble_server.py) kind=ble ;;
    */bt_manager.py) kind=bt ;;
esac
while true; do
    echo "$kind ${ECHOVISION_GENERATION:-$$}" > "$ECHOVISION_HEALTH_PIPE"
    sleep 0.25
done
""")
        wrapper = self.root / "libcamerify"
        wrapper.write_text('#!/bin/bash\nexec "$@"\n')
        for file in (worker, wrapper):
            file.chmod(0o700)
        env = dict(os.environ, HOME=str(self.root), PATH=f"{self.root}:{os.environ['PATH']}")
        proc = subprocess.Popen(["bash", bash / "bootstrap.sh"], env=env, start_new_session=True)

        def until(check):
            for _ in range(320):
                self.assertIsNone(proc.poll())
                if check():
                    return
                time.sleep(0.05)
            self.fail("worker transition timed out")

        ble = self.root / "ble_server.py.pid"
        inf = self.root / "inference.py.pid"
        bridge_pid = self.root / "p2p_bridge.py.pid"
        try:
            until(ble.exists)
            self.assertFalse(inf.exists())
            if fault == "core":
                self.assertEqual(proc.wait(timeout=6), 1)
                self.assertFalse(Path("/proc", ble.read_text().strip()).exists())
                return
            if fault == "duplicate":
                other = subprocess.run(["bash", bash / "bootstrap.sh"], env=env, timeout=3)
                self.assertEqual(other.returncode, 1)
                self.assertIsNone(proc.poll())
                proc.terminate()
                self.assertEqual(proc.wait(timeout=4), 0)
                return
            (run / "inference_start.signal").touch()
            until(lambda: inf.exists() and bridge_pid.exists())
            old = inf.read_text()
            if fault == "exhaust":
                attempts = self.root / "attempts"
                until(lambda: attempts.exists() and len(attempts.read_text().splitlines()) == 4)
                time.sleep(3)
                self.assertEqual(len(attempts.read_text().splitlines()), 4)
                self.assertTrue(Path("/proc", ble.read_text().strip()).exists())
                proc.terminate()
                self.assertEqual(proc.wait(timeout=5), 0)
                return
            if fault == "healthy":
                time.sleep(4)
                self.assertIsNone(proc.poll())
                self.assertEqual(old, inf.read_text())
                self.assertTrue(Path("/proc", old.strip()).exists())
                (run / "inference_stop.signal").touch()
                until(lambda: not Path("/proc", old.strip()).exists())
                proc.terminate()
                self.assertEqual(proc.wait(timeout=5), 0)
                return
            if fault == "crash":
                os.kill(int(bridge_pid.read_text()), signal.SIGTERM)
            else:
                os.kill(int(old), signal.SIGSTOP)
            until(lambda: not Path("/proc", old.strip()).exists())
            # The supervisor must retry without another request from Android.
            until(lambda: inf.read_text().strip() and inf.read_text() != old)
            self.assertTrue(Path("/proc", ble.read_text().strip()).exists())
            proc.terminate()
            self.assertEqual(proc.wait(timeout=5), 0)
            for pid in (inf, ble, bridge_pid):
                self.assertFalse(Path("/proc", pid.read_text().strip()).exists())
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait()
