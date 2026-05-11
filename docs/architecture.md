# EchoVision Architecture (v2.1.0)

EchoVision is an assistive-vision system designed to help blind users understand their environment through object detection, face recognition, OCR, and spatial awareness. It utilizes a hybrid architecture combining a wearable edge device and a mobile hub.

## System Overview

The system consists of two primary components:
1.  **Android Hub**: A mobile application that serves as the user interface, configuration controller, high-level ML processor (Gemini, OCR, Face Recognition), and TTS output.
2.  **Edge Device**: An embedded system (Raspberry Pi Zero 2W) equipped with a camera, running inference models and communicating with the Android Hub over BLE.

```mermaid
graph TD
    subgraph "Android Hub (Kotlin/Jetpack Compose)"
        A[UI: Status / Settings / Logs / Faces / Live] --> B[BLE Client - Kable]
        A --> C[P2P Bridge Client]
        A --> D[GeminiProcessor]
        A --> E[FaceRecognitionEngine - MLKit + MobileFaceNet]
        A --> F[OcrProcessor - MLKit Text Recognition]
        A --> G[EnvironmentContextRepository]
        D --> H[Gemini 2.0 Flash API]
    end
    subgraph "Edge Device (Pi Zero 2W)"
        I[CSI Camera] --> J[InferenceEngine]
        J --> K[YOLOX / MobileNetV3 / RF-DETR]
        J --> L[TTS - espeak-ng]
        J --> M[Live Stream - JPEG chunks]
        N[BLE GATT Server - bless] --> O[Settings / Control]
        P[P2P Bridge] --> Q[Image Transfer - Wi-Fi Direct]
        R[BT Manager] --> S[Pairing / Bond Management]
        
        B <--> N
        C <--> P
    end
```

## Component Breakdown

### 1. Android Hub

| Component | File | Purpose |
|-----------|------|---------|
| **StatusScreen** | `ui/status/StatusScreen.kt` | Main dashboard: connection status, heartbeat, detections, OCR button, face registration |
| **SettingsScreen** | `ui/settings/SettingsScreen.kt` | Model selector, volume, delay, language, TTS, Gemini toggles (all persisted to DataStore) |
| **LiveStreamScreen** | `ui/livestream/LiveStreamScreen.kt` | Real-time MJPEG rendering with BLE chunk reassembly (~2 fps) |
| **FacesScreen** | `ui/faces/FacesScreen.kt` | Registered face management (list, delete, register) |
| **LogsScreen** | `ui/logs/LogsCompose.kt` | Terminal-style BLE message log viewer |
| **PiConnectionManager** | `connection/pi/PiConnectionManager.kt` | BLE client (Kable), state hub, command routing, connect_ack sync |
| **P2pManager** | `p2p/P2pManager.kt` | Wi-Fi Direct group owner, HMAC-authenticated image receiver |
| **GeminiProcessor** | `ml/GeminiProcessor.kt` | Gemini 2.0 Flash API for natural language scene descriptions |
| **FaceRecognitionEngine** | `ml/FaceRecognitionEngine.kt` | MLKit face detection + MobileFaceNet embedding + TTS |
| **OcrProcessor** | `ml/OcrProcessor.kt` | MLKit Text Recognition for environmental text reading |
| **EnvironmentContextRepository** | `data/EnvironmentContextRepository.kt` | Rolling 5-min buffer of detection events for voice queries |
| **PreferencesManager** | `data/prefs/PreferencesManager.kt` | DataStore wrapper for all settings (volume, delay, model, Gemini, etc.) |
| **NetworkUtils** | `connection/net/NetworkUtils.kt` | Internet availability check for connected intelligence gate |

### 2. Edge Device

| Component | File | Purpose |
|-----------|------|---------|
| **Coordinator** | `lua/main.lua` | Spawns all processes, health-checks, LED control, OTA signal |
| **Bootstrap** | `bash/bootstrap.sh` | Systemd entry point, OTA apply, crash restart |
| **InferenceEngine** | `python/inference.py` | Camera capture, motion detection, multi-model inference (YOLOX/MobileNetV3/RF-DETR), live stream, OCR capture |
| **BLE Server** | `python/ble_server.py` | GATT server (bless), command routing, detection forwarding |
| **BT Manager** | `python/bt_manager.py` | BlueZ pairing, bond management, stale-bond cleanup |
| **P2P Bridge** | `python/p2p_bridge.py` | HMAC-authenticated JPEG transfer over Wi-Fi Direct TCP |
| **QR Pairing** | `python/qr_pairing.py` | Camera-based QR scanning for secret exchange |
| **TTS Daemon** | `bash/speak.sh` | Reads named pipe, speaks via espeak-ng |

## Communication Channels

-   **Bluetooth Low Energy (BLE)**: Control commands, settings sync, heartbeat, low-bandwidth telemetry, and live stream chunks.
-   **P2P Bridge (Wi-Fi Direct)**: High-bandwidth data transfer (person crops for face recognition, OCR frames).

### BLE UUID Layout
| UUID | Type | Purpose |
|------|------|---------|
| `0000ffe0-...` | Service | EchoVision service |
| `0000ffe1-...` | TX (Notify) | Pi → Android: heartbeat, environment, stream_chunk, errors |
| `0000ffe2-...` | RX (Write) | Android → Pi: CONNECT, commands, settings |
| `0000ffe3-...` | Trigger (Notify) | Person detection trigger for face recognition |

### Message Types (JSON over BLE TX)
- `connect_ack` — Pi confirms connection, sends current settings
- `heartbeat` — Periodic alive signal with version
- `environment` — Detection results array
- `stream_chunk` — Live stream JPEG fragment (idx/total/data)
- `error` — Error code + message

## Supported Models

| Model | Type | Input | Output | Use Case |
|-------|------|-------|--------|----------|
| **YOLOX** | Detector | 640×640 uint8 | boxes + scores + classes | Primary, fast, 80 COCO classes |
| **MobileNetV3** | Classifier | 224×224 float32 | 1000 ImageNet logits | Lightweight fallback |
| **RF-DETR** | Detector | 560×560 float32 | boxes + logits + classes | High accuracy, Android-connected only |

## Key Features
-   **Hybrid Inference**: Low-latency edge processing with multi-model support
-   **Offline First**: Standalone TTS mode when Android not connected
-   **Connected Intelligence**: Gemini-powered natural language descriptions when online
-   **Face Recognition**: MLKit + MobileFaceNet with persistent face database
-   **OCR**: On-demand text reading via ML Kit
-   **Live Stream**: BLE-chunked MJPEG from Pi camera (~2 fps)
-   **Secure OTA**: Signed updates verified before application
-   **High-Priority Alerts**: Traffic lights and stop signs bypass silence timer
