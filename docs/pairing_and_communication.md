# EchoVision Pairing and Communication

EchoVision relies on two primary communication channels between the Android Hub and the Edge Device: **Bluetooth Low Energy (BLE)** for control and telemetry, and **Wi-Fi Direct (P2P)** for high-bandwidth data transfer (like images).

## 1. Device Pairing

To establish a secure connection, devices must be paired. EchoVision uses a QR code-based pairing mechanism to exchange security keys.

### Pairing Flow
1.  **Generate Secret**: The edge device generates a unique device secret and encodes it into a QR code (handled by `qr_pairing.py` or similar).
2.  **Scan QR**: The user scans the QR code using the Android Hub.
3.  **Key Exchange**: The Android app extracts the secret and stores it. This secret is used to generate HMAC tokens for securing the P2P connection.
4.  **MAC Allowlisting**: Upon successful pairing, the Android app's MAC address is added to the edge device's allowlist (`paired_devices.json`).

## 2. Bluetooth Low Energy (BLE)

BLE is the primary channel for low-latency control and status updates. The edge device runs a GATT server.

### UUIDs
-   **Service UUID**: `0000ffe0-0000-1000-8000-00805f9b34fb`
-   **TX Characteristic** (Notify): `0000ffe1-0000-1000-8000-00805f9b34fb`
    -   Used by the Edge device to send data to the Android app (heartbeat, detection results, errors).
-   **RX Characteristic** (Write): `0000ffe2-0000-1000-8000-00805f9b34fb`
    -   Used by the Android app to send commands to the Edge device (connect, disconnect, update settings).
-   **Trigger Characteristic** (Notify): `0000ffe3-0000-1000-8000-00805f9b34fb`
    -   Used to send fast trigger signals (e.g., when a person is detected).

### Message Formats
Messages are typically JSON strings.
-   **Heartbeat**: `{"type": "heartbeat", "ts": 123456789, "v": "1.0.0"}`
-   **Environment Data**: `{"type": "environment", "detections": [...]}`

## 3. P2P Bridge (Wi-Fi Direct)

For high-bandwidth data like streaming or sending cropped images of detected objects, EchoVision uses a P2P bridge over Wi-Fi Direct.

### Process Flow (`p2p_bridge.py`)
1.  **Trigger**: `main.py` detects an object (e.g., a person), saves a cropped image, and writes the path to `/tmp/.ev_crop_path`.
2.  **Interface Detection**: `p2p_bridge.py` waits for a Wi-Fi Direct interface (prefixed with `p2p`) to become active.
3.  **Connection**: It connects to the Android Hub (acting as Group Owner) on **Port 8988**.
4.  **Handshake**:
    -   The Edge device sends a 32-byte HMAC-SHA256 token derived from the shared secret and a timestamp.
    -   The Android app verifies the token and responds with a `0x01` byte to accept.
5.  **Data Transfer**: The Edge device sends a 4-byte network-byte-order length prefix followed by the JPEG image data.
6.  **Cleanup**: The image file is deleted after successful transfer or failure after retries.
