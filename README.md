# EchoVision

EchoVision is an innovative assistive-vision system that combines a wearable edge device with an Android mobile hub to provide users with real-time environmental awareness and object detection. The wearable edge component captures live video and utilizes on-device TensorFlow Lite models—such as YOLOX and MobileNet—to identify objects and obstacles, offering standalone text-to-speech feedback or communicating rich data to the Android application. By leveraging low-latency Bluetooth Low Energy for control and a high-bandwidth, HMAC-secured Wi-Fi Direct connection for streaming visual data, EchoVision ensures a responsive, secure, and reliable experience designed to aid users in navigating their surroundings.

## Project Structure

This repository is organized as follows:

-   **`main/android/`**: The Android application source code (Hub).
-   **`main/edge/`**: The Python source code for the wearable device, including models and communication bridges.
-   **`main/scripts/`**: Setup and maintenance scripts for installing dependencies, generating keys, etc.
-   **`docs/`**: Detailed project documentation.

## Documentation

Comprehensive documentation is available in the `docs/` directory:

-   [Architecture Overview](docs/architecture.md): Understand the hybrid system design.
-   [Edge System Details](docs/edge_system.md): Learn about `bootstrap.py`, `main.py`, and the OTA mechanism.
-   [Pairing & Communication](docs/pairing_and_communication.md): Details on BLE characteristics and P2P image transfer.
-   [Helper Scripts](docs/scripts.md): Guide to setup and installation scripts.

For a high-level index, see the [Documentation README](docs/README.md).

## Quick Start (Edge Device)

To set up the edge device (e.g., Raspberry Pi):

1.  Navigate to the scripts directory:
    ```bash
    cd main/scripts
    ```
2.  Install dependencies:
    ```bash
    ./install_pi_deps.sh
    ```
3.  Configure P2P:
    ```bash
    ./setup_p2p.sh
    ```
4.  Run the application (via bootstrap):
    ```bash
    cd ../edge/src
    python3 bootstrap.py
    ```

For detailed instructions, refer to the documentation in `docs/`.
