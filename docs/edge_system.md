# Edge operations

The systemd unit runs `main/edge/src/bash/bootstrap.sh`. The supervisor owns the worker PIDs and holds a single-instance lock. It starts speech, Bluetooth management and BLE immediately. A core worker failure exits the supervisor so systemd can restart the service.

Android sends `start_engines` and `stop_engines` over BLE. The supervisor starts and stops inference and image transfer together. The supervisor retries camera failures after 5, 10 and 20 seconds. Five minutes of uptime resets the retry budget. An explicit stop cancels pending retries. After three failed retries, BLE stays available so you can correct the issue and start the engines again. Follow the logs with `journalctl -u echovision -f`.

The service user's configuration lives under `~/.config/echovision`. The private runtime directory `/tmp/echovision` holds command, speech and detection pipes plus the latest pending JPEG of each type.

## Zero 2 W recovery

The installer targets a 64-bit Bookworm image with Raspberry Pi packages. Run it as the service account. After updating an existing deployment, rerun the installer once to refresh the systemd unit, then restart the service. Git updates alone do not install system units.

| Failure | Response |
| --- | --- |
| Camera read failures | Reopen after 20 empty reads. Restart the camera stack if inference makes no progress with a fresh frame for 60 seconds. |
| Image bridge stalls | Restart the camera stack after 120 seconds without progress. |
| Core worker exits or Bluetooth stops reporting for 60 seconds | Exit the supervisor. Under systemd the service restarts after 10 seconds. |
| Supervisor hangs | The 90-second systemd watchdog triggers service recovery. |
| Power loss or kernel hang | Software recovery requires a running OS. Check power, cooling, SD health and boot logs. No automatic board reboot is configured. |

Capture requests 640×480 to reduce memory use. Small text may require bringing the page closer or using the Android scanner. OpenCV, LiteRT and BLAS each use one compute thread. The systemd unit requests memory pressure management at 300 MiB and a 360 MiB ceiling for the group. Enforcement depends on kernel memory controller support. Large models can still exhaust that budget. Verify with your own model and camera.

Run the following from the checkout for diagnostics. A missing model prevents detection even if BLE is working. The setup check reads only the model header and does not allocate a second interpreter.

```bash
bash main/scripts/install_pi_deps.sh --check
journalctl -u echovision -b -n 100 --no-pager
journalctl -k -b --no-pager | grep -Ei 'out of memory|oom-kill|under.voltage|mmc.*error'
```

If the Pi rebooted, use `journalctl -b -1` where persistent logs are available. A nonzero `vcgencmd get_throttled` may include historical events. Check the flags before attributing a crash to undervoltage.

## Signed updates

Provision the trusted public key as `main/edge/ota_public.pem`. Keep the signing key off the Pi. Place one `ota_*.tar.gz` in the configuration directory before sending `ota_ready`. Each archive must contain the following files.

- `update/manifest.json` contains a nonempty `files` object mapping existing Python module filenames to lowercase SHA-256 hex digests.
- `update/manifest.sig` contains the OpenSSL SHA-256 signature over the exact manifest bytes.
- `update/files/<module>.py` contains each replacement, up to 2,000,000 bytes per file.

The installer checks signatures, hashes and Python syntax before replacing modules. It rejects extra files, links and install hooks. Deploy new modules through a full checkout first. The supervisor restores the backup on installation failure or a core worker failure before both Bluetooth loops report progress after restart. This check does not test camera or model readiness.

## Updating a Git deployment

For the first upgrade, check out the same revision on Android and the Pi manually. Confirm the Pi branch has an upstream with `git branch -vv`. Check `git status --short` and review local edits, including executable bits changed by older installers. Restart with `sudo systemctl restart echovision`.

For subsequent compatible updates, connect the phone and select **Advanced Settings → Remote Management → Git Pull & Restart Edge**. The service user needs Git and noninteractive read access to its upstream. Fetch and installation progress appear over BLE. The updater refuses tracked edits and divergent history, and skips restarts when current. It updates the running checkout in place. Keep model files outside Git. The signed archive rollback mechanism does not cover Git updates.

Verify reconnection, start the engines, read a printed page, scan a multipage document, then disconnect and reconnect with paired audio active. Inspect `journalctl -u echovision` for model, camera or BLE errors. These steps require a physical phone and Pi.
