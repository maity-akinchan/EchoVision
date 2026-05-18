"""
EchoVision Edge Engine - main.py
Version: 1.0.0

COMPONENT: Inference + BLE Server
This file IS updated by OTA. The immutable entry point is bootstrap.py.
"""
import asyncio
import cv2
import numpy as np
import time
import json
import logging
import os
import gc
import subprocess
import tempfile
import multiprocessing
import ctypes
from tflite_runtime.interpreter import Interpreter
from bless import BlessServer, GATTCharacteristicProperties, GATTAttributePermissions

try:
    from gpiozero import RGBLED, Button
except ImportError:
    RGBLED = Button = None

# ── GPIO pin map ────────────────────────────────────────────────────────────
# DO NOT use PWM pins 12, 13, 18, 19 — reserved for audio output (PCM/PWM).
# Pin 17 = RGB LED red channel
# Pin 27 = RGB LED green channel
# Pin 22 = RGB LED blue channel
# Pin 23 = Volume Up button
# Pin 24 = Volume Down button
# Pin 25 = Pairing / Reset button  (press to re-enter QR pairing mode)
PIN_LED_R   = 17
PIN_LED_G   = 27
PIN_LED_B   = 22
PIN_VOL_UP  = 23
PIN_VOL_DN  = 24
PIN_PAIR    = 25  # non-PWM safe

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s"
)
log = logging.getLogger("echovision")

# ── Constants ───────────────────────────────────────────────────────────────
EDGE_VERSION = "1.0.0"

CONFIG_DIR = os.path.expanduser("~/.config/echovision")
SETTINGS_FILE = os.path.join(CONFIG_DIR, "settings.json")
PAIRED_DEVICES_FILE = os.path.join(CONFIG_DIR, "paired_devices.json")
SECRET_FILE = os.path.join(CONFIG_DIR, "device_secret.hex")
CROP_PATH_FILE = "/tmp/.ev_crop_path"

os.makedirs(CONFIG_DIR, exist_ok=True)

DEFAULT_SETTINGS = {
    "inference_model": "yolox",
    "inference_delay": 0.05,
    "volume": 50,
    "inference_running": True,
    "silence_timer_duration": 5.0,
    "language": "en",
    "deep_sleep_threshold": 30.0,
}

SERVICE_UUID = "0000ffe0-0000-1000-8000-00805f9b34fb"
TX_UUID      = "0000ffe1-0000-1000-8000-00805f9b34fb"
RX_UUID      = "0000ffe2-0000-1000-8000-00805f9b34fb"
TRIGGER_UUID = "0000ffe3-0000-1000-8000-00805f9b34fb"

# ── Settings ─────────────────────────────────────────────────────────────────
def get_settings():
    try:
        with open(SETTINGS_FILE) as f:
            return {**DEFAULT_SETTINGS, **json.load(f)}
    except Exception:
        return dict(DEFAULT_SETTINGS)

def update_settings(patch: dict):
    s = get_settings()
    s.update(patch)
    with open(SETTINGS_FILE, "w") as f:
        json.dump(s, f, indent=2)
    return s

if not os.path.exists(SETTINGS_FILE):
    with open(SETTINGS_FILE, "w") as f:
        json.dump(DEFAULT_SETTINGS, f, indent=2)

# ── Paired devices ────────────────────────────────────────────────────────────
def load_paired_macs():
    try:
        with open(PAIRED_DEVICES_FILE) as f:
            return set(json.load(f).get("macs", []))
    except Exception:
        return set()

def save_paired_macs(macs: set):
    with open(PAIRED_DEVICES_FILE, "w") as f:
        json.dump({"macs": list(macs)}, f)

# ── Error codes ───────────────────────────────────────────────────────────────
class E:
    CAM_FAILED    = "E001"
    MODEL_FAILED  = "E002"
    BLE_ERROR     = "E003"
    P2P_FAILED    = "E004"
    GENERAL       = "E099"

def err_payload(code: str, msg: str) -> str:
    return json.dumps({"type": "error", "code": code, "msg": msg})


# ═══════════════════════════════════════════════════════════════════════════════
# PROCESS 1 — BLE Server
# ═══════════════════════════════════════════════════════════════════════════════
class BLEServerProcess:
    def __init__(self, tx_queue, rx_queue, client_connected_val):
        self.tx_queue = tx_queue
        self.rx_queue = rx_queue
        self.client_connected_val = client_connected_val
        self.server = None
        self.paired_macs = load_paired_macs()

        if RGBLED and Button:
            self.led      = RGBLED(red=PIN_LED_R, green=PIN_LED_G, blue=PIN_LED_B)
            self.vol_up   = Button(PIN_VOL_UP)
            self.vol_dn   = Button(PIN_VOL_DN)
            self.pair_btn = Button(PIN_PAIR)
            self.vol_up.when_pressed   = self.increase_volume
            self.vol_dn.when_pressed   = self.decrease_volume
            self.pair_btn.when_pressed = self._trigger_repairing
            self.led.color = (1, 1, 0)   # Yellow: booting
        else:
            self.led = None

        self._pairing_active = False

    # ── LED helpers ───────────────────────────────────────────────────────────
    def _led(self, color):
        if self.led:
            self.led.color = color

    async def _blink_led(self, color, times=3, interval=0.2):
        for _ in range(times):
            self._led(color)
            await asyncio.sleep(interval)
            self._led((0, 0, 0))
            await asyncio.sleep(interval)

    # ── Volume ────────────────────────────────────────────────────────────────
    def increase_volume(self):
        s = get_settings()
        self.set_volume(min(100, s["volume"] + 10))

    def decrease_volume(self):
        s = get_settings()
        self.set_volume(max(0, s["volume"] - 10))

    # ── Pairing reset button ──────────────────────────────────────────────────
    def _trigger_repairing(self):
        """Called when the physical pairing button (pin 25) is pressed.
        Runs qr_pairing.run_pairing(reset=True) in a background thread.
        The LED goes purple while waiting; the main BLE loop keeps running.
        """
        if self._pairing_active:
            log.info("Pairing already in progress — button press ignored")
            return
        import threading
        from qr_pairing import run_pairing
        self._pairing_active = True
        log.info("Pairing button pressed — entering QR scan mode (reset=True)")
        self._led((1, 0, 1))  # Purple: pairing mode

        def _pair_thread():
            try:
                ok = run_pairing(reset=True)
                if ok:
                    log.info("Re-pairing successful via button press")
                else:
                    log.warning("Re-pairing timed out or failed via button press")
            finally:
                self._pairing_active = False
                # Restore LED to reflect current connection state
                if self.client_connected_val.value:
                    self._led((0, 0, 1))  # Blue: connected
                else:
                    self._led((0, 1, 0))  # Green: standalone

        threading.Thread(target=_pair_thread, daemon=True).start()

    def set_volume(self, vol: int):
        update_settings({"volume": vol})
        # DietPi PWM audio uses ALSA (snd_bcm2835), not PulseAudio/PipeWire.
        # Try amixer first (ALSA), fall back to pactl for non-DietPi setups.
        try:
            subprocess.run(
                ["amixer", "-q", "sset", "PCM", f"{vol}%"],
                check=True, stderr=subprocess.DEVNULL
            )
            log.debug(f"Volume set via amixer: {vol}%")
        except Exception:
            try:
                subprocess.run(
                    ["pactl", "set-sink-volume", "@DEFAULT_SINK@", f"{vol}%"],
                    check=True, stderr=subprocess.DEVNULL
                )
                log.debug(f"Volume set via pactl: {vol}%")
            except Exception as exc:
                log.warning(f"Volume set failed (amixer + pactl both failed): {exc}")

    # ── BLE send helpers ──────────────────────────────────────────────────────
    def _notify(self, char_uuid: str, payload: str):
        try:
            self.server.get_characteristic(char_uuid).value = payload.encode()
            self.server.update_value(SERVICE_UUID, char_uuid)
        except Exception as exc:
            log.error(f"BLE notify failed: {exc}")

    # ── RX handler ────────────────────────────────────────────────────────────
    def read_rx(self, request):
        raw = request.value
        log.debug(f"RX raw: {raw!r}")
        try:
            val = raw.decode("utf-8").strip()

            if val == "CONNECT":
                self.client_connected_val.value = True
                self._led((0, 0, 1))   # Blue: connected
                ack = json.dumps({
                    "type": "connect_ack",
                    "edge_version": EDGE_VERSION,
                    "data": get_settings(),
                })
                self._notify(TX_UUID, ack)
                log.info("Android connected — sent connect_ack")

            elif val == "DISCONNECT":
                self.client_connected_val.value = False
                self._led((0, 1, 0))   # Green: standalone

            elif val == "FORGET_DEVICE":
                self.paired_macs.clear()
                try:
                    os.remove(PAIRED_DEVICES_FILE)
                except FileNotFoundError:
                    pass
                self.client_connected_val.value = False
                loop = asyncio.get_event_loop()
                loop.call_soon_threadsafe(loop.create_task, self._blink_led((1, 0, 1), times=6))  # Purple: pairing mode
                log.info("Forget device — MAC allowlist cleared")

            else:
                cmd = json.loads(val)
                action = cmd.get("action", "")

                if action == "pair_confirm":
                    mac = cmd.get("mac", "")
                    if mac:
                        self.paired_macs.add(mac)
                        save_paired_macs(self.paired_macs)
                        self._led((0, 0, 1))  # Blue: paired
                        log.info(f"Paired MAC added: {mac}")

                elif action == "update_settings":
                    patch = cmd.get("data", {})
                    update_settings(patch)
                    if "volume" in patch:
                        self.set_volume(patch["volume"])

                elif action in ("recalibrate", "reset_motion_baseline", "set_language"):
                    self.rx_queue.put((action.upper(), cmd))

                elif action == "ota_ready":
                    # Signal updater to listen on P2P socket
                    self.rx_queue.put(("OTA_READY", cmd))

        except Exception as exc:
            log.warning(f"RX parse error: {exc}")
            self._notify(TX_UUID, err_payload(E.BLE_ERROR, str(exc)))

        return raw

    # ── Heartbeat ─────────────────────────────────────────────────────────────
    async def heartbeat_loop(self):
        while True:
            await asyncio.sleep(5)
            if self.client_connected_val.value:
                hb = json.dumps({"type": "heartbeat", "ts": int(time.time()), "v": EDGE_VERSION})
                self._notify(TX_UUID, hb)

    # ── TX drain loop ─────────────────────────────────────────────────────────
    async def tx_drain_loop(self):
        while True:
            while not self.tx_queue.empty():
                msg_type, payload = self.tx_queue.get_nowait()
                if msg_type == "TX":
                    self._notify(TX_UUID, payload)
                elif msg_type == "TRIGGER":
                    self._notify(TRIGGER_UUID, payload)
                    asyncio.create_task(self._reset_trigger())
                elif msg_type == "ERROR":
                    self._notify(TX_UUID, payload)
                    self._led((1, 0, 0))  # Red: error
                    await asyncio.sleep(2)
                    self._led((0, 1, 0) if not self.client_connected_val.value else (0, 0, 1))
            await asyncio.sleep(0.05)

    async def _reset_trigger(self):
        await asyncio.sleep(1.0)
        self._notify(TRIGGER_UUID, "0")

    # ── Setup & Run ───────────────────────────────────────────────────────────
    async def setup_ble(self):
        self.server = BlessServer(name="EchoVision")
        await self.server.add_new_service(SERVICE_UUID)
        await self.server.add_new_characteristic(
            SERVICE_UUID, TX_UUID,
            GATTCharacteristicProperties.notify, b"",
            GATTAttributePermissions.readable)
        await self.server.add_new_characteristic(
            SERVICE_UUID, RX_UUID,
            GATTCharacteristicProperties.write, b"",
            GATTAttributePermissions.writeable)
        await self.server.add_new_characteristic(
            SERVICE_UUID, TRIGGER_UUID,
            GATTCharacteristicProperties.notify, b"0",
            GATTAttributePermissions.readable)
        self.server.write_request_func = self.read_rx
        await self.server.start()

    async def run(self):
        await self.setup_ble()
        self._led((0, 1, 0))   # Green: standalone ready
        log.info("BLE server started — EchoVision ready")
        await asyncio.gather(
            self.tx_drain_loop(),
            self.heartbeat_loop(),
        )


def run_ble_process(tx_queue, rx_queue, client_connected_val):
    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)
    loop.run_until_complete(BLEServerProcess(tx_queue, rx_queue, client_connected_val).run())


# ═══════════════════════════════════════════════════════════════════════════════
# PROCESS 2 — Inference Engine
# ═══════════════════════════════════════════════════════════════════════════════
class InferenceEngineProcess:
    def __init__(self, tx_queue, rx_queue, client_connected_val):
        self.tx_queue = tx_queue
        self.rx_queue = rx_queue
        self.client_connected_val = client_connected_val

        self.settings = get_settings()
        self.last_settings_mtime = 0.0

        # Singletons — never re-created inside the loop
        self.interpreter: Interpreter | None = None
        self.input_details  = []
        self.output_details = []
        self.labels: list[str] = []
        self.load_model()

        self.cap = cv2.VideoCapture(0)
        self.cap.set(cv2.CAP_PROP_FRAME_WIDTH,  640)
        self.cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 480)
        self.cap.set(cv2.CAP_PROP_FPS, 30)

        self.prev_frame            = None
        self.last_announcement_time = 0.0
        self.last_motion_time      = time.time()
        self.deep_sleep_active     = False
        self.tts_proc              = None   # espeak guard

    # ── Model loading (singleton, no leak) ────────────────────────────────────
    def load_model(self):
        model_name  = self.settings.get("inference_model", "yolox")
        _base       = os.path.dirname(os.path.abspath(__file__))
        model_path  = os.path.join(_base, "..", "models", model_name, f"{model_name}.tflite")
        label_path  = os.path.join(_base, "..", "models", model_name, "labels.txt")

        try:
            with open(label_path) as f:
                self.labels = [l.strip() for l in f if l.strip()]
        except Exception as exc:
            log.warning(f"Labels load failed: {exc}")
            self.labels = [str(i) for i in range(100)]

        try:
            # Release old interpreter first (avoid memory leak on Pi Zero)
            if self.interpreter is not None:
                del self.interpreter
                gc.collect()

            self.interpreter = Interpreter(model_path=model_path)
            self.interpreter.allocate_tensors()
            self.input_details  = self.interpreter.get_input_details()
            self.output_details = self.interpreter.get_output_details()
            log.info(f"Model loaded: {model_name}")
        except Exception as exc:
            log.error(f"Model load failed: {exc}")
            self.interpreter = None
            self.tx_queue.put(("ERROR", err_payload(E.MODEL_FAILED, str(exc))))

    # ── Settings hot-reload ───────────────────────────────────────────────────
    def check_settings(self):
        try:
            mtime = os.path.getmtime(SETTINGS_FILE)
            if mtime > self.last_settings_mtime:
                self.last_settings_mtime = mtime
                new = get_settings()
                if new.get("inference_model") != self.settings.get("inference_model"):
                    self.settings = new
                    self.load_model()
                else:
                    self.settings = new
        except Exception:
            pass

    # ── Motion detection ──────────────────────────────────────────────────────
    def has_motion(self, frame) -> bool:
        gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
        gray = cv2.GaussianBlur(gray, (21, 21), 0)
        if self.prev_frame is None:
            self.prev_frame = gray
            return True
        delta = cv2.absdiff(self.prev_frame, gray)
        # Optimization: use cv2.countNonZero instead of np.sum for faster pixel counting on edge hardware.
        # Measuring in this repo shows that a score > 8000 (sum of 255s) is equivalent to countNonZero > 31.
        motion = cv2.countNonZero(cv2.threshold(delta, 25, 255, cv2.THRESH_BINARY)[1]) > 31
        self.prev_frame = gray
        if motion:
            self.last_motion_time = time.time()
            if self.deep_sleep_active:
                self.deep_sleep_active = False
                log.info("Deep sleep ended — motion detected")
            return True
        return False

    # ── Dequantize ────────────────────────────────────────────────────────────
    @staticmethod
    def dequantize(tensor, qp: dict) -> np.ndarray:
        scale      = qp.get("scales",      [qp.get("scale",      1.0)])[0]
        zero_point = qp.get("zero_points", [qp.get("zero_point", 0)])[0]
        return (tensor.astype(np.float32) - zero_point) * scale

    # ── YOLOX post-processing (FIXED) ─────────────────────────────────────────
    def process_yolox_outputs(self, boxes_raw, scores_raw, class_idx_raw):
        """
        Correct YOLOX output decoding from metadata.json:
          boxes:     [1, 8400, 4] uint8  scale=4.4157 zero=51  → [cx,cy,w,h] pixel (0–640)
          scores:    [1, 8400]    uint8  scale=0.00381 zero=0  → confidence 0.0–1.0
          class_idx: [1, 8400]    uint8  → raw int class index, NO dequantize
        """
        boxes_q  = self.output_details[0]["quantization_parameters"]
        scores_q = self.output_details[1]["quantization_parameters"]

        # Optimization: Filter in quantized domain using NumPy indexing before dequantization.
        # This avoids expensive dequantization and processing for thousands of low-confidence anchors.
        s_scale = scores_q.get("scales", [scores_q.get("scale", 1.0)])[0]
        s_zp = scores_q.get("zero_points", [scores_q.get("zero_point", 0)])[0]

        # score = (raw - zp) * scale >= 0.45  => raw >= 0.45 / scale + zp
        score_threshold_q = int(np.ceil(0.45 / s_scale + s_zp))

        scores_raw_flat = scores_raw[0]
        mask = scores_raw_flat >= score_threshold_q

        if not np.any(mask):
            return []

        scores_filt_q = scores_raw_flat[mask]
        boxes_filt_q = boxes_raw[0][mask]
        class_ids_filt = class_idx_raw[0][mask]

        # Dequantize only the filtered subset
        scores_dq = (scores_filt_q.astype(np.float32) - s_zp) * s_scale

        b_scale = boxes_q.get("scales", [boxes_q.get("scale", 1.0)])[0]
        b_zp = boxes_q.get("zero_points", [boxes_q.get("zero_point", 0)])[0]
        boxes_dq = (boxes_filt_q.astype(np.float32) - b_zp) * b_scale

        # Convert to Python lists for faster iteration over small-to-medium detection sets
        scores_dq_list = scores_dq.tolist()
        boxes_dq_list = boxes_dq.tolist()
        class_ids_list = class_ids_filt.tolist()

        detections = []
        for i in range(len(scores_dq_list)):
            score = scores_dq_list[i]
            cid = int(class_ids_list[i])
            label = self.labels[cid] if cid < len(self.labels) else "unknown"

            # Convert [cx, cy, w, h] pixel → normalised [ymin, xmin, ymax, xmax]
            cx, cy, w, h = boxes_dq_list[i]
            xmin = max(0.0, (cx - w / 2) / 640.0)
            xmax = min(1.0, (cx + w / 2) / 640.0)
            ymin = max(0.0, (cy - h / 2) / 640.0)
            ymax = min(1.0, (cy + h / 2) / 640.0)

            if xmax <= xmin or ymax <= ymin:
                continue

            bw = xmax - xmin
            bh = ymax - ymin
            cx_n = xmin + bw / 2

            direction = "left" if cx_n < 0.33 else ("right" if cx_n > 0.67 else "center")
            if bh > 0.5:   proximity = "very close"
            elif bh > 0.3: proximity = "close"
            elif bh > 0.15:proximity = "near"
            else:           proximity = "far"

            detections.append({
                "label":      label,
                "direction":  direction,
                "proximity":  proximity,
                "confidence": round(score, 3),
                "box":        [round(ymin,3), round(xmin,3), round(ymax,3), round(xmax,3)],
            })

        return detections

    # ── TTS (espeak-ng, with concurrency guard) ───────────────────────────────
    def speak(self, text: str):
        lang = self.settings.get("language", "en")
        voice = "hi" if lang == "hi" else "en"
        if self.tts_proc and self.tts_proc.poll() is None:
            self.tts_proc.terminate()
        self.tts_proc = subprocess.Popen(
            ["espeak-ng", "-v", voice, text],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
        )

    # ── Recalibration ─────────────────────────────────────────────────────────
    def recalibrate(self, target: str):
        if target == "exposure":
            self.cap.set(cv2.CAP_PROP_AUTO_EXPOSURE, 1)
            log.info("Camera auto-exposure recalibrated")
        self.prev_frame = None
        log.info(f"Motion baseline reset (trigger: {target})")

    # ── Crop + save for P2P bridge ────────────────────────────────────────────
    def save_crop(self, frame, box, img_w, img_h):
        ymin, xmin, ymax, xmax = box
        y1 = max(0, int(ymin * img_h));  y2 = min(img_h, int(ymax * img_h))
        x1 = max(0, int(xmin * img_w));  x2 = min(img_w, int(xmax * img_w))
        crop = frame[y1:y2, x1:x2]
        if crop.size == 0:
            return
        fd, path = tempfile.mkstemp(suffix=".jpg", dir="/tmp")
        try:
            ok, buf = cv2.imencode(".jpg", crop, [cv2.IMWRITE_JPEG_QUALITY, 40])
            if ok:
                os.write(fd, buf.tobytes())
                os.close(fd)
                with open(CROP_PATH_FILE, "w") as f:
                    f.write(path)
                return
        except Exception as exc:
            log.warning(f"Crop save failed: {exc}")
        try:
            os.close(fd)
        except Exception:
            pass
        try:
            os.unlink(path)
        except Exception:
            pass

    # ── Announce detections ───────────────────────────────────────────────────
    def announce(self, detections, frame, img_w, img_h):
        now = time.time()
        silence = self.settings.get("silence_timer_duration", 5.0)
        if now - self.last_announcement_time < silence:
            return
        self.last_announcement_time = now

        persons = [d for d in detections if d["label"] == "person"]
        best_person = max(persons, key=lambda d: d["confidence"]) if persons else None

        if self.client_connected_val.value:
            msg = json.dumps({"type": "environment", "detections": detections})
            self.tx_queue.put(("TX", msg))

            if best_person:
                self.tx_queue.put(("TRIGGER", "1"))
                self.save_crop(frame, best_person["box"], img_w, img_h)
        else:
            # Standalone TTS
            if best_person:
                self.speak(f"Person detected {best_person['proximity']} to the {best_person['direction']}.")
            else:
                top = max(detections, key=lambda d: d["confidence"])
                self.speak(f"{top['label']} detected {top['proximity']} to the {top['direction']}.")

    # ── Main loop ─────────────────────────────────────────────────────────────
    def run(self):
        log.info("Inference engine started")
        while True:
            try:
                self._run_iteration()
            except Exception as exc:
                log.error(f"Inference loop error: {exc}", exc_info=True)
                self.tx_queue.put(("ERROR", err_payload(E.GENERAL, str(exc))))
                time.sleep(1.0)

    def _run_iteration(self):
        self.check_settings()

        # Drain RX commands
        while not self.rx_queue.empty():
            try:
                cmd_type, cmd = self.rx_queue.get_nowait()
                if cmd_type == "RECALIBRATE":
                    self.recalibrate(cmd.get("target", "exposure"))
                elif cmd_type == "RESET_MOTION_BASELINE":
                    self.prev_frame = None
                    log.info("Motion baseline reset by command")
                elif cmd_type == "SET_LANGUAGE":
                    update_settings({"language": cmd.get("language", "en")})
                    self.settings = get_settings()
                elif cmd_type == "OTA_READY":
                    # Write signal file so bootstrap.py can pick it up and apply OTA
                    signal_path = os.path.join(CONFIG_DIR, "ota_signal.json")
                    try:
                        with open(signal_path, "w") as _sf:
                            json.dump({"ts": int(time.time())}, _sf)
                        log.info("OTA signal file written — bootstrap will apply update")
                    except Exception as _e:
                        log.error(f"Failed to write OTA signal: {_e}")
            except Exception:
                pass

        if not self.settings.get("inference_running", True) or not self.interpreter:
            time.sleep(0.5)
            return

        # Deep sleep
        idle = time.time() - self.last_motion_time
        threshold = self.settings.get("deep_sleep_threshold", 30.0)
        if idle > threshold:
            if not self.deep_sleep_active:
                self.deep_sleep_active = True
                log.info(f"Deep sleep — idle {idle:.0f}s")
            time.sleep(2.0)
            ret, frame = self.cap.read()
            if ret:
                self.has_motion(frame)
            return

        delay = self.settings.get("inference_delay", 0.05)
        ret, frame = self.cap.read()
        if not ret:
            self.tx_queue.put(("ERROR", err_payload(E.CAM_FAILED, "Camera read failed")))
            time.sleep(1.0)
            return
        if not self.has_motion(frame):
            time.sleep(delay)
            return

        img_h, img_w = frame.shape[:2]

        # Preprocess — avoid unnecessary copies
        resized = cv2.resize(frame, (640, 640), interpolation=cv2.INTER_LINEAR)
        rgb = cv2.cvtColor(resized, cv2.COLOR_BGR2RGB)
        input_data = np.expand_dims(rgb, axis=0)   # uint8, no float conversion needed

        self.interpreter.set_tensor(self.input_details[0]["index"], input_data)
        self.interpreter.invoke()

        boxes_raw     = self.interpreter.get_tensor(self.output_details[0]["index"])
        scores_raw    = self.interpreter.get_tensor(self.output_details[1]["index"])
        class_idx_raw = self.interpreter.get_tensor(self.output_details[2]["index"])

        detections = self.process_yolox_outputs(boxes_raw, scores_raw, class_idx_raw)
        if detections:
            self.announce(detections, frame, img_w, img_h)

        time.sleep(delay)


def run_inference_process(tx_queue, rx_queue, client_connected_val):
    InferenceEngineProcess(tx_queue, rx_queue, client_connected_val).run()


# ═══════════════════════════════════════════════════════════════════════════════
# Entry point (also called from bootstrap.py)
# ═══════════════════════════════════════════════════════════════════════════════
def start():
    tx_queue            = multiprocessing.Queue()
    rx_queue            = multiprocessing.Queue()
    client_connected    = multiprocessing.Value(ctypes.c_bool, False)

    p_ble = multiprocessing.Process(
        target=run_ble_process,
        args=(tx_queue, rx_queue, client_connected),
        name="BLEServer", daemon=True
    )
    p_inf = multiprocessing.Process(
        target=run_inference_process,
        args=(tx_queue, rx_queue, client_connected),
        name="Inference", daemon=True
    )

    p_ble.start()
    p_inf.start()

    try:
        p_ble.join()
        p_inf.join()
    except KeyboardInterrupt:
        p_ble.terminate()
        p_inf.terminate()


if __name__ == "__main__":
    start()