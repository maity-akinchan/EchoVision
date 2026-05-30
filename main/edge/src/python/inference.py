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
import argparse, cv2, gc, json, logging, os, select, time, threading, subprocess
from collections import deque
import numpy as np
from ai_edge_litert.interpreter import Interpreter

logging.basicConfig(level=logging.INFO, format="%(asctime)s [inference] %(message)s")
log = logging.getLogger("inference")

# GPIO pins — DO NOT use PWM pins 12/13/18/19 (reserved for snd_bcm2835 audio)
PIN_VOL_UP, PIN_VOL_DN, PIN_PAIR = 23, 24, 25

DEFAULT = dict(
    inference_model="yolo11n_float16", inference_delay=0.05, volume=50,
    inference_running=True, silence_timer_duration=5.0,
    language="en", deep_sleep_threshold=30.0, live_stream=False,
    motion_threshold=0.01,
    scene_change_threshold=0.35,
    scene_change_cooldown=5.0,
    baseline_update_interval=10.0,
    motion_res_width=160,
    motion_res_height=90,
    consecutive_frames_required=3,
)

# High-priority COCO classes that bypass silence timer
# traffic light = 9, stop sign = 11  (0-indexed COCO)
HIGH_PRIORITY_LABELS = {"traffic light", "stop sign"}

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
        self._model_error = ""
        self.input_details = []
        self.output_details = []
        self.labels = []
        self.model_name = self.settings.get("inference_model", "yolo11n_float16")
        self._load_model()
        self._reinit_count = 0
        self._last_reinit = 0.0
        self.cap = self._open_camera()
        self._stream_sock = None  # TCP socket for Wi-Fi Direct streaming
        self.prev_frame = None
        self.last_announce = 0.0
        self.last_motion = time.time()
        self.deep_sleep = False
        self.android_connected = False
        # BUG 1 FIX: Track whether we've ever announced since startup.
        # Always announce the very first detection regardless of motion gate.
        self._first_detection_announced = False
        # BUG 1 FIX: Periodic forced check counter — bypass motion gate every
        # N seconds to catch static scenes (e.g., person standing still).
        self._last_forced_check = time.time()
        self._forced_check_interval = 10.0  # seconds
        # Live stream: last frame send time
        self._last_stream_frame = 0.0
        self._stream_host = self.settings.get("stream_host", "192.168.49.1")
        self._stream_port = self.settings.get("stream_port", 8989)
        self._last_stream_connect_attempt = 0.0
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

        # Camera Pipeline (Threaded acquisition)
        self._frame_buffer = deque(maxlen=1)
        self._cam_running = True
        self._cam_thread = threading.Thread(target=self._camera_worker, daemon=True)
        self._cam_thread.start()

        # Scene Understanding state
        self.scene_baseline_frame = None
        self.consecutive_scene_frames = 0
        self.scene_id = 0
        self.last_scene_change = 0.0

        # Auto-OCR state
        self._auto_ocr_frame_counter = 0
        self._last_auto_ocr_ts = 0.0
        self._auto_ocr_cooldown = 10.0  # seconds between auto-OCR triggers

    def _camera_worker(self):
        """Dedicated camera acquisition thread with exponential backoff on failure."""
        log.info("Camera worker thread started")
        while self._cam_running:
            try:
                ret, frame = self.cap.read()
                if ret and frame is not None and frame.size > 0:
                    # Rotate 90° clockwise (right) to correct physical camera mounting
                    frame = cv2.rotate(frame, cv2.ROTATE_90_CLOCKWISE)
                    self._frame_buffer.append((time.time(), frame))
                    # Reset consecutive failure counter on success
                    if hasattr(self, '_cam_failures') and self._cam_failures > 0:
                        self._cam_failures = 0
                else:
                    time.sleep(0.01)
            except cv2.error as e:
                log.warning(f"cap.read() cv2.error in worker: {e}")
                self._cam_failures = getattr(self, '_cam_failures', 0) + 1
                self._reinit_camera()
            except Exception as e:
                log.warning(f"Camera worker error: {e}")
                time.sleep(0.1)
        log.info("Camera worker thread stopped")

    # ── Settings ───────────────────────────────────────────────────────────────
    def _load(self):
        try:
            with open(self.sf) as f:
                return {**DEFAULT, **json.load(f)}
        except Exception:
            return dict(DEFAULT)

    def _save(self, patch):
        s = self._load(); s.update(patch)
        try:
            with open(self.sf, "w") as f:
                json.dump(s, f, indent=2)
        except Exception as e:
            log.warning(f"Settings save failed: {e}")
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
        try:
            subprocess.run(["amixer", "-q", "sset", "PCM", f"{v}%"], check=False)
        except Exception as e:
            log.warning(f"Failed to set volume: {e}")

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
        name = self.settings.get("inference_model", "yolo11n_float16")
        self.model_name = name
        base = os.path.dirname(os.path.abspath(__file__))

        # Current deployments use /home/pi/echovision/models. Older images used
        # edge/models/<model>/, so keep those as fallback locations.
        flat_models_dir = os.path.abspath(os.path.join(base, "../../../models"))
        legacy_models_dir = os.path.abspath(os.path.join(base, "../../models"))
        model_candidates = [
            os.path.join(flat_models_dir, f"{name}.tflite"),
            os.path.join(legacy_models_dir, name, f"{name}.tflite"),
            os.path.join(legacy_models_dir, f"{name}-tflite-float", f"{name}.tflite"),
        ]
        label_candidates = [
            os.path.join(flat_models_dir, f"{name}_labels.txt"),
            os.path.join(legacy_models_dir, name, "labels.txt"),
            os.path.join(legacy_models_dir, f"{name}-tflite-float", "labels.txt"),
            os.path.join(flat_models_dir, "yolox_labels.txt"),
            os.path.join(legacy_models_dir, "yolox", "labels.txt"),
        ]

        mp = next((p for p in model_candidates if os.path.exists(p)), model_candidates[0])
        lp = next((p for p in label_candidates if os.path.exists(p)), label_candidates[0])
        try:
            with open(lp) as f:
                self.labels = [l.strip() for l in f if l.strip()]
                log.info(f"Labels loaded: {lp} ({len(self.labels)} labels)")
        except Exception as e:
            log.warning(f"Labels load failed for {name}: {e}; using numeric labels")
            self.labels = [str(i) for i in range(1001)]
        try:
            if not os.path.exists(mp):
                raise FileNotFoundError(
                    f"{mp} not found. Tried: {', '.join(model_candidates)}"
                )
            size = os.path.getsize(mp)
            if size <= 0:
                raise ValueError(f"{mp} is empty")
            if self.interpreter:
                del self.interpreter; gc.collect()
            self.interpreter = Interpreter(model_path=mp)
            self.interpreter.allocate_tensors()
            self.input_details  = self.interpreter.get_input_details()
            self.output_details = self.interpreter.get_output_details()
            self._model_error = ""

            # Dynamic shape analysis
            self.input_shape = self.input_details[0]["shape"]
            self.input_height = int(self.input_shape[1])
            self.input_width = int(self.input_shape[2])
            self.input_dtype = self.input_details[0]["dtype"]
            self.is_float_input = (self.input_dtype == np.float32)

            num_outputs = len(self.output_details)
            self.is_classifier = False
            self.is_modern_yolo = False
            self.is_general_detector = False

            if num_outputs == 1:
                out_shape = self.output_details[0]["shape"]
                if len(out_shape) == 2:
                    self.is_classifier = True
                elif len(out_shape) == 3:
                    self.is_modern_yolo = True
            elif num_outputs >= 3:
                self.is_general_detector = True

            log.info(
                f"Model loaded: {name} ({mp}, {size} bytes, width={self.input_width}, height={self.input_height}, "
                f"is_float={self.is_float_input}, classifier={self.is_classifier}, modern_yolo={self.is_modern_yolo}, "
                f"general_detector={self.is_general_detector})"
            )
        except Exception as e:
            self._model_error = f"{type(e).__name__}: {e}"
            log.error(f"Model load failed for {name}: {self._model_error}")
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
                    elif action == "capture_ocr_frame":
                        self._capture_ocr_frame()
                    elif action == "capture_doc_scan_frame":
                        self._capture_doc_scan_frame()
                except Exception:
                    pass
        except Exception:
            pass

    # ── OCR frame capture (on-demand, sent to Android for ML Kit processing) ──
    def _capture_ocr_frame(self):
        """Capture a high-res frame and save for P2P transfer to Android.
        Upscales the frame 2× before saving to improve ML Kit text detection on
        small/fine text (product labels, form fields, street signs, etc.).
        Uses the threaded frame buffer to avoid race conditions with cap.read().
        """
        try:
            if not self._frame_buffer:
                log.warning("OCR capture failed: no frame in buffer")
                return
            _, frame = self._frame_buffer[0]
            # 2.0× upscale: improves ML Kit accuracy for fine print
            h, w = frame.shape[:2]
            if w < 1600:
                frame = cv2.resize(frame, (int(w * 2.0), int(h * 2.0)), interpolation=cv2.INTER_LINEAR)
            ocr_dir = "/tmp/echovision"
            os.makedirs(ocr_dir, exist_ok=True)
            path = os.path.join(ocr_dir, "ocr_frame.jpg")
            cv2.imwrite(path, frame, [cv2.IMWRITE_JPEG_QUALITY, 95])
            # Write path file for p2p_bridge to pick up
            with open("/tmp/.ev_crop_path", "w") as f:
                f.write(path)
            log.info(f"OCR frame saved: {path}")
            # Notify ble_server to trigger Android to open the receiver
            try:
                self._det_w.write(json.dumps({"type": "ocr_ready"}) + "\n")
                self._det_w.flush()
            except Exception as e:
                log.warning(f"ocr_ready notify failed: {e}")
        except Exception as e:
            log.error(f"OCR capture error: {e}")

    def _capture_doc_scan_frame(self):
        """Capture a high-quality frame for document scanning.
        Similar to OCR but uses trigger '4' (doc_scan_ready) and higher JPEG quality.
        """
        try:
            if not self._frame_buffer:
                log.warning("Doc scan capture failed: no frame in buffer")
                return
            _, frame = self._frame_buffer[0]
            # 2.0× upscale using fast linear interpolation to prevent Pi CPU crashes
            h, w = frame.shape[:2]
            if w < 1600:
                frame = cv2.resize(frame, (w * 2, h * 2), interpolation=cv2.INTER_LINEAR)
            
            doc_dir = "/tmp/echovision"
            os.makedirs(doc_dir, exist_ok=True)
            path = os.path.join(doc_dir, "doc_scan_frame.jpg")
            cv2.imwrite(path, frame, [cv2.IMWRITE_JPEG_QUALITY, 95])
            with open("/tmp/.ev_crop_path", "w") as f:
                f.write(path)
            log.info(f"Doc scan frame saved: {path}")
            try:
                self._det_w.write(json.dumps({"type": "doc_scan_ready"}) + "\n")
                self._det_w.flush()
            except Exception as e:
                log.warning(f"doc_scan_ready notify failed: {e}")
        except Exception as e:
            log.error(f"Doc scan capture error: {e}")

    def _auto_ocr_capture(self, frame):
        """Auto-OCR: save frame and signal Android with trigger '3' for automatic text detection.
        Unlike manual OCR (trigger '2'), this is silently fired every N-th frame when auto-OCR is enabled.
        """
        try:
            ocr_dir = "/tmp/echovision"
            os.makedirs(ocr_dir, exist_ok=True)
            path = os.path.join(ocr_dir, "ocr_frame.jpg")
            cv2.imwrite(path, frame, [cv2.IMWRITE_JPEG_QUALITY, 85])
            with open("/tmp/.ev_crop_path", "w") as f:
                f.write(path)
            # Signal BLE server with auto-OCR type
            try:
                self._det_w.write(json.dumps({"type": "auto_ocr_ready"}) + "\n")
                self._det_w.flush()
            except Exception as e:
                log.debug(f"auto_ocr_ready notify failed: {e}")
            log.debug(f"Auto-OCR frame captured")
        except Exception as e:
            log.debug(f"Auto-OCR capture error: {e}")

    # ── Motion ─────────────────────────────────────────────────────────────────
    def _ssim(self, img1, img2):
        """Compute structural similarity index between two images.

        Optimized for edge:
        - Uses float32 instead of float64 (approx 2x speedup on ARM/x86)
        - Uses direct multiplication instead of **2 exponentiation
        """
        C1 = 6.5025
        C2 = 58.5225
        
        # Use float32 for 2.5x speedup over float64 without sacrificing precision for motion detection
        img1 = img1.astype(np.float32)
        img2 = img2.astype(np.float32)
        
        mu1 = cv2.GaussianBlur(img1, (11, 11), 1.5)
        mu2 = cv2.GaussianBlur(img2, (11, 11), 1.5)
        
        mu1_sq = mu1 * mu1
        mu2_sq = mu2 * mu2
        mu1_mu2 = mu1 * mu2
        
        # Avoid expensive **2 exponentiation
        sigma1_sq = cv2.GaussianBlur(img1 * img1, (11, 11), 1.5) - mu1_sq
        sigma2_sq = cv2.GaussianBlur(img2 * img2, (11, 11), 1.5) - mu2_sq
        sigma12 = cv2.GaussianBlur(img1 * img2, (11, 11), 1.5) - mu1_mu2
        
        ssim_map = ((2 * mu1_mu2 + C1) * (2 * sigma12 + C2)) / ((mu1_sq + mu2_sq + C1) * (sigma1_sq + sigma2_sq + C2))
        return np.mean(ssim_map)

    def _motion(self, frame):
        """Analyze motion and scene changes using downscaled frames and SSIM."""
        # 1. Downscale for efficiency - reordered to resize before cvtColor (~3x speedup)
        w = self.settings.get("motion_res_width", 160)
        h = self.settings.get("motion_res_height", 90)
        small_bgr = cv2.resize(frame, (w, h))
        small = cv2.cvtColor(small_bgr, cv2.COLOR_BGR2GRAY)
        small = cv2.GaussianBlur(small, (5, 5), 0)
        
        if self.prev_frame is None:
            self.prev_frame = small
            self.scene_baseline_frame = small
            return True
            
        # 2. Motion Detection (Short-term)
        sim_motion = self._ssim(self.prev_frame, small)
        motion_score = 1.0 - sim_motion
        
        self.prev_frame = small
        
        # Update motion state
        motion_threshold = self.settings.get("motion_threshold", 0.01)
        if motion_score > motion_threshold:
            self.last_motion = time.time()
            self.deep_sleep = False
            
        # 3. Scene Change Detection (Long-term)
        sim_scene = self._ssim(self.scene_baseline_frame, small)
        scene_score = 1.0 - sim_scene
        
        scene_change_threshold = self.settings.get("scene_change_threshold", 0.35)
        cooldown = self.settings.get("scene_change_cooldown", 5.0)
        now = time.time()
        
        if scene_score > scene_change_threshold:
            self.consecutive_scene_frames += 1
            frames_required = self.settings.get("consecutive_frames_required", 3)
            
            if self.consecutive_scene_frames >= frames_required and (now - self.last_scene_change) > cooldown:
                log.info(f"Scene change detected (score: {scene_score:.2f})")
                self.scene_id += 1
                self.last_scene_change = now
                self._first_detection_announced = False
                self.scene_baseline_frame = small # Update baseline to new scene
                self.consecutive_scene_frames = 0
                
                # Notify Android
                try:
                    msg = {
                        "type": "scene_moved",
                        "scene_id": self.scene_id,
                        "timestamp": int(now),
                        "motion_score": round(motion_score, 3),
                        "scene_score": round(scene_score, 3)
                    }
                    self._det_w.write(json.dumps(msg) + "\n")
                    self._det_w.flush()
                except Exception:
                    pass
        else:
            self.consecutive_scene_frames = 0
            
            # Slowly update baseline if scene is stable
            if now - self.last_scene_change > self.settings.get("baseline_update_interval", 10.0):
                 self.scene_baseline_frame = small
                 self.last_scene_change = now
                 
        return motion_score > motion_threshold

    # ── TFLite Dequantization Helper ──────────────────────────────────────────
    def _deq_tensor(self, tensor, detail):
        if detail.get("dtype") == np.float32:
            return tensor
        qp = detail.get("quantization_parameters", {})
        if not qp:
            return tensor.astype(np.float32)
        s = qp.get("scales", [qp.get("scale", 1.0)])[0]
        z = qp.get("zero_points", [qp.get("zero_point", 0)])[0]
        return (tensor.astype(np.float32) - z) * s

    # ── NumPy NMS Helper for Modern YOLO ──────────────────────────────────────
    @staticmethod
    def _numpy_nms(boxes, confidences, class_ids, iou_threshold=0.45):
        keep = []
        unique_classes = np.unique(class_ids)
        for c in unique_classes:
            idxs = np.where(class_ids == c)[0]
            idxs = idxs[np.argsort(confidences[idxs])[::-1]]
            while len(idxs) > 0:
                best_idx = idxs[0]
                keep.append(best_idx)
                if len(idxs) == 1:
                    break
                ymin_best, xmin_best, ymax_best, xmax_best = boxes[best_idx]
                ymins, xmins, ymaxs, xmaxs = boxes[idxs[1:]].T
                
                int_ymin = np.maximum(ymin_best, ymins)
                int_xmin = np.maximum(xmin_best, xmins)
                int_ymax = np.minimum(ymax_best, ymaxs)
                int_xmax = np.minimum(xmax_best, xmaxs)
                
                int_h = np.maximum(0.0, int_ymax - int_ymin)
                int_w = np.maximum(0.0, int_xmax - int_xmin)
                int_area = int_h * int_w
                
                area_best = (ymax_best - ymin_best) * (xmax_best - xmin_best)
                areas = (ymaxs - ymins) * (xmaxs - xmins)
                union_area = area_best + areas - int_area
                
                ious = np.zeros_like(union_area)
                nonzero = union_area > 0.0
                ious[nonzero] = int_area[nonzero] / union_area[nonzero]
                
                idxs = idxs[1:][ious <= iou_threshold]
        return keep

    # ── Post-processors ───────────────────────────────────────────────────────
    def _postprocess_general_detector(self, boxes_r, scores_r, cls_r):
        boxes = self._deq_tensor(boxes_r, self.output_details[0])[0]
        scores = self._deq_tensor(scores_r, self.output_details[1])
        if len(scores.shape) > 1:
            scores = scores[0]
        cls = cls_r[0].astype(np.int32)
        
        out = []
        for i in range(len(scores)):
            sc = float(scores[i])
            if sc < 0.40: continue
            cid = int(cls[i])
            label = self.labels[cid] if cid < len(self.labels) else "unknown"
            
            raw_cx, raw_cy, raw_w, raw_h = boxes[i]
            is_pixel_space = (abs(raw_cx) > 1.0 or abs(raw_cy) > 1.0 or abs(raw_w) > 1.0 or abs(raw_h) > 1.0)
            
            cx = raw_cx / self.input_width if is_pixel_space else raw_cx
            cy = raw_cy / self.input_height if is_pixel_space else raw_cy
            w = raw_w / self.input_width if is_pixel_space else raw_w
            h = raw_h / self.input_height if is_pixel_space else raw_h
            
            xmin = max(0.0, cx - w/2)
            xmax = min(1.0, cx + w/2)
            ymin = max(0.0, cy - h/2)
            ymax = min(1.0, cy + h/2)
            
            if xmax <= xmin or ymax <= ymin: continue
            bh = ymax - ymin
            cx_n = xmin + (xmax - xmin) / 2
            dir_ = "left" if cx_n < 0.33 else ("right" if cx_n > 0.67 else "center")
            prox = "very close" if bh > 0.5 else ("close" if bh > 0.3 else ("near" if bh > 0.15 else "far"))
            out.append(dict(label=label, direction=dir_, proximity=prox,
                            confidence=round(sc, 3),
                            box=[round(ymin,3), round(xmin,3), round(ymax,3), round(xmax,3)]))
        return out

    def _postprocess_classifier(self, logits):
        """Classifier outputs [1, num_classes] → top-3 pseudo-detections."""
        probs = logits[0]
        exp_p = np.exp(probs - np.max(probs))
        probs = exp_p / exp_p.sum()
        top_idx = np.argsort(probs)[-3:][::-1]
        out = []
        for idx in top_idx:
            conf = float(probs[idx])
            if conf < 0.05:
                continue
            label = self.labels[idx] if idx < len(self.labels) else f"class_{idx}"
            out.append(dict(
                label=label, direction="center", proximity="unknown",
                confidence=round(conf, 3),
                box=[0.0, 0.0, 1.0, 1.0]
            ))
        return out

    # ── Traffic light color heuristic ──────────────────────────────────────────
    @staticmethod
    def _guess_traffic_light_color(frame, box):
        """Crop traffic light bbox and guess dominant light color (red/green/yellow).
        
        Strategy: check each vertical third of the bounding box independently.
        Red light lives in the top third, yellow in the middle, green in the bottom.
        The brightest region with V > 150 in that third wins.
        """
        try:
            h_f, w_f = frame.shape[:2]
            ymin, xmin, ymax, xmax = box
            y1 = int(ymin * h_f); y2 = int(ymax * h_f)
            x1 = int(xmin * w_f); x2 = int(xmax * w_f)
            crop = frame[y1:y2, x1:x2]
            if crop.size == 0 or (y2 - y1) < 9:
                return ""
            hsv = cv2.cvtColor(crop, cv2.COLOR_BGR2HSV)
            h_px = hsv.shape[0]
            t1 = h_px // 3
            t2 = (2 * h_px) // 3

            def zone_score(region):
                v = region[:, :, 2]
                mask = v > 150
                if mask.sum() < 5:
                    return None, 0
                hvals = region[:, :, 0][mask]
                med_h = float(np.median(hvals))
                score = int(mask.sum())
                return med_h, score

            zones = [
                ("red",    hsv[:t1, :, :]),
                ("yellow", hsv[t1:t2, :, :]),
                ("green",  hsv[t2:, :, :]),
            ]

            best_color = ""
            best_score = 0
            for name, region in zones:
                med_h, score = zone_score(region)
                if med_h is None or score <= best_score:
                    continue
                # HSV hue in OpenCV is 0-179
                if name == "red" and (med_h < 15 or med_h > 160):
                    best_score = score; best_color = "red"
                elif name == "yellow" and 15 <= med_h < 40:
                    best_score = score; best_color = "yellow"
                elif name == "green" and 40 <= med_h < 90:
                    best_score = score; best_color = "green"

            # Fallback: if zone heuristic fails, use global median
            if not best_color:
                v_ch = hsv[:, :, 2]
                bright = v_ch > 150
                if bright.sum() >= 10:
                    med = float(np.median(hsv[:, :, 0][bright]))
                    if med < 15 or med > 160:
                        best_color = "red"
                    elif 15 <= med < 40:
                        best_color = "yellow"
                    elif 40 <= med < 90:
                        best_color = "green"

        except Exception:
            pass
        return best_color

    # ── Announce ───────────────────────────────────────────────────────────────
    def _announce(self, dets, frame=None):
        now = time.time()

        # Send detections to BLE server regardless of connection state
        try:
            self._det_w.write(json.dumps({"type": "environment", "detections": dets, "has_frame": True}) + "\n")
            self._det_w.flush()
        except Exception as e:
            log.warning(f"det pipe write: {e}")

        # Save person crop for P2P face recognition transfer AND V2 full frame continuously
        if frame is not None:
            persons = [d for d in dets if d["label"] == "person" and "box" in d]
            if persons:
                self._save_person_crop(frame, persons[0])
            self._save_full_frame(frame)

        # BUG 1 FIX: Check for high-priority detections that bypass silence timer
        high_priority = [d for d in dets if d["label"] in HIGH_PRIORITY_LABELS]

        # BUG 1 FIX: Always announce first detection after startup
        is_first = not self._first_detection_announced
        is_high_priority = len(high_priority) > 0
        timer_expired = (now - self.last_announce) >= self.settings.get("silence_timer_duration", 5.0)

        if not (is_first or is_high_priority or timer_expired):
            return

        self.last_announce = now
        self._first_detection_announced = True

        # Enrich traffic light detections with color
        if frame is not None:
            for d in dets:
                if d["label"] == "traffic light" and "box" in d:
                    color = self._guess_traffic_light_color(frame, d["box"])
                    if color:
                        d["traffic_light_color"] = color

        # Object-detection speech is owned by the edge device. Android may add
        # face-recognition speech later, but it should not be required for basic
        # environment announcements.
        for d in high_priority:
            if d["label"] == "traffic light":
                color = d.get("traffic_light_color", "")
                color_str = f", {color}" if color else ""
                self._tts(f"Traffic light ahead{color_str}")
            elif d["label"] == "stop sign":
                self._tts(f"Stop sign to the {d['direction']}")

        # Normal announcements (skip if we already announced high-priority)
        if not high_priority:
            persons = [d for d in dets if d["label"] == "person"]
            if persons:
                best = max(persons, key=lambda d: d["confidence"])
                self._tts(f"Person detected {best['proximity']} to the {best['direction']}")
            elif dets:
                top = max(dets, key=lambda d: d["confidence"])
                self._tts(f"{top['label']} detected {top['proximity']} to the {top['direction']}")

    def _save_person_crop(self, frame: np.ndarray, det: dict) -> None:
        """Save a padded bounding-box crop of the detected person for P2P transfer.

        Uses the detection's normalised box [ymin, xmin, ymax, xmax] to extract
        just the person region.  A 15% padding is added on each side so that the
        face sits well within the crop — FaceRecognitionEngine on Android crops
        the upper 50 % of this image to isolate the head.
        """
        try:
            h, w = frame.shape[:2]
            ymin, xmin, ymax, xmax = det["box"]
            # Convert normalised coords → pixel coords
            x1 = int(xmin * w)
            y1 = int(ymin * h)
            x2 = int(xmax * w)
            y2 = int(ymax * h)
            # Add 15 % padding so the face is not clipped at the top edge
            pad_x = int((x2 - x1) * 0.15)
            pad_y = int((y2 - y1) * 0.15)
            x1 = max(0, x1 - pad_x)
            y1 = max(0, y1 - pad_y)
            x2 = min(w, x2 + pad_x)
            y2 = min(h, y2 + pad_y)
            crop = frame[y1:y2, x1:x2]
            if crop.size == 0:
                log.debug("Crop save skipped: empty crop region")
                return
            os.makedirs("/tmp/echovision", exist_ok=True)
            path = "/tmp/echovision/person_crop.jpg"
            cv2.imwrite(path, crop, [cv2.IMWRITE_JPEG_QUALITY, 85])
            with open("/tmp/.ev_crop_path", "w") as f:
                f.write(path)
            log.debug(f"Person crop saved ({x2-x1}×{y2-y1}px) → {path}")
        except Exception as e:
            log.debug(f"Crop save error: {e}")

    def _save_full_frame(self, frame: np.ndarray) -> None:
        """Save the full inference frame for Android's unified pipeline.
        Android uses this for simultaneous face recognition + OCR + scene understanding."""
        try:
            os.makedirs("/tmp/echovision", exist_ok=True)
            path = "/tmp/echovision/full_frame.jpg"
            cv2.imwrite(path, frame, [cv2.IMWRITE_JPEG_QUALITY, 75])
            # Write to a separate path file so p2p_bridge knows it's a full frame
            with open("/tmp/.ev_full_frame_path", "w") as f:
                f.write(path)
        except Exception as e:
            log.debug(f"Full frame save error: {e}")

    def _tts(self, text):
        try:
            self._tts_w.write(text + "\n"); self._tts_w.flush()
        except Exception:
            pass

    # ── Safe camera read ───────────────────────────────────────────────────────
    def _safe_read(self, retries: int = 3):
        """Read the latest frame from the shared buffer."""
        for _ in range(retries):
            if self._frame_buffer:
                ts, frame = self._frame_buffer[0]
                age = time.time() - ts
                if age > 5.0:
                    log.warning(f"Frame is stale ({age:.1f}s old). Camera worker might be stuck or failing.")
                return True, frame
            time.sleep(0.1)
        return False, None

    @staticmethod
    def _open_camera():
        """Open the camera WITHOUT cap.set() — libcamerify manages resolution
        internally and cap.set() corrupts its buffer layout, causing
        'Bad new number of rows in reshape' on the next cap.read().
        Resolution is controlled via LIBCAMERA_WIDTH/HEIGHT env vars
        (set by environment or bootstrap.sh) or defaults to the sensor's preferred mode."""
        cap = cv2.VideoCapture(0, cv2.CAP_V4L2)
        
        # Request a widescreen resolution for maximum peripheral vision. 
        # If the camera doesn't support exactly 1280x720, it will pick the closest supported wide mode.
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, 1280)
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 720)
        
        if not cap.isOpened():
            log.warning("Camera open failed, retrying with default backend…")
            cap = cv2.VideoCapture(0)
            cap.set(cv2.CAP_PROP_FRAME_WIDTH, 1280)
            cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 720)
            
        # Warm-up: libcamerify needs a few frames to stabilize
        time.sleep(1.5)
        for _ in range(10):
            try:
                cap.read()
            except Exception:
                pass
            time.sleep(0.05)
        log.info("Camera opened and warmed up")
        return cap

    def _reinit_camera(self):
        """Release and reopen VideoCapture with exponential backoff."""
        self._reinit_count += 1
        # Exponential backoff: 2s, 4s, 8s, max 30s
        backoff = min(30.0, 2.0 * (2 ** min(self._reinit_count - 1, 4)))
        log.info(f"Reinitializing camera (attempt {self._reinit_count}, backoff {backoff:.0f}s)…")
        try:
            self.cap.release()
        except Exception:
            pass
        time.sleep(backoff)
        self.cap = self._open_camera()
        log.info("Camera reinitialized")

    # ── Live Stream ────────────────────────────────────────────────────────────
    def _handle_live_stream(self):
        """Stream JPEG frames over TCP to Android's Wi-Fi Direct Group Owner.
        Protocol: [4-byte big-endian length][JPEG bytes] per frame.
        Target: ~8 fps over Wi-Fi Direct TCP (vs 2 fps over BLE)."""
        import socket, struct

        # Establish TCP connection on first call (or reconnect on failure)
        if self._stream_sock is None:
            now = time.time()
            if now - self._last_stream_connect_attempt < 3.0:
                return
            self._last_stream_connect_attempt = now
            host = self.settings.get("stream_host", self._stream_host)
            port = self._stream_port
            log.info(f"Connecting to stream receiver at {host}:{port}…")
            try:
                sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                sock.settimeout(1.0)
                sock.connect((host, port))
                self._stream_sock = sock
                log.info(f"Stream connected to {host}:{port}")
            except Exception as e:
                log.warning(f"Stream connect failed: {e} — retrying in 3s")
                return

        now = time.time()
        if now - self._last_stream_frame < 0.12:  # ~8 fps cap
            time.sleep(0.01)
            return

        ok, frame = self._safe_read(retries=2)
        if not ok:
            time.sleep(0.2)
            return

        self._last_stream_frame = now
        encode_ok, buf = cv2.imencode(".jpg", frame, [cv2.IMWRITE_JPEG_QUALITY, 50])
        if not encode_ok or buf is None:
            return

        data = buf.tobytes()
        try:
            self._stream_sock.sendall(struct.pack(">I", len(data)) + data)
        except Exception as e:
            log.warning(f"Stream send error: {e} — reconnecting")
            try: self._stream_sock.close()
            except Exception: pass
            self._stream_sock = None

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

        # Stream preview frames opportunistically without stealing the edge
        # inference/TTS loop. Connection failures are throttled in
        # _handle_live_stream so detections keep running even when Android's
        # preview receiver is not open.
        if self.settings.get("live_stream", False):
            self._handle_live_stream()
        elif self._stream_sock is not None:
            try: self._stream_sock.close()
            except Exception: pass
            self._stream_sock = None

        is_running = self.settings.get("inference_running", True)
        if not is_running or not self.interpreter:
            if not is_running:
                # Still sleep a tiny bit to prevent CPU pegging if live stream is off
                time.sleep(0.05)
                # DO NOT return here if we want the loop to continue at high speed for live stream
                return
            if not self.interpreter:
                now = time.time()
                if now - getattr(self, '_last_interp_err', 0) > 10.0:
                    detail = f" — {self._model_error}" if self._model_error else ""
                    log.error(f"Inference paused: interpreter not loaded{detail} (will suppress for 10s)")
                    self._last_interp_err = now
            time.sleep(0.5); return

        now = time.time()
        force_check = (now - self._last_forced_check) >= self._forced_check_interval
        idle = now - self.last_motion

        if idle > self.settings.get("deep_sleep_threshold", 30.0) and not force_check:
            if not self.deep_sleep:
                self.deep_sleep = True
                log.info(f"Deep sleep — idle {idle:.0f}s")
            time.sleep(2.0)
            ok, frame = self._safe_read(retries=1)
            if ok: self._motion(frame)
            return
            
        if force_check and self.deep_sleep:
            log.info("Waking up from deep sleep for forced check")
            self.deep_sleep = False

        delay = self.settings.get("inference_delay", 0.05)
        ok, frame = self._safe_read(retries=3)
        if not ok: 
            log.warning("Failed to read frame from camera worker")
            time.sleep(1.0); return

        motion_detected = self._motion(frame)
        
        if not motion_detected and self._first_detection_announced and not force_check:
            time.sleep(delay)
            return
            
        if force_check:
            self._last_forced_check = now
            log.debug("Performing forced check")

        # Dispatch to the correct model postprocessor
        if self.is_classifier:
            self._run_classifier(frame, delay)
        elif self.is_modern_yolo:
            self._run_modern_yolo(frame, delay)
        elif self.is_general_detector:
            self._run_general_detector(frame, delay)
        else:
            log.warning(f"Unknown model shape signature for {self.model_name}, falling back to general detector")
            self._run_general_detector(frame, delay)

        # ── Auto-OCR: capture frame every N-th inference cycle ─────────────
        if self.settings.get("auto_ocr_enabled", True):
            self._auto_ocr_frame_counter += 1
            interval = max(3, self.settings.get("ocr_scan_interval", 5))
            now_ocr = time.time()
            if (self._auto_ocr_frame_counter >= interval
                    and (now_ocr - self._last_auto_ocr_ts) > self._auto_ocr_cooldown):
                self._auto_ocr_frame_counter = 0
                self._last_auto_ocr_ts = now_ocr
                self._auto_ocr_capture(frame)

    def _run_general_detector(self, frame, delay):
        resized = cv2.resize(frame, (self.input_width, self.input_height))
        rgb = cv2.cvtColor(resized, cv2.COLOR_BGR2RGB)
        if self.is_float_input:
            inp = np.expand_dims(rgb.astype(np.float32) / 255.0, 0)
        else:
            inp = np.expand_dims(rgb.astype(self.input_dtype), 0)
            
        self.interpreter.set_tensor(self.input_details[0]["index"], inp)
        self.interpreter.invoke()
        
        boxes_r = self.interpreter.get_tensor(self.output_details[0]["index"])
        scores_r = self.interpreter.get_tensor(self.output_details[1]["index"])
        cls_r = self.interpreter.get_tensor(self.output_details[2]["index"])
        
        dets = self._postprocess_general_detector(boxes_r, scores_r, cls_r)
        if dets:
            log.info(f"Detections: {[d['label'] for d in dets]}")
            self._announce(dets, frame)
        time.sleep(delay)

    def _run_modern_yolo(self, frame, delay):
        resized = cv2.resize(frame, (self.input_width, self.input_height))
        rgb = cv2.cvtColor(resized, cv2.COLOR_BGR2RGB)
        if self.is_float_input:
            inp = np.expand_dims(rgb.astype(np.float32) / 255.0, 0)
        else:
            inp = np.expand_dims(rgb.astype(self.input_dtype), 0)
            
        self.interpreter.set_tensor(self.input_details[0]["index"], inp)
        self.interpreter.invoke()
        
        raw_output = self.interpreter.get_tensor(self.output_details[0]["index"])
        output = self._deq_tensor(raw_output, self.output_details[0])[0]
        output = output.T
        
        num_features = output.shape[1]
        
        boxes = output[:, 0:4]
        scores = output[:, 4:]
        
        class_ids = np.argmax(scores, axis=1)
        confidences = np.max(scores, axis=1)
        
        mask = confidences >= 0.40
        if not np.any(mask):
            time.sleep(delay)
            return
            
        boxes = boxes[mask]
        confidences = confidences[mask]
        class_ids = class_ids[mask]
        
        raw_cx, raw_cy, raw_w, raw_h = boxes[:, 0], boxes[:, 1], boxes[:, 2], boxes[:, 3]
        is_pixel_space = (np.any(raw_cx > 1.0) or np.any(raw_cy > 1.0) or np.any(raw_w > 1.0) or np.any(raw_h > 1.0))
        
        cx = raw_cx / self.input_width if is_pixel_space else raw_cx
        cy = raw_cy / self.input_height if is_pixel_space else raw_cy
        w = raw_w / self.input_width if is_pixel_space else raw_w
        h = raw_h / self.input_height if is_pixel_space else raw_h
        
        xmin = np.clip(cx - w / 2, 0.0, 1.0)
        xmax = np.clip(cx + w / 2, 0.0, 1.0)
        ymin = np.clip(cy - h / 2, 0.0, 1.0)
        ymax = np.clip(cy + h / 2, 0.0, 1.0)
        
        yxyx_boxes = np.stack([ymin, xmin, ymax, xmax], axis=1)
        
        keep_indices = self._numpy_nms(yxyx_boxes, confidences, class_ids)
        
        dets = []
        for idx in keep_indices:
            sc = confidences[idx]
            cid = class_ids[idx]
            label = self.labels[cid] if cid < len(self.labels) else "unknown"
            box = yxyx_boxes[idx]
            
            bh = box[2] - box[0]
            cx_n = box[1] + (box[3] - box[1]) / 2
            dir_ = "left" if cx_n < 0.33 else ("right" if cx_n > 0.67 else "center")
            prox = "very close" if bh > 0.5 else ("close" if bh > 0.3 else ("near" if bh > 0.15 else "far"))
            
            dets.append(dict(
                label=label, direction=dir_, proximity=prox,
                confidence=round(float(sc), 3),
                box=[round(float(box[0]), 3), round(float(box[1]), 3), round(float(box[2]), 3), round(float(box[3]), 3)]
            ))
            
        if dets:
            log.info(f"Detections: {[d['label'] for d in dets]}")
            self._announce(dets, frame)
        time.sleep(delay)

    def _run_classifier(self, frame, delay):
        resized = cv2.resize(frame, (self.input_width, self.input_height))
        if self.is_float_input:
            inp = np.expand_dims(resized.astype(np.float32) / 255.0, 0)
        else:
            inp = np.expand_dims(resized.astype(self.input_dtype), 0)
            
        self.interpreter.set_tensor(self.input_details[0]["index"], inp)
        self.interpreter.invoke()
        
        raw_output = self.interpreter.get_tensor(self.output_details[0]["index"])
        logits = self._deq_tensor(raw_output, self.output_details[0])
        
        dets = self._postprocess_classifier(logits)
        if dets:
            log.info(f"Classifications: {[d['label'] for d in dets]}")
            self._announce(dets)
        time.sleep(delay)


if __name__ == "__main__":
    InferenceEngine(parse_args()).run()
