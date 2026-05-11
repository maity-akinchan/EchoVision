# EchoVision Edge System

The EchoVision Edge System is the software stack running on the wearable device (e.g., Raspberry Pi). It is responsible for real-time object detection, motion tracking, and communication with the Android Hub.

## Core Components

The edge system consists of a lightweight coordinator and several independent Python processes, located in `main/edge/src/`:

### 1. `bash/bootstrap.sh` and `lua/main.lua`
This is the **immutable** entry point of the system. The `bootstrap.sh` script launches the `main.lua` coordinator, ensuring that the device can always recover and update even if the main application is corrupted.

**Responsibilities:**
- Launches the Python components (`ble_server.py`, `inference.py`, `bt_manager.py`) via `main.lua`.
- Restarts any component if it crashes.
- Receives OTA signals from the BLE server.
- Handles the OTA extraction, verification, and replacement of Python files, then restarts the system.

### 2. Python Micro-Services (`main/edge/src/python/`)
The main application logic is split into separate scripts to improve stability and avoid memory leaks:

#### Process 1: `ble_server.py`
- Implements a GATT server using the `bless` library.
- Handles incoming commands from the Android app (settings updates, recalibration, etc.).
- Sends telemetry data, heartbeat, and detection triggers to the Android app.
- Signals OTA readiness to the coordinator.

#### Process 2: `inference.py`
- Captures video from the camera (OpenCV/libcamera).
- Implements a motion detection algorithm to save power (entering deep sleep when idle).
- Runs object detection using TensorFlow Lite / LiteRT.
- Supports multiple models (e.g., YOLOX, MobileNet V3).
- Saves image crops of detected objects for transfer via the P2P bridge.

#### Process 3: `bt_manager.py` & `p2p_bridge.py`
- `bt_manager.py` manages the Bluetooth lifecycle and device pairing allowlist.
- `p2p_bridge.py` transfers the high-resolution cropped images over Wi-Fi Direct when requested.

## OTA Update Mechanism

EchoVision uses a secure OTA update mechanism to keep the edge device software up to date.

1.  **Trigger**: The Android app signals the edge device that an update is ready.
2.  **Signal**: `ble_server.py` sends an `OTA_READY` command, and `main.lua` exits with code 42.
3.  **Download**: `bootstrap.sh` initiates the update bundle download and extraction.
4.  **Verification**: The received `.tar.gz` bundle contains a manifest and a signature. It verifies the signature using the developer's public key.
5.  **Application**: If verified, the bundle is extracted. Files are updated, and any new `apt` or `pip` dependencies are installed via the update hooks.
6.  **Restart**: `bootstrap.sh` restarts the system with the new code.

## Supported Models

The system is designed to support multiple TFLite models located in `main/edge/models/`.
-   **YOLOX**: Default model for high-accuracy object detection.
-   **MobileNet V3**: Lightweight model alternative.

Models must be organized in directories containing the `.tflite` file and a `labels.txt` file.
