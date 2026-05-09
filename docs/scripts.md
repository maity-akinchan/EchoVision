# EchoVision Helper Scripts

The `main/scripts/` directory contains several bash scripts to assist with setup, installation, and maintenance of the EchoVision project.

## Available Scripts

### 1. `install_pi_deps.sh`
This script is used to install all necessary system and Python dependencies on the Raspberry Pi (Edge Device).
-   Installs `python3-pip`, `opencv-python`, `espeak-ng`, and other system utilities.
-   Installs Python libraries like `bless`, `numpy`, and `tflite_runtime`.

### 2. `setup_p2p.sh`
Configures the Wi-Fi Direct (P2P) interface on the Raspberry Pi.
-   Sets up `wpa_supplicant` configurations for P2P.
-   Ensures the interface is ready for the `p2p_bridge.py` script.

### 3. `generate_signing_key.sh`
Generates the RSA key pair used for signing and verifying OTA update bundles.
-   Generates a private key (should be kept secure by the developer).
-   Generates a public key (embedded in `bootstrap.py` for verification).

### 4. `download_models.sh`
Downloads the pre-trained TFLite models required for inference.
-   Downloads models like YOLOX and MobileNet V3.
-   Places them in the correct directory structure under `main/edge/models/`.

## Usage
To run any of these scripts, navigate to the `main/scripts/` directory and execute them via terminal:

```bash
cd main/scripts
chmod +x install_pi_deps.sh
./install_pi_deps.sh
```
