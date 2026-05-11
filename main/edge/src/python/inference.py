"""
EchoVision — inference.py
Camera + tflite inference loop. Communicates via named pipes only.

Deps (ALL zero compilation):
  ai-edge-litert       — Google pre-built aarch64 wheel (replaces tflite-runtime)
  opencv-python-headless — manylinux aarch64 wheel
  numpy                — manylinux aarch64 wheel
  python3-gpiozero     — APT system package (apt: zero compilation)
  python3-lgpio        — APT system package (backend for gpiozero)
"""
import argparse, cv2, gc, json, logging, os, select, time
import numpy as np
from ai_edge_litert.interpreter import Interpreter

logging.basicConfig(level=logging.INFO, format="%(asctime)s [inference] %(message)s")
log = logging.getLogger("inference")

# GPIO pins — DO NOT use PWM pins 12/13/18/19 (reserved for snd_bcm2835 audio)
PIN_VOL_UP, PIN_VOL_DN, PIN_PAIR = 23, 24, 25

DEFAULT = dict(
    inference_model="yolox", inference_delay=0.05, volume=50,
    inference_running=True, silence_timer_duration=5.0,
    language="en", deep_sleep_threshold=30.0,
)

def parse_args():
    p = argparse.ArgumentParser()
    for a in ("--detections", "--commands", "--tts", "--config", "--pairing"):
        p.add_argument(a, required=True)
    return p.parse_args()


class InferenceEngine:
    def __init__(self, a):
        self.a = a
        self.sf = os.path.join(a.config, "settings.json")
        self.settings = self._load()
        self.smtime = 0.0
        self.interpreter = None
        self.input_details = []
        self.output_details = []
        self.labels = []
        self._load_model()
        self.cap = cv2.VideoCapture(0)
        self.cap.set(cv2.CAP_PROP_FRAME_WIDTH, 640)
        self.cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 480)
        self.cap.set(cv2.CAP_PROP_FPS, 30)
        self.prev_frame = None
        self.last_announce = 0.0
        self.last_motion = time.time()
        self.deep_sleep = False
        self.android_connected = False
        self._setup_gpio()
        # Ensure pipes exist (mkfifo) if running standalone
        for p in (a.detections, a.tts, a.commands):
            dirname = os.path.dirname(p)
            if dirname and not os.path.exists(dirname):
                os.makedirs(dirname, exist_ok=True)
            if not os.path.exists(p):
                try: os.mkfifo(p)
                except FileExistsError: pass

        # Pipes — keep write-end of detections open so BLE reader never gets EOF
        # Open with O_RDWR to avoid blocking and seekability checks
        self._det_w = os.fdopen(os.open(a.detections, os.O_RDWR), "w")
        self._tts_w = os.fdopen(os.open(a.tts, os.O_RDWR), "w")
        self._cmd_fd = os.open(a.commands, os.O_RDONLY | os.O_NONBLOCK)

    # ── Settings ───────────────────────────────────────────────────────────────
    def _load(self):
        try:
            with open(self.sf) as f:
                return {**DEFAULT, **json.load(f)}
        except Exception:
            return dict(DEFAULT)

    def _save(self, patch):
        s = self._load(); s.update(patch)
        with open(self.sf, "w") as f:
            json.dump(s, f, indent=2)
        self.settings = s

    def _check_settings(self):
        try:
            mt = os.path.getmtime(self.sf)
            if mt > self.smtime:
                self.smtime = mt
                new = self._load()
                if new.get("inference_model") != self.settings.get("inference_model"):
                    self.settings = new; self._load_model()
                else:
                    self.settings = new
        except Exception:
            pass

    # ── GPIO ───────────────────────────────────────────────────────────────────
    def _setup_gpio(self):
        try:
            from gpiozero import Button
            self._btn_u = Button(PIN_VOL_UP)
            self._btn_d = Button(PIN_VOL_DN)
            self._btn_p = Button(PIN_PAIR)
            self._btn_u.when_pressed = lambda: self._set_vol(min(100, self.settings["volume"] + 10))
            self._btn_d.when_pressed = lambda: self._set_vol(max(0,   self.settings["volume"] - 10))
            self._btn_p.when_pressed = self._trigger_pair
        except Exception as e:
            log.warning(f"GPIO unavailable: {e}")

    def _set_vol(self, v):
        self._save({"volume": v})
        os.system(f"amixer -q sset PCM {v}% 2>/dev/null")

    def _trigger_pair(self):
        """Physical button press: trigger a full BT reset so any device can pair fresh."""
        try:
            with open("/tmp/echovision/bt_reset.trigger", "w") as f:
                f.write("reset\n")
            log.info("BT reset trigger written (button pressed)")
        except Exception:
            pass

    # ── Model ──────────────────────────────────────────────────────────────────
    def _load_model(self):
        name = self.settings.get("inference_model", "yolox")
        base = os.path.dirname(os.path.abspath(__file__))
        mp = os.path.join(base, "../../models", name, f"{name}.tflite")
        lp = os.path.join(base, "../../models", name, "labels.txt")
        try:
            with open(lp) as f:
                self.labels = [l.strip() for l in f if l.strip()]
        except Exception:
            self.labels = [str(i) for i in range(100)]
        try:
            if self.interpreter:
                del self.interpreter; gc.collect()
            self.interpreter = Interpreter(model_path=mp)
            self.interpreter.allocate_tensors()
            self.input_details  = self.interpreter.get_input_details()
            self.output_details = self.interpreter.get_output_details()
            log.info(f"Model loaded: {name}")
        except Exception as e:
            log.error(f"Model load failed: {e}")
            self.interpreter = None

    # ── Commands from BLE ──────────────────────────────────────────────────────
    def _drain_cmds(self):
        try:
            if not select.select([self._cmd_fd], [], [], 0)[0]:
                return
            data = os.read(self._cmd_fd, 4096).decode("utf-8", errors="ignore")
            for line in data.strip().splitlines():
                try:
                    cmd = json.loads(line)
                    action = cmd.get("action", "")
                    if action == "update_settings":
                        self._save(cmd.get("data", {}))
                    elif action in ("recalibrate", "reset_motion_baseline"):
                        self.prev_frame = None
                    elif action == "set_language":
                        self._save({"language": cmd.get("language", "en")})
                    elif action == "set_connected":
                        self.android_connected = cmd.get("connected", False)
                except Exception:
                    pass
        except Exception:
            pass

    # ── Motion ─────────────────────────────────────────────────────────────────
    def _motion(self, frame):
        gray = cv2.GaussianBlur(cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY), (21, 21), 0)
        if self.prev_frame is None:
            self.prev_frame = gray; return True
        delta = cv2.absdiff(self.prev_frame, gray)
        score = float(np.sum(cv2.threshold(delta, 25, 255, cv2.THRESH_BINARY)[1]))
        self.prev_frame = gray
        if score > 8000:
            self.last_motion = time.time()
            self.deep_sleep = False
            return True
        return False

    # ── YOLOX post-process ─────────────────────────────────────────────────────
    @staticmethod
    def _deq(tensor, qp):
        s = qp.get("scales", [qp.get("scale", 1.0)])[0]
        z = qp.get("zero_points", [qp.get("zero_point", 0)])[0]
        return (tensor.astype(np.float32) - z) * s

    def _postprocess(self, boxes_r, scores_r, cls_r):
        boxes  = self._deq(boxes_r,  self.output_details[0]["quantization_parameters"])[0]
        scores = self._deq(scores_r, self.output_details[1]["quantization_parameters"])[0]
        cls    = cls_r[0].astype(np.int32)
        out = []
        for i in range(len(scores)):
            sc = float(scores[i])
            if sc < 0.45: continue
            cid = int(cls[i])
            label = self.labels[cid] if cid < len(self.labels) else "unknown"
            cx, cy, w, h = boxes[i]
            xmin = max(0.0, (cx - w/2) / 640.0)
            xmax = min(1.0, (cx + w/2) / 640.0)
            ymin = max(0.0, (cy - h/2) / 640.0)
            ymax = min(1.0, (cy + h/2) / 640.0)
            if xmax <= xmin or ymax <= ymin: continue
            bh = ymax - ymin; cx_n = xmin + (xmax - xmin) / 2
            dir_ = "left" if cx_n < 0.33 else ("right" if cx_n > 0.67 else "center")
            prox = "very close" if bh > 0.5 else ("close" if bh > 0.3 else ("near" if bh > 0.15 else "far"))
            out.append(dict(label=label, direction=dir_, proximity=prox,
                            confidence=round(sc, 3),
                            box=[round(ymin,3), round(xmin,3), round(ymax,3), round(xmax,3)]))
        return out

    # ── Announce ───────────────────────────────────────────────────────────────
    def _announce(self, dets):
        now = time.time()
        if now - self.last_announce < self.settings.get("silence_timer_duration", 5.0):
            return
        self.last_announce = now
        # Send detections to BLE server regardless of connection state
        try:
            self._det_w.write(json.dumps({"type": "environment", "detections": dets}) + "\n")
            self._det_w.flush()
        except Exception as e:
            log.warning(f"det pipe write: {e}")
        # Standalone TTS only when Android is NOT connected
        if not self.android_connected:
            persons = [d for d in dets if d["label"] == "person"]
            if persons:
                best = max(persons, key=lambda d: d["confidence"])
                self._tts(f"Person detected {best['proximity']} to the {best['direction']}")
            elif dets:
                top = max(dets, key=lambda d: d["confidence"])
                self._tts(f"{top['label']} detected {top['proximity']} to the {top['direction']}")

    def _tts(self, text):
        try:
            self._tts_w.write(text + "\n"); self._tts_w.flush()
        except Exception:
            pass

    # ── Main loop ──────────────────────────────────────────────────────────────
    def run(self):
        log.info("Inference engine started")
        while True:
            try:
                self._step()
            except Exception as e:
                log.error(f"Step error: {e}", exc_info=True); time.sleep(1.0)

    def _step(self):
        self._check_settings(); self._drain_cmds()
        if not self.settings.get("inference_running", True) or not self.interpreter:
            time.sleep(0.5); return
        idle = time.time() - self.last_motion
        if idle > self.settings.get("deep_sleep_threshold", 30.0):
            if not self.deep_sleep:
                self.deep_sleep = True
                log.info(f"Deep sleep — idle {idle:.0f}s")
            time.sleep(2.0)
            ret, frame = self.cap.read()
            if ret: self._motion(frame)
            return
        delay = self.settings.get("inference_delay", 0.05)
        ret, frame = self.cap.read()
        if not ret: time.sleep(1.0); return
        if not self._motion(frame): time.sleep(delay); return
        inp = np.expand_dims(cv2.cvtColor(cv2.resize(frame, (640, 640)), cv2.COLOR_BGR2RGB), 0)
        self.interpreter.set_tensor(self.input_details[0]["index"], inp)
        self.interpreter.invoke()
        dets = self._postprocess(
            self.interpreter.get_tensor(self.output_details[0]["index"]),
            self.interpreter.get_tensor(self.output_details[1]["index"]),
            self.interpreter.get_tensor(self.output_details[2]["index"]),
        )
        if dets:
            log.info(f"Detections: {[d['label'] for d in dets]}")
            self._announce(dets)
        time.sleep(delay)


if __name__ == "__main__":
    InferenceEngine(parse_args()).run()
