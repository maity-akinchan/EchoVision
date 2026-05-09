# EchoVision Edge System

The EchoVision Edge System is the software stack running on the wearable device (e.g., Raspberry Pi). It is responsible for real-time object detection, motion tracking, and communication with the Android Hub.

## Core Components

The edge system consists of two main Python scripts located in `main/edge/src/`:

### 1. `bootstrap.py`
This is the **immutable** entry point of the system. It is designed to never be replaced by over-the-air (OTA) updates, ensuring that the device can always recover and update even if the main application is corrupted.

**Responsibilities:**
- Launches `main.py` and monitors its process.
- Restarts `main.py` if it crashes.
- Listens for OTA signals.
- Receives update bundles over a TCP socket (Port 8989).
- Verifies the cryptographic signature of the update bundle using a stored public key.
- Applies updates (replacing files, installing packages) and restarts the system.

### 2. `main.py`
This is the main application logic, which can be updated via OTA. It spawns two separate processes to handle concurrent tasks efficiently.

#### Process 1: BLE Server
- Implements a GATT server using the `bless` library.
- Handles incoming commands from the Android app (settings updates, recalibration, etc.).
- Sends telemetry data, heartbeat, and detection triggers to the Android app.
- Manages physical inputs like volume buttons and status LEDs (if supported by hardware).

#### Process 2: Inference Engine
- Captures video from the camera (OpenCV).
- Implements a motion detection algorithm to save power (entering deep sleep when idle).
- Runs object detection using TensorFlow Lite (TFLite).
- Supports multiple models (e.g., YOLOX, MobileNet V3).
- Provides Standalone TTS (Text-to-Speech) announcements using `espeak-ng` when not connected to the Android Hub.
- Saves image crops of detected objects for transfer via the P2P bridge.

## OTA Update Mechanism

EchoVision uses a secure OTA update mechanism to keep the edge device software up to date.

1.  **Trigger**: The Android app signals the edge device that an update is ready.
2.  **Signal**: `main.py` writes a signal file and exits.
3.  **Download**: `bootstrap.py` takes over and listens on TCP port 8989 for the update bundle.
4.  **Verification**: The received `.tar.gz` bundle contains a manifest and a signature. `bootstrap.py` verifies the signature using the developer's public key.
5.  **Application**: If verified, the bundle is extracted. Files are updated, and any new `apt` or `pip` dependencies are installed.
6.  **Restart**: `bootstrap.py` restarts `main.py` with the new code.

## Supported Models

The system is designed to support multiple TFLite models located in `main/edge/models/`.
-   **YOLOX**: Default model for high-accuracy object detection.
-   **MobileNet V3**: Lightweight model alternative.

Models must be organized in directories containing the `.tflite` file and a `labels.txt` file.
