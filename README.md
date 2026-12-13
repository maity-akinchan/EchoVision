# EchoVision

EchoVision pairs a Raspberry Pi camera with an Android app. The Pi runs object detection and speech. The app controls the camera over BLE and processes images for face recognition, text reading and document scans.

**Use a trusted network.** Image and preview traffic uses plain TCP without authentication or encryption. Treat detections as supplementary information. They can miss obstacles.

## Raspberry Pi

For a blank SD card, use the [DietPi image builder and PWM setup](docs/sd_card.md). It targets the Zero 2 W with BCM GPIO 18/19 (physical pins 12/35). The instructions below are for an existing OS.

Use a 64-bit Bookworm installation with Raspberry Pi packages and a working camera. Run the installer as the intended service user with sudo access. It installs system packages, configures audio and writes systemd units.

1. From the repository root, run `bash main/scripts/install_pi_deps.sh`. Log back in if your hardware group membership changed.
2. Supply the default TFLite detector at `main/models/yolo11n_float16.tflite`. Model weights are excluded from Git. The download helper covers only a subset of models and omits this default. Use matching class labels in `main/models/yolo11n_float16_labels.txt` or the bundled COCO fallback.
3. Run `bash main/scripts/install_pi_deps.sh --check` for a read-only check of the Pi, Python dependencies and configured model. See [Zero 2 W recovery](docs/edge_system.md#zero-2-w-recovery) for troubleshooting.
4. Start Bluetooth with `sudo systemctl start bluetooth`, then run `bash main/edge/src/bash/bootstrap.sh` in the foreground.
5. Connect from Android and start the edge engines. Check the Pi log for model loading and camera errors. After testing, stop the foreground process before running `sudo systemctl enable --now echovision`.

## Android

Open `main/android` in Android Studio with JDK 17 and SDK 35. The app supports Android 8.0 and later. Supply the model assets needed for your selected features under `app/src/main/assets`. Use the same revision on both devices for distinct document and automatic OCR routing.

## Checks

Run these commands from the repository root on Linux with Python 3.11+, OpenSSL and Bash. The edge tests use temporary files, local TCP and stand-in workers.

```bash
python3 -m unittest discover -s main/edge/tests -v
(cd main/android && ./gradlew testDebugUnitTest assembleDebug)
```

See the [architecture](docs/architecture.md), [edge operations](docs/edge_system.md), [wire protocol](docs/pairing_and_communication.md) and [scripts](docs/scripts.md).

## Upgrading to 2.2

Deploy Android and Pi together because BLE framing changed. See [Git deployment and checks](docs/edge_system.md#updating-a-git-deployment) and the [packet format](docs/pairing_and_communication.md#ble-transport-in-22). The in-app updater follows the Pi checkout's upstream branch. It does not install Android packages or model weights.
