import asyncio
import logging
from bless import BlessServer, GATTCharacteristicProperties, GATTAttributePermissions

logging.basicConfig(level=logging.DEBUG, format="%(asctime)s [%(levelname)s] %(message)s")
log = logging.getLogger("test_ble")

SERVICE_UUID = "0000ffe0-0000-1000-8000-00805f9b34fb"
TX_UUID      = "0000ffe1-0000-1000-8000-00805f9b34fb"
RX_UUID      = "0000ffe2-0000-1000-8000-00805f9b34fb"

def rx_handler(request):
    val = request.value.decode("utf-8").strip()
    log.info(f"Received from Android: {val}")
    return request.value

async def run_server():
    server = BlessServer(name="EchoVision")
    await server.add_new_service(SERVICE_UUID)
    await server.add_new_characteristic(
        SERVICE_UUID, TX_UUID,
        GATTCharacteristicProperties.notify, b"",
        GATTAttributePermissions.readable)
    await server.add_new_characteristic(
        SERVICE_UUID, RX_UUID,
        GATTCharacteristicProperties.write, b"",
        GATTAttributePermissions.writeable)
    server.write_request_func = rx_handler
    
    log.info("Starting BLE Server advertising...")
    try:
        await server.start()
        log.info("BLE Server started. Waiting for connections...")
        while True:
            await asyncio.sleep(1)
    except Exception as e:
        log.error(f"Failed to start BLE server: {e}")

if __name__ == "__main__":
    asyncio.run(run_server())
