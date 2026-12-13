# Edge operations

The systemd unit runs `main/edge/src/bash/bootstrap.sh`. The supervisor owns the worker PIDs and holds a single-instance lock. It starts speech, Bluetooth management and BLE immediately. A core worker failure exits the supervisor so systemd can restart the service.

Android sends `start_engines` and `stop_engines` over BLE. The supervisor starts and stops inference and image transfer together. If either worker exits, it stops the other and reports the stopped state. Send another start request after correcting the issue. Follow the logs with `journalctl -u echovision -f`.

The service user's configuration lives under `~/.config/echovision`. The private runtime directory `/tmp/echovision` holds command, speech and detection pipes plus the latest pending JPEG of each type.

## Signed updates

Provision the trusted public key as `main/edge/ota_public.pem`. Keep the signing key off the Pi. Place one `ota_*.tar.gz` in the configuration directory before sending `ota_ready`. Each archive must contain the following files.

- `update/manifest.json` contains a nonempty `files` object mapping existing Python module filenames to lowercase SHA-256 hex digests.
- `update/manifest.sig` contains the OpenSSL SHA-256 signature over the exact manifest bytes.
- `update/files/<module>.py` contains each replacement, up to 2,000,000 bytes per file.

The installer checks signatures, hashes and Python syntax before replacing modules. It rejects extra files, links and install hooks. Deploy new modules through a full checkout first. The supervisor restores the backup on installation failure or a core worker exit in the first five seconds after restart. This check does not test camera or model readiness.

## Updating a Git deployment

For the first upgrade, check out the same revision on Android and the Pi manually. Confirm the Pi branch has an upstream with `git branch -vv`. Check `git status --short` and review local edits, including executable bits changed by older installers. Restart with `sudo systemctl restart echovision`.

For subsequent compatible updates, connect the phone and select **Advanced Settings → Remote Management → Git Pull & Restart Edge**. The service user needs Git and noninteractive read access to its upstream. Fetch and installation progress appear over BLE. The updater refuses tracked edits and divergent history, and skips restarts when current. It updates the running checkout in place. Keep model files outside Git. The signed archive rollback mechanism does not cover Git updates.

Verify reconnection, start the engines, read a printed page, scan a multipage document, then disconnect and reconnect with paired audio active. Inspect `journalctl -u echovision` for model, camera or BLE errors. These steps require a physical phone and Pi.
