# Pairing and image transfer

Android sends CONNECT over BLE to begin an application session. The optional QR utility uses the Pi camera to scan a code displayed by the phone. Its stored secret does not authenticate the image sockets.

The BLE service uses UUID `0000ffe0-0000-1000-8000-00805f9b34fb`. The first field ends in `ffe1` for telemetry notifications, `ffe2` for commands and `ffe3` for frame triggers.

| Trigger | Frame type |
| --- | --- |
| 1 | full_frame or person_crop |
| 2 | ocr_frame |
| 3 | auto_ocr_frame |
| 4 | doc_scan_frame |

A trigger opens the Android TCP listener on port 8988. One connection carries one JPEG. The Pi sends a four-byte big-endian length, a UTF-8 JSON header with Unix seconds in `ts` and the type in `frame_type`, another four-byte length and the JPEG. The receiver limits headers to 4096 bytes, images to 5,000,000 bytes and dimensions to 4096 per side. Keep the clocks within five seconds. The live preview uses a separate length-prefixed JPEG stream on TCP 8989.

Use a trusted LAN or Wi-Fi Direct group. Android supplies `stream_host` over BLE. Only a P2P interface may fall back to the group owner address. Neither TCP channel provides encryption or peer authentication.

## BLE transport in 2.2

Upgrade the Pi and Android app together. Earlier clients cannot reassemble fragmented JSON. Both sides send complete UTF-8 messages up to 20 bytes directly. Longer messages use 17-byte payloads with a three-byte prefix of 0xff, zero-based packet index and final flag (0 or 1). The message limit is 4096 bytes. A missing packet discards the partial message. The next index zero starts fresh. Android serializes command writes and waits for connect_ack before reporting Connected. The Pi transmits notifications from a bounded queue on its event loop and drops excess environment telemetry when the queue backs up.

BLE connection acknowledgement establishes application readiness only. It does not prove device identity. Use the system in a controlled environment.
