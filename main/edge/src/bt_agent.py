"""
EchoVision Edge — bt_agent.py
Custom DBus Bluetooth agent replacing the generic 'bt-agent -c NoInputNoOutput'.
Only auto-accepts pairing from MAC addresses in the allowlist.
"""
import dbus
import dbus.service
import dbus.mainloop.glib
import json
import logging
import os
from gi.repository import GLib

log = logging.getLogger("bt_agent")

BUS_NAME        = "org.bluez"
AGENT_PATH      = "/org/echovision/BtAgent"
AGENT_IFACE     = "org.bluez.Agent1"
MANAGER_PATH    = "/org/bluez"
MANAGER_IFACE   = "org.bluez.AgentManager1"
CAPABILITY      = "NoInputNoOutput"

CONFIG_DIR          = os.path.expanduser("~/.config/echovision")
PAIRED_DEVICES_FILE = os.path.join(CONFIG_DIR, "paired_devices.json")


def load_allowlist() -> set:
    try:
        with open(PAIRED_DEVICES_FILE) as f:
            return set(mac.upper() for mac in json.load(f).get("macs", []))
    except Exception:
        return set()


class EchoVisionAgent(dbus.service.Object):
    def __init__(self, bus, path):
        dbus.service.Object.__init__(self, bus, path)
        self.allowlist = load_allowlist()
        log.info(f"BT Agent started. Allowlist: {self.allowlist or '(empty — accept all for initial pairing)'}")

    def _device_mac(self, device_path: str) -> str:
        """Extract MAC address from DBus object path like /org/bluez/hci0/dev_AA_BB_CC_DD_EE_FF"""
        return device_path.split("dev_")[-1].replace("_", ":").upper()

    def _is_allowed(self, device_path: str) -> bool:
        self.allowlist = load_allowlist()   # hot-reload so new pair_confirm MACs are seen
        mac = self._device_mac(device_path)
        # If allowlist is empty, accept all (initial pairing mode)
        if not self.allowlist:
            log.info(f"Allowlist empty — accepting {mac} for initial pairing")
            return True
        allowed = mac in self.allowlist
        if not allowed:
            log.warning(f"Rejected pairing from unauthorized MAC: {mac}")
        return allowed

    @dbus.service.method(AGENT_IFACE, in_signature="o", out_signature="")
    def RequestAuthorization(self, device):
        if self._is_allowed(str(device)):
            log.info(f"Authorized: {self._device_mac(str(device))}")
            return
        raise dbus.exceptions.DBusException(
            "org.bluez.Error.Rejected",
            f"MAC {self._device_mac(str(device))} not in allowlist"
        )

    @dbus.service.method(AGENT_IFACE, in_signature="ou", out_signature="")
    def RequestConfirmation(self, device, passkey):
        if self._is_allowed(str(device)):
            log.info(f"Confirmation accepted for {self._device_mac(str(device))}")
            return
        raise dbus.exceptions.DBusException(
            "org.bluez.Error.Rejected", "Unauthorized device"
        )

    @dbus.service.method(AGENT_IFACE, in_signature="os", out_signature="")
    def AuthorizeService(self, device, uuid):
        if self._is_allowed(str(device)):
            return
        raise dbus.exceptions.DBusException(
            "org.bluez.Error.Rejected", "Unauthorized device"
        )

    @dbus.service.method(AGENT_IFACE, in_signature="", out_signature="")
    def Release(self):
        log.info("BT Agent released")

    @dbus.service.method(AGENT_IFACE, in_signature="", out_signature="")
    def Cancel(self):
        log.info("BT pairing cancelled")


def run():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s [bt_agent] %(message)s")
    dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)

    bus     = dbus.SystemBus()
    agent   = EchoVisionAgent(bus, AGENT_PATH)
    manager = dbus.Interface(bus.get_object(BUS_NAME, MANAGER_PATH), MANAGER_IFACE)
    manager.RegisterAgent(AGENT_PATH, CAPABILITY)
    manager.RequestDefaultAgent(AGENT_PATH)

    log.info("EchoVision BT Agent registered")
    GLib.MainLoop().run()


if __name__ == "__main__":
    run()
