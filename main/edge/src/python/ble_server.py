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
from health import pulse
import settings_store
from pathlib import Path
from ble_protocol import Decoder, packets, update_checkout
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
EDGE_VERSION = "2.2.0"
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

        self.session = Path(a.commands).with_name("connected.signal")
        self.connected = False
        self.server = None
        self.decoder = Decoder()
        self.last_contact = 0.0
        self.updating = False
        self.outgoing = asyncio.Queue(maxsize=32)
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
        self._cmd_w = os.fdopen(os.open(a.commands, os.O_RDWR | os.O_NONBLOCK), "w")
        self._tts_w = os.fdopen(os.open(a.tts, os.O_RDWR), "w")




    # ── Settings ───────────────────────────────────────────────────────────────
    def _load(self):
        settings = settings_store.load(self.sf, DEFAULT)
        logging.getLogger().setLevel(logging.DEBUG if settings.get("verbose_logging") else logging.INFO)
        return settings

    def _save(self, patch):
        settings_store.update(self.sf, DEFAULT, patch)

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
        def enqueue():
            if self.outgoing.full():
                log.warning("BLE queue full, dropping notification")
                return
            if self.outgoing.qsize() >= 4 and '"environment"' in payload:
                return
            self.outgoing.put_nowait((uuid, payload.encode()))
        self._loop.call_soon_threadsafe(enqueue)

    async def _transmit(self):
        while True:
            uuid, data = await self.outgoing.get()
            try:
                for packet in packets(data):
                    self.server.get_characteristic(uuid).value = bytearray(packet)
                    self.server.update_value(SERVICE_UUID, uuid)
                    await asyncio.sleep(0.012)
            except Exception:
                log.exception("BLE notification failed")
            finally:
                self.outgoing.task_done()

    async def _update(self):
        def progress(output, status="pulling"):
            self._notify(TX_UUID, json.dumps(dict(type="git_pull_status", status=status, output=output)))
        try:
            changed = await asyncio.to_thread(update_checkout, os.path.dirname(__file__), progress)
            progress("Restarting updated service" if changed else "Already current", "done")
            if changed:
                await asyncio.sleep(0.5)
                with open("/tmp/echovision/git_restart.signal", "w"):
                    pass
        except Exception as exc:
            log.exception("Update failed")
            progress(str(exc)[:180], "error")
        finally:
            self.updating = False

    # ── RX handler (called from bless in a thread) ─────────────────────────────
    def _on_rx(self, *args):
        if len(args) == 2:
            char, value = args
            raw = value
        else:
            raw = args[0].value
        try:
            raw = self.decoder.accept(raw)
            if raw is None:
                return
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
                
            self.last_contact = time.monotonic()
            if val == "PING":
                return

            if val == "CONNECT":
                self.session.touch()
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
                self.session.unlink(missing_ok=True)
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
                self.session.unlink(missing_ok=True)
                self.connected = False
                self._cmd_w.write('{"action":"set_connected","connected":false}\n')
                self._cmd_w.flush()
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
                    # A restarted inference worker needs the current BLE session state.
                    self._cmd_w.write(json.dumps({"action": "set_connected", "connected": self.connected}) + "\n")
                    self._cmd_w.flush()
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
                    if self.connected and not self.updating:
                        self.updating = True
                        asyncio.run_coroutine_threadsafe(self._update(), self._loop)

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
            pulse("ble")
            await asyncio.sleep(5)
            if self.connected and time.monotonic() - self.last_contact > 20:
                self.session.unlink(missing_ok=True)
                self.connected = False
                try:
                    self._cmd_w.write('{"action":"set_connected","connected":false}\n')
                    self._cmd_w.flush()
                except OSError:
                    log.warning("Could not notify inference of session expiry")
            if self.connected:
                self._notify(TX_UUID, json.dumps(
                    {"type": "heartbeat", "ts": int(time.time()), "v": EDGE_VERSION}))

    # ── BLE setup & run ────────────────────────────────────────────────────────
    async def run(self):
        self._loop = asyncio.get_event_loop()

        # bt_manager owns adapter power. Cycling here disconnects bonded audio devices.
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

        await asyncio.gather(self._heartbeat(), self._transmit())


if __name__ == "__main__":
    srv = BLEServer(parse_args())
    asyncio.run(srv.run())
