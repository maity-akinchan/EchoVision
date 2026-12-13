# Helper scripts

Run the scripts under `main/scripts` with Bash. Review their paths and device settings before use.

- `install_pi_deps.sh` installs system packages, prepares the Python environment using uv and writes the service units. Existing service enablement is preserved.
- `generate_signing_key.sh` creates an RSA key pair. Use a fresh private directory outside the checkout and provision only the public key on the Pi. See [signed updates](edge_system.md).
- `download_models.sh` targets `main/models`. Check release availability and validate the downloaded weights before deployment.
- `sync_models.sh` copies model assets to Android or the Pi. Check the target and credentials before syncing.
- `download_android_models.sh` and `setup_local_llm.sh` help provision Android assets.
- `cleanup_pi.sh` removes installed components. Review it before using it on a configured device.
