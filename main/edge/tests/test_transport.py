import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src/python"))
from ble_protocol import Decoder, packets, update_checkout
import bt_manager


class TransportTests(unittest.TestCase):
    def test_packet_sizes(self):
        for size in (1, 20, 21, 34, 4096):
            data = bytes(i % 256 for i in range(size))
            decoder = Decoder()
            chunks = list(packets(data))
            self.assertTrue(all(len(part) <= 20 for part in chunks))
            self.assertEqual([data], [v for part in chunks if (v := decoder.accept(part))])
        with self.assertRaises(ValueError):
            list(packets(bytes(4097)))

    def test_gap_and_recovery(self):
        first, _, last = packets(bytes(44))
        decoder = Decoder()
        self.assertIsNone(decoder.accept(first))
        self.assertIsNone(decoder.accept(last))
        self.assertEqual(decoder.accept(b"CONNECT"), b"CONNECT")

    def test_unknown_peer_preserves_bonds(self):
        with tempfile.TemporaryDirectory() as tmp:
            trigger = Path(tmp, "forget")
            trigger.touch()
            with patch.object(bt_manager, "FORGET_TRIGGER", str(trigger)), \
                 patch.object(bt_manager, "RESET_TRIGGER", str(Path(tmp, "reset"))), \
                 patch.object(bt_manager, "btctl"), patch.object(bt_manager, "reset_all_devices") as reset:
                bt_manager.BTManager()._check_triggers()
                reset.assert_not_called()

    def test_update_deployed_branch(self):
        with tempfile.TemporaryDirectory() as tmp:
            upstream = Path(tmp, "source")
            deployed = Path(tmp, "device")
            def git(*args):
                subprocess.run(["git", *args], cwd=tmp, capture_output=True, check=True)
            def commit(content):
                (upstream / "file").write_text(content)
                git("-C", upstream, "add", "file")
                git("-C", upstream, "-c", "user.name=test", "-c", "user.email=test@example.com",
                    "commit", "-m", content)
            git("init", "-b", "stable", upstream)
            commit("first")
            git("clone", upstream, deployed)
            progress = []
            self.assertFalse(update_checkout(deployed, progress.append))
            commit("next")
            self.assertTrue(update_checkout(deployed, progress.append))
            self.assertEqual((deployed / "file").read_text(), "next")
            (deployed / "file").write_text("local edits")
            with self.assertRaises(ValueError):
                update_checkout(deployed, progress.append)
            self.assertEqual((deployed / "file").read_text(), "local edits")
