"""
EchoVision — ble_server.py
BLE GATT server. Reads detections from pipe, sends to Android.
Receives commands from Android, forwards to inference.py via pipe.

Connection model (headphone-style):
  Any device running the EchoVision app can connect as long as no other
  device is actively connected at the application layer.  BlueZ handles
  the low-level BLE link; we handle application-level session state via
  the CONNECT/DISCONNECT protocol over the RX characteristic.

Deps (ALL zero compilation):
  bless==0.2.2   — pure Python BLE GATT server
  bleak==0.20.2  — pure Python BLE client (bless dependency)
  cryptography   — pre-built aarch64 wheel (for HMAC secret verification)
"""
import argparse, asyncio, json, logging, os, subprocess, threading, time
from bless import BlessServer, GATTCharacteristicProperties, GATTAttributePermissions
from cryptography.hazmat.primitives import hmac as crypto_hmac, hashes

logging.basicConfig(level=logging.INFO, format="%(asctime)s [ble_server] %(message)s")
log = logging.getLogger("ble_server")

# UUIDs (unchanged — keeps Android app compatible)
SERVICE_UUID = "0000ffe0-0000-1000-8000-00805f9b34fb"
TX_UUID      = "0000ffe1-0000-1000-8000-00805f9b34fb"
RX_UUID      = "0000ffe2-0000-1000-8000-00805f9b34fb"
TRIGGER_UUID = "0000ffe3-0000-1000-8000-00805f9b34fb"
EDGE_VERSION = "2.1.0"
BT_FORGET_TRIGGER = "/tmp/echovision/bt_forget.trigger"
BT_RESET_TRIGGER  = "/tmp/echovision/bt_reset.trigger"

DEFAULT = dict(
    inference_model="yolo11n_float16", inference_delay=0.05, volume=50,
    inference_running=True, silence_timer_duration=5.0,
    language="en", deep_sleep_threshold=30.0,
    auto_ocr_enabled=True, ocr_scan_interval=5,
)

def parse_args():
    p = argparse.ArgumentParser()
    for a in ("--detections", "--commands", "--tts", "--config", "--pairing"):
        p.add_argument(a, required=True)
    return p.parse_args()


class BLEServer:
    def __init__(self, a):
        self.a = a
        self.sf = os.path.join(a.config, "settings.json")
        self.pf = os.path.join(a.config, "paired_devices.json")

        self.connected = False
        self.server = None
        self._ble_mac = None  # MAC of currently connected Android device
        
        # Rate limiting state
        self._last_cmd_ts = 0
        self._cmd_count = 0
        
        # Ensure pipes exist (mkfifo) if running standalone
        for p in (a.commands, a.tts):
            dirname = os.path.dirname(p)
            if dirname and not os.path.exists(dirname):
                os.makedirs(dirname, exist_ok=True)
            if not os.path.exists(p):
                try: os.mkfifo(p)
                except FileExistsError: pass

        # Pipe write ends (open with O_RDWR to avoid blocking if no reader is ready yet)
        # Then wrap in a standard file object for writing.
        self._cmd_w = os.fdopen(os.open(a.commands, os.O_RDWR), "w")
        self._tts_w = os.fdopen(os.open(a.tts, os.O_RDWR), "w")




    # ── Settings ───────────────────────────────────────────────────────────────
    def _load(self):
        try:
            with open(self.sf) as f:
                settings = {**DEFAULT, **json.load(f)}
                # Apply verbose logging setting
                if settings.get("verbose_logging"):
                    logging.getLogger().setLevel(logging.DEBUG)
                else:
                    logging.getLogger().setLevel(logging.INFO)
                return settings
        except Exception:
            return dict(DEFAULT)

    def _save(self, patch):
        s = self._load(); s.update(patch)
        with open(self.sf, "w") as f:
            json.dump(s, f, indent=2)

    # ── Paired MACs ────────────────────────────────────────────────────────────
    def _load_macs(self):
        try:
            with open(self.pf) as f:
                return set(json.load(f).get("macs", []))
        except Exception:
            return set()

    def _save_macs(self, macs):
        with open(self.pf, "w") as f:
            json.dump({"macs": list(macs)}, f)

    # ── BLE notify ─────────────────────────────────────────────────────────────
    def _notify(self, uuid, payload: str):
        try:
            self.server.get_characteristic(uuid).value = payload.encode()
            self.server.update_value(SERVICE_UUID, uuid)
        except Exception as e:
            log.debug(f"notify failed: {e}")

    # ── RX handler (called from bless in a thread) ─────────────────────────────
    def _on_rx(self, *args):
        if len(args) == 2:
            char, value = args
            raw = value
        else:
            raw = args[0].value
        try:
            val = raw.decode("utf-8").strip()
            
            # Simple token bucket / rate limiter (max 10 cmds per second)
            now = time.time()
            if now - self._last_cmd_ts < 1.0:
                self._cmd_count += 1
            else:
                self._cmd_count = 1
                self._last_cmd_ts = now
            if self._cmd_count > 10:
                log.warning("Rate limit exceeded for BLE commands, dropping message")
                return raw
                
            log.info(f"RX from Android: {val}")

            if val == "CONNECT":
                self.connected = True
                self._cmd_w.write(json.dumps({"action": "set_connected", "connected": True}) + "\n")
                self._cmd_w.flush()
                ack = json.dumps({"type": "connect_ack", "edge_version": EDGE_VERSION,
                                  "data": self._load()})
                self._notify(TX_UUID, ack)
                log.info("Android connected")
                self._tts_w.write("Phone connected\n")
                self._tts_w.flush()

            elif val == "DISCONNECT":
                self.connected = False
                self._cmd_w.write(json.dumps({"action": "set_connected", "connected": False}) + "\n")
                self._cmd_w.flush()
                self._tts_w.write("Phone disconnected\n")
                self._tts_w.flush()

            elif val == "FORGET_DEVICE":
                mac = self._ble_mac or ""
                log.info(f"FORGET_DEVICE received for MAC={mac!r}")
                self._save_macs(set())
                try: os.remove(self.pf)
                except FileNotFoundError: pass
                self.connected = False
                # Signal bt_manager.py to remove the BlueZ bond so device can re-pair cleanly
                try:
                    os.makedirs(os.path.dirname(BT_FORGET_TRIGGER), exist_ok=True)
                    with open(BT_FORGET_TRIGGER, "w") as f:
                        f.write(mac)
                    log.info(f"Forget trigger written for {mac!r}")
                except Exception as e:
                    log.error(f"Could not write forget trigger: {e}")
                self._ble_mac = None

            else:
                cmd = json.loads(val)
                action = cmd.get("action", "")

                if action == "pair_confirm":
                    mac = cmd.get("mac", "")
                    if mac:
                        self._ble_mac = mac
                        macs = self._load_macs(); macs.add(mac); self._save_macs(macs)
                        log.info(f"Device {mac} confirmed as paired")

                elif action == "update_settings":
                    patch = cmd.get("data", {})
                    # CRIT-06: Validate and sanitise 'volume' before any shell use
                    if "volume" in patch:
                        try:
                            vol = int(patch["volume"])           # TypeError / ValueError if non-numeric
                            vol = max(0, min(100, vol))          # clamp to safe range
                            patch["volume"] = vol
                            # Use list-form subprocess — no shell, no injection
                            subprocess.run(
                                ["amixer", "-q", "sset", "PCM", f"{vol}%"],
                                check=False, timeout=2
                            )
                        except (TypeError, ValueError) as exc:
                            log.warning(f"Ignored invalid volume value: {patch.get('volume')!r} ({exc})")
                            del patch["volume"]
                    
                    if "tws_audio_enabled" in patch:
                        try:
                            tws = patch["tws_audio_enabled"]
                            cls_val = "0x240404" if tws else "0x000000"
                            subprocess.run(["sudo", "hciconfig", "hci0", "class", cls_val], check=False)
                            if tws:
                                subprocess.run(["sudo", "systemctl", "start", "bluealsa"], check=False)
                                subprocess.run(["sudo", "systemctl", "start", "bluealsa-aplay"], check=False)
                                log.info("TWS mode enabled: bluealsa services started")
                            else:
                                subprocess.run(["sudo", "systemctl", "stop", "bluealsa-aplay"], check=False)
                                subprocess.run(["sudo", "systemctl", "stop", "bluealsa"], check=False)
                                log.info("TWS mode disabled: bluealsa services stopped")
                            log.info(f"Set BT class to {cls_val} for TWS mode: {tws}")
                        except Exception as e:
                            log.warning(f"Failed to set BT class: {e}")
                            
                    self._save(patch)
                    self._cmd_w.write(json.dumps({"action": "update_settings", "data": patch}) + "\n")
                    self._cmd_w.flush()

                elif action in ("recalibrate", "reset_motion_baseline", "set_language"):
                    self._cmd_w.write(json.dumps(cmd) + "\n"); self._cmd_w.flush()

                elif action == "capture_ocr_frame":
                    # Manual OCR request from Android → forward to inference engine
                    log.info("Manual OCR capture requested")
                    self._cmd_w.write(json.dumps({"action": "capture_ocr_frame"}) + "\n")
                    self._cmd_w.flush()

                elif action == "tts":
                    text = cmd.get("text", "")
                    if text:
                        self._tts_w.write(text + "\n")
                        self._tts_w.flush()

                elif action == "ota_ready":
                    # Write OTA signal file; bootstrap.sh will apply and restart
                    sig = os.path.join(self.a.config, "ota_signal.json")
                    with open(sig, "w") as f:
                        json.dump({"ts": int(time.time())}, f)
                    log.info("OTA signal written")

                elif action == "start_engines":
                    # Signal bootstrap.sh to launch inference + p2p + speak
                    log.info("start_engines received — writing inference_start.signal")
                    try:
                        with open("/tmp/echovision/inference_start.signal", "w") as f:
                            f.write(str(int(time.time())))
                        self._notify(TX_UUID, json.dumps({"type": "engines_status", "running": "starting"}))
                    except Exception as exc:
                        log.warning(f"Could not write inference_start.signal: {exc}")

                elif action == "stop_engines":
                    # Signal bootstrap.sh to tear down inference + p2p + speak
                    log.info("stop_engines received — writing inference_stop.signal")
                    try:
                        with open("/tmp/echovision/inference_stop.signal", "w") as f:
                            f.write(str(int(time.time())))
                        self._notify(TX_UUID, json.dumps({"type": "engines_status", "running": "stopping"}))
                    except Exception as exc:
                        log.warning(f"Could not write inference_stop.signal: {exc}")

                elif action == "git_pull_restart":
                    # Pull latest code from repo and restart all services
                    log.info("git_pull_restart received — executing git pull")
                    self._notify(TX_UUID, json.dumps({"type": "git_pull_status", "status": "pulling"}))
                    try:
                        # Determine repo root (edge/ is two levels up from this Python file)
                        base = os.path.dirname(os.path.abspath(__file__))
                        repo_root = os.path.abspath(os.path.join(base, "../../.."))
                        result = subprocess.run(
                            ["git", "pull", "origin", "main"],
                            cwd=repo_root,
                            capture_output=True, text=True, timeout=60
                        )
                        output = result.stdout.strip() or result.stderr.strip()
                        log.info(f"git pull output: {output}")
                        self._notify(TX_UUID, json.dumps({
                            "type": "git_pull_status",
                            "status": "done" if result.returncode == 0 else "error",
                            "output": output[:200]
                        }))
                        if result.returncode == 0:
                            # Signal bootstrap.sh to restart all services
                            log.info("git pull succeeded — signalling restart")
                            with open("/tmp/echovision/git_restart.signal", "w") as f:
                                f.write(str(int(time.time())))
                    except subprocess.TimeoutExpired:
                        log.error("git pull timed out after 60s")
                        self._notify(TX_UUID, json.dumps({
                            "type": "git_pull_status", "status": "error",
                            "output": "Timed out after 60s"
                        }))
                    except Exception as exc:
                        log.error(f"git_pull_restart error: {exc}")
                        self._notify(TX_UUID, json.dumps({
                            "type": "git_pull_status", "status": "error",
                            "output": str(exc)[:200]
                        }))

                elif action == "capture_doc_scan_frame":
                    # Document scan frame request from Android → forward to inference
                    log.info("Document scan frame capture requested")
                    self._cmd_w.write(json.dumps({"action": "capture_doc_scan_frame"}) + "\n")
                    self._cmd_w.flush()

        except UnicodeDecodeError as e:
            log.warning(f"RX unicode decode error: {e}")
            self._notify(TX_UUID, json.dumps({"type": "error", "msg": "Invalid encoding"}))
        except json.JSONDecodeError as e:
            log.warning(f"RX JSON error: {e}")
            self._notify(TX_UUID, json.dumps({"type": "error", "msg": "Invalid JSON payload"}))
        except OSError as e:
            log.warning(f"RX OS error (pipe broken?): {e}")
            self._notify(TX_UUID, json.dumps({"type": "error", "msg": "Internal OS Error"}))
        except Exception as e:
            log.warning(f"RX error: {e}")
            self._notify(TX_UUID, json.dumps({"type": "error", "msg": str(e)}))
        return raw

    # ── Detection pipe reader (background thread) ──────────────────────────────
    def _read_detections(self):
        """Reads JSON lines from the detections pipe and forwards to Android."""
        log.info("Detection pipe reader started")
        while True:
            try:
                with open(self.a.detections, "r") as pipe:
                    for line in pipe:
                        line = line.strip()
                        if not line: continue
                        try:
                            msg = json.loads(line)
                            if self.connected:
                                msg_type = msg.get("type", "")
                                if msg_type == "environment":
                                    dets = msg.get("detections", [])
                                    # Truncate to top-2 by confidence to prevent BLE MTU overflow
                                    dets_sorted = sorted(dets, key=lambda d: d.get("confidence", 0), reverse=True)
                                    msg["detections"] = dets_sorted[:2]
                                    self._notify(TX_UUID, json.dumps(msg))
                                    # V2: Trigger '1' for any frame with has_frame → unified pipeline on Android
                                    if msg.get("has_frame"):
                                        self._notify(TRIGGER_UUID, "1")
                                        asyncio.run_coroutine_threadsafe(
                                            self._reset_trigger(), self._loop)
                                elif msg_type == "ocr_ready":
                                    # Trigger '2' for OCR frame ready → Android opens TCP server
                                    self._notify(TRIGGER_UUID, "2")
                                    asyncio.run_coroutine_threadsafe(
                                        self._reset_trigger(), self._loop)
                                elif msg_type == "auto_ocr_ready":
                                    # Trigger '3' for auto-OCR (edge detected text heuristic)
                                    self._notify(TRIGGER_UUID, "3")
                                    asyncio.run_coroutine_threadsafe(
                                        self._reset_trigger(), self._loop)
                                elif msg_type == "doc_scan_ready":
                                    # Trigger '4' for document scan frame
                                    self._notify(TRIGGER_UUID, "4")
                                    asyncio.run_coroutine_threadsafe(
                                        self._reset_trigger(), self._loop)
                                else:
                                    self._notify(TX_UUID, json.dumps(msg))
                        except json.JSONDecodeError as e:
                            log.debug(f"Detection parse JSON error: {e}")
                        except Exception as e:
                            log.debug(f"Detection unexpected error: {e}")
            except FileNotFoundError:
                log.warning("Detection pipe not found")
                time.sleep(1)
            except Exception as e:
                log.warning(f"Detection pipe error: {e}")
                time.sleep(1)

    async def _reset_trigger(self):
        await asyncio.sleep(1.0)
        self._notify(TRIGGER_UUID, "0")

    # ── Heartbeat ──────────────────────────────────────────────────────────────
    async def _heartbeat(self):
        while True:
            await asyncio.sleep(5)
            if self.connected:
                self._notify(TX_UUID, json.dumps(
                    {"type": "heartbeat", "ts": int(time.time()), "v": EDGE_VERSION}))

    # ── BLE setup & run ────────────────────────────────────────────────────────
    async def run(self):
        self._loop = asyncio.get_event_loop()

        # Power-cycle the BT adapter to clear stale advertisements left by a
        # previously killed ble_server.py.
        #
        # Why not systemctl restart bluetooth?
        #   → That kills bluetoothd entirely, which also kills bt_manager's
        #     D-Bus connection and bt-agent. Cascade failure.
        #
        # Why not just wait?
        #   → Some BlueZ versions don't auto-clean orphaned advertisements
        #     when the registering D-Bus client dies.
        #
        # bluetoothctl power off/on cycles the adapter only — bluetoothd stays
        # alive, bt_manager's agent survives, but all advertisements are cleared.
        import subprocess
        log.info("Power-cycling BT adapter to clear stale advertisements…")
        for cmd in (
            ["bluetoothctl", "power", "off"],
            ["bluetoothctl", "power", "on"],
        ):
            try:
                subprocess.run(cmd, capture_output=True, timeout=10)
            except Exception as e:
                log.debug(f"bluetoothctl {cmd[-1]}: {e}")
            await asyncio.sleep(2.0) # Increased from 1.5
        await asyncio.sleep(5.0)  # Increased from 2.0 to let adapter fully re-register interfaces


        # Retry server.start() up to 3 times with back-off — DBus may need a moment
        for attempt in range(1, 4):
            try:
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
                self.server.write_request_func = self._on_rx
                await self.server.start()
                log.info(f"BLE server advertising as 'EchoVision' (attempt {attempt})")
                break  # success
            except Exception as e:
                log.warning(f"BLE start attempt {attempt}/3 failed: {e}")
                if attempt < 3:
                    await asyncio.sleep(3.0 * attempt)  # 3s, 6s back-off
                else:
                    log.error("BLE server failed to start after 3 attempts — exiting")
                    raise

        # Start detection pipe reader in a daemon thread
        t = threading.Thread(target=self._read_detections, daemon=True)
        t.start()

        await self._heartbeat()


if __name__ == "__main__":
    srv = BLEServer(parse_args())
    asyncio.run(srv.run())
