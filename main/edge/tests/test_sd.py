from pathlib import Path
import hashlib
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))
from make_sd import configure, boot_volume, flash


class CardTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        keys = ("AUTO_SETUP_AUTOMATED AUTO_SETUP_CUSTOM_SCRIPT_EXEC AUTO_SETUP_NET_WIFI_ENABLED "
                "AUTO_SETUP_NET_ETHERNET_ENABLED AUTO_SETUP_NET_WIFI_COUNTRY_CODE AUTO_SETUP_NET_HOSTNAME "
                "AUTO_SETUP_GLOBAL_PASSWORD CONFIG_SERIAL_CONSOLE_ENABLE CONFIG_SOUNDCARD")
        (self.root / "dietpi.txt").write_text("".join(f"{key}=old\n" for key in keys.split()))
        (self.root / "dietpi-wifi.txt").write_text("aWIFI_SSID[0]=''\naWIFI_KEY[0]=''\n")
        (self.root / "config.txt").write_text("arm_64bit=1\ndtparam=audio=off\ndtoverlay=audremap,pins_12_13\n")

    def test_pwm_and_wifi(self):
        ssid = "Pi's lab $HOME"
        configure(self.root, "18_19", "IN", ssid, "test wifi", "CustomLogin123")
        config = (self.root / "config.txt").read_text()
        self.assertIn("arm_64bit=1", config)
        self.assertIn("dtoverlay=audremap,pins_18_19", config)
        self.assertNotIn("pins_12_13", config)
        self.assertIn("dtparam=audio=on", config)
        self.assertIn("camera_auto_detect=1", config)
        settings = (self.root / "dietpi.txt").read_text()
        self.assertIn("CONFIG_SOUNDCARD=rpi-bcm2835-3.5mm", settings)
        self.assertIn("AUTO_SETUP_AUTOMATED=1", settings)
        wifi = self.root / "dietpi-wifi.txt"
        self.assertNotIn("test wifi", wifi.read_text())
        values = subprocess.check_output(["bash", "-c", 'source "$1"; echo "${aWIFI_SSID[0]}"; echo "${aWIFI_KEY[0]}"',
                                          "test", wifi], text=True).splitlines()
        expected = hashlib.pbkdf2_hmac("sha1", b"test wifi", ssid.encode(), 4096, 32).hex()
        self.assertEqual(values, [ssid, expected])

    def test_unsafe_settings(self):
        for country, password in [("US\nX", "LongPassword99"), ("US", "dietpi"), ("US", "pass\nword123456")]:
            with self.assertRaises(ValueError):
                configure(self.root, "18_19", country, "WiFi", "wpa example", password)

    def test_reject_non_device(self):
        target = self.root / "untouched"
        target.write_text("important")
        with self.assertRaisesRegex(ValueError, "block device"):
            flash(target, target)
        self.assertEqual(target.read_text(), "important")

    def test_reject_bad_partition(self):
        image = self.root / "bad.img"
        image.write_bytes(bytes(512))
        with self.assertRaises(ValueError):
            boot_volume(image)
