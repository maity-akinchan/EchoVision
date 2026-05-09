# EchoVision Architecture

EchoVision is an assistive-vision system designed to help users understand their environment through object detection and spatial awareness. It utilizes a hybrid architecture combining a wearable edge device and a mobile hub.

## System Overview

The system consists of two primary components:
1.  **Android Hub**: A mobile application that serves as the user interface, configuration controller, and high-level processor.
2.  **Edge Device**: An embedded system (e.g., Raspberry Pi) equipped with a camera, running inference models and communicating with the Android Hub.

```mermaid
graph TD
    subgraph Android Hub
        A[UI Status Screen] --> B[BLE Client]
        A --> C[P2P Bridge Client]
    end
    subgraph Edge Device
        D[Camera] --> E[Inference Engine]
        E --> F[YOLOX / MobileNet]
        E --> G[TTS / Audio]
        H[BLE Server] --> I[Settings / Control]
        J[P2P Bridge Server] --> K[Image Transfer]
        
        B <--> H
        C <--> J
    end
```

## Component Breakdown

### 1. Android Hub
The Android application is the primary interface for the user. It handles:
-   **Device Pairing**: Securely pairing with the edge device via QR codes.
-   **Status Monitoring**: Displaying connection status, battery, and system health.
-   **Settings Management**: Configuring inference models, volume, and language.
-   **Data Reception**: Receiving object detection results and cropped images over BLE and P2P.

### 2. Edge Device
The edge device is the core processing unit for vision tasks. It runs:
-   **Bootstrap Process (`bootstrap.py`)**: An immutable entry point that manages the lifecycle of the system and handles OTA updates.
-   **Main Engine (`main.py`)**: Runs two concurrent processes:
    -   **Inference Engine**: Captures video, runs motion detection, and performs object detection using TFLite models (YOLOX or MobileNet).
    -   **BLE Server**: Manages the GATT server for communication with the Android app.

## Communication Channels

-   **Bluetooth Low Energy (BLE)**: Used for control commands, settings synchronization, heartbeat signals, and low-bandwidth telemetry.
-   **P2P Bridge**: Used for high-bandwidth data transfer, such as sending cropped images of detected objects from the Edge device to the Android Hub.

## Key Features
-   **Hybrid Inference**: Low-latency edge processing combined with robust mobile hub fallback.
-   **Offline First**: Can operate in standalone mode with text-to-speech (TTS) announcements if the Android hub is not connected.
-   **Secure OTA**: Signed updates verified on the device before application.
