"""
EchoVision — bt_manager.py
Robust Bluetooth pairing manager.

Key behaviours:
  1. On startup: clears ghost (stale) connections from previous sessions.
  2. Runs a persistent NoInputNoOutput agent that auto-accepts all pairing requests.
  3. Monitors bluetoothctl events. If a device connects then disconnects within
     2 seconds (classic stale-bond signature), it auto-removes the old bond and
     re-enables discoverable/pairable so the device can pair fresh immediately.
  4. Watches a 'forget trigger' file (written by ble_server.py on FORGET_DEVICE).
     When found, removes the specific device from BlueZ.
  5. Watches a 'reset trigger' file (written by the physical button or SSH command).
     When found, removes ALL paired devices and re-enables pairing.

Trigger files (for SSH reset):
  touch /tmp/echovision/bt_reset.trigger       — removes all devices
  echo "<MAC>" > /tmp/echovision/bt_forget.trigger — removes one device

No external Python deps — only subprocess + stdlib.
"""
import argparse, logging, os, re, signal, subprocess, sys, threading, time

logging.basicConfig(level=logging.INFO, format="%(asctime)s [bt_manager] %(message)s")
log = logging.getLogger("bt_manager")

RUN_DIR = "/tmp/echovision"
FORGET_TRIGGER = f"{RUN_DIR}/bt_forget.trigger"
RESET_TRIGGER  = f"{RUN_DIR}/bt_reset.trigger"


# ── BlueZ helpers ─────────────────────────────────────────────────────────────

def btctl(*cmds, timeout=8) -> str:
    """Run a batch of bluetoothctl commands and return combined output."""
    inp = "\n".join(cmds) + "\nexit\n"
    try:
        r = subprocess.run(
            ["bluetoothctl"], input=inp,
            capture_output=True, text=True, timeout=timeout
        )
        return r.stdout + r.stderr
    except Exception as e:
        log.error(f"bluetoothctl error: {e}")
        return ""


def get_known_devices() -> list[str]:
    """Return list of MAC addresses of all known devices in BlueZ."""
    out = btctl("devices")
    return re.findall(r"Device\s+([0-9A-F:]{17})", out, re.IGNORECASE)


def remove_device(mac: str) -> bool:
    """Remove a device from BlueZ (clears bond/pairing info)."""
    log.info(f"Removing device {mac} from BlueZ")
    out = btctl(f"remove {mac}")
    success = "Device has been removed" in out or "not available" in out
    if success:
        log.info(f"Device {mac} removed successfully")
    else:
        log.warning(f"Could not remove {mac}: {out.strip()}")
    return success


def reset_all_devices():
    """Remove all known devices and re-enable pairing."""
    log.info("Full Bluetooth reset requested")
    macs = get_known_devices()
    log.info(f"Removing {len(macs)} known device(s): {macs}")
    for mac in macs:
        remove_device(mac)
    btctl("power on", "discoverable yes", "pairable yes")
    log.info("Bluetooth reset complete — ready for fresh pairing")


# ── Manager class ─────────────────────────────────────────────────────────────

class BTManager:
    def __init__(self):
        self._agent_proc = None
        self._running = True
        # {mac: float} — time of most recent "Connected: yes" event
        self._connect_times: dict[str, float] = {}
        # {mac: float} — time of most recent "Paired: yes" event
        self._recently_paired: dict[str, float] = {}
        # Most recent connected MAC — used as fallback for auth failure removal
        self._last_connected_mac: str | None = None

    # ── Agent lifecycle ────────────────────────────────────────────────────────

    def _start_agent(self):
        """Launch bt-agent (auto-accept NoInputNoOutput). Idempotent."""
        # Kill stale instances first
        subprocess.run(["pkill", "-9", "bt-agent"], capture_output=True)
        time.sleep(0.3)
        log.info("Starting bt-agent (NoInputNoOutput)")
        self._agent_proc = subprocess.Popen(
            ["bt-agent", "-c", "NoInputNoOutput"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
        )

    def _ensure_agent(self):
        """Restart the agent if it has died."""
        if self._agent_proc is None or self._agent_proc.poll() is not None:
            log.warning("bt-agent not running — restarting")
            self._start_agent()

    # ── Initial setup ──────────────────────────────────────────────────────────

    def _setup(self):
        """Power on, clear ghost connections, set discoverable/pairable."""
        log.info("Initialising Bluetooth")

        # Wait up to 15 s for bluetoothd
        for i in range(1, 16):
            out = btctl("show")
            if "Controller" in out:
                break
            log.info(f"Waiting for bluetoothd… ({i}/15)")
            time.sleep(1)

        # Disconnect any ghost connections
        known = get_known_devices()
        if known:
            log.info(f"Checking {len(known)} known device(s) for ghost connections")
            for mac in known:
                out = btctl(f"info {mac}")
                if "Connected: yes" in out:
                    log.warning(f"Ghost connection found: {mac} — disconnecting")
                    btctl(f"disconnect {mac}")
                    time.sleep(0.5)

        btctl("power on", "discoverable yes", "pairable yes",
              "system-alias EchoVision")
              
        # Apply TWS Audio setting if enabled
        try:
            import json
            tws = False
            sf = os.path.expanduser("~/.config/echovision/settings.json")
            if os.path.exists(sf):
                with open(sf) as f:
                    tws = json.load(f).get("tws_audio_enabled", False)
            if tws:
                subprocess.run(["sudo", "hciconfig", "hci0", "class", "0x240404"], check=False)
                subprocess.run(["sudo", "systemctl", "start", "bluealsa"], check=False)
                subprocess.run(["sudo", "systemctl", "start", "bluealsa-aplay"], check=False)
                log.info("Set BT class to 0x240404 and started bluealsa (TWS Audio mode)")
            else:
                subprocess.run(["sudo", "hciconfig", "hci0", "class", "0x000000"], check=False)
                subprocess.run(["sudo", "systemctl", "stop", "bluealsa-aplay"], check=False)
                subprocess.run(["sudo", "systemctl", "stop", "bluealsa"], check=False)
                log.info("TWS Audio mode disabled")
        except Exception as e:
            log.warning(f"Failed to read/apply TWS setting: {e}")
            
        log.info("Bluetooth powered on, discoverable, pairable")

    # ── Event monitor ──────────────────────────────────────────────────────────

    def _handle_event(self, line: str):
        """React to a line from `bluetoothctl monitor`."""

        # Device connected
        m = re.search(r"Device\s+([0-9A-F:]{17})\s+Connected:\s+(yes|no)",
                      line, re.IGNORECASE)
        if m:
            mac, state = m.group(1), m.group(2)
            if state == "yes":
                self._connect_times[mac] = time.time()
                self._last_connected_mac = mac
                log.info(f"[BT] Device connected: {mac}")
            else:
                connected_at = self._connect_times.pop(mac, None)
                elapsed = time.time() - connected_at if connected_at else 999
                log.info(f"[BT] Device disconnected: {mac} (was connected {elapsed:.1f}s)")

                # Normal disconnection — always stay discoverable so any other
                # device running the app can immediately connect. Never delete
                # the bond here; only auth failures should trigger bond removal.
                btctl("discoverable yes", "pairable yes")
                log.info("[BT] Discoverable/pairable re-enabled for next device.")

        # Detect authentication failures — only case where we remove a bond
        if "AuthenticationFailed" in line or "Authentication Failed" in line or "Failed to authenticate" in line:
            log.warning(f"[BT] Authentication failure: {line.strip()}")
            m_auth = re.search(r"Device\s+([0-9A-F:]{17})", line, re.IGNORECASE)
            mac_to_remove = m_auth.group(1) if m_auth else self._last_connected_mac
            if mac_to_remove:
                log.warning(f"[BT] Auth failed for MAC: {mac_to_remove}. Scheduling removal of stale bond.")
                mac_cap = mac_to_remove  # capture for lambda
                threading.Thread(
                    target=lambda: [time.sleep(1.0), remove_device(mac_cap), btctl("discoverable yes", "pairable yes")],
                    daemon=True
                ).start()

        # Detect new successful pairing
        m_pair = re.search(r"Device\s+([0-9A-F:]{17})\s+Paired:\s+yes", line, re.IGNORECASE)
        if m_pair:
            mac = m_pair.group(1)
            self._recently_paired[mac] = time.time()
            log.info(f"[BT] Pairing successful for device: {mac}")
        elif re.search(r"Paired:\s+yes", line, re.IGNORECASE):
            log.info(f"[BT] Pairing successful: {line.strip()}")

    def _monitor_loop(self):
        """Stream BlueZ D-Bus events via `bluetoothctl` in a background thread.

        We use `stdbuf -oL` to force line-buffered stdout so events arrive
        immediately instead of being held in the stdio buffer.
        We pass a batch of harmless commands then keep the interactive session
        open — this gives us the same real-time event stream as watching the
        terminal while `bluetoothctl` is running interactively.
        """
        try:
            proc = subprocess.Popen(
                ["stdbuf", "-oL", "bluetoothctl"],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
            )
            # Keep stdin open (send nothing more) so the session stays alive
            # and BlueZ events keep streaming to stdout.
            for line in proc.stdout:
                if not self._running:
                    break
                self._handle_event(line)
        except FileNotFoundError:
            # stdbuf not available — fall back to plain bluetoothctl
            log.warning("stdbuf not found, falling back to plain bluetoothctl (events may be delayed)")
            try:
                proc = subprocess.Popen(
                    ["bluetoothctl"],
                    stdin=subprocess.PIPE,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.DEVNULL,
                    text=True,
                )
                for line in proc.stdout:
                    if not self._running:
                        break
                    self._handle_event(line)
            except Exception as e:
                log.error(f"Monitor loop (fallback) error: {e}")
        except Exception as e:
            log.error(f"Monitor loop error: {e}")

    # ── Trigger file watcher ───────────────────────────────────────────────────

    def _check_triggers(self):
        """Poll trigger files written by ble_server.py or SSH commands."""
        if os.path.exists(FORGET_TRIGGER):
            try:
                mac = open(FORGET_TRIGGER).read().strip()
                os.remove(FORGET_TRIGGER)
                log.info(f"Forget trigger: removing device {mac!r}")
                if mac:
                    remove_device(mac)
                else:
                    log.warning("Forget trigger had no MAC — doing full reset")
                    reset_all_devices()
                # Re-enable pairing
                btctl("discoverable yes", "pairable yes")
            except Exception as e:
                log.error(f"Forget trigger error: {e}")

        if os.path.exists(RESET_TRIGGER):
            try:
                os.remove(RESET_TRIGGER)
                reset_all_devices()
            except Exception as e:
                log.error(f"Reset trigger error: {e}")

    # ── Main loop ──────────────────────────────────────────────────────────────

    def run(self):
        os.makedirs(RUN_DIR, exist_ok=True)
        self._setup()
        self._start_agent()

        # Bluetooth event monitor runs in background thread
        t = threading.Thread(target=self._monitor_loop, daemon=True)
        t.start()

        log.info("BT Manager running. "
                 f"SSH reset: touch {RESET_TRIGGER} | "
                 f"SSH forget <MAC>: echo <MAC> > {FORGET_TRIGGER}")

        while self._running:
            self._ensure_agent()
            self._check_triggers()
            time.sleep(2)

        # Cleanup
        if self._agent_proc:
            self._agent_proc.terminate()
        log.info("BT Manager stopped")


# ── Entry point ───────────────────────────────────────────────────────────────

def main():
    mgr = BTManager()

    def _shutdown(sig, _frame):
        log.info(f"Signal {sig} received — shutting down")
        mgr._running = False
        sys.exit(0)

    signal.signal(signal.SIGTERM, _shutdown)
    signal.signal(signal.SIGINT, _shutdown)
    mgr.run()


if __name__ == "__main__":
    main()
