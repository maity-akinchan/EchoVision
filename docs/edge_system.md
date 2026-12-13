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
