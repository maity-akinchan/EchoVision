# EchoVision Documentation

Welcome to the EchoVision project documentation. EchoVision is an assistive-vision system that combines a wearable edge device with an Android mobile hub to provide real-time object detection and spatial awareness.

## Documentation Index

-   [Architecture](architecture.md): Overview of the system components and how they interact.
-   [Edge System](edge_system.md): Detailed explanation of the software running on the wearable device, including the bootstrap process and OTA updates.
-   [Pairing and Communication](pairing_and_communication.md): Information on how the Android Hub and Edge Device communicate via BLE and P2P Wi-Fi Direct.
-   [Helper Scripts](scripts.md): Documentation for setup and maintenance scripts.

## Project Structure

-   `main/android/`: Source code for the Android application.
-   `main/edge/`: Source code for the Edge device (Python scripts and models).
-   `main/scripts/`: Helper scripts for installation, key generation, etc.
-   `ota_keys/`: Directory for storing keys used for OTA update signing.
