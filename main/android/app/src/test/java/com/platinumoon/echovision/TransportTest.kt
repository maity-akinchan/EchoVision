package com.platinumoon.echovision

import com.platinumoon.echovision.connection.pi.BleDecoder
import com.platinumoon.echovision.connection.pi.blePackets
import com.platinumoon.echovision.ml.detectionBox
import org.junit.Assert.*
import org.junit.Test

class TransportTest {
    @Test fun roundTrip() {
        for (size in listOf(1, 20, 21, 34, 4096)) {
            val data = ByteArray(size) { it.toByte() }
            val packets = blePackets(data)
            assertTrue(packets.all { it.size <= 20 })
            val decoder = BleDecoder()
            assertArrayEquals(data, packets.mapNotNull { decoder.accept(it) }.single())
        }
    }

    @Test fun lostPacket() {
        val decoder = BleDecoder()
        val parts = blePackets(ByteArray(45))
        assertNull(decoder.accept(parts.first()))
        assertNull(decoder.accept(parts.last()))
        assertArrayEquals(byteArrayOf(1), decoder.accept(byteArrayOf(1)))
    }

    @Test fun normalizedAndPixelCoordinatesAgree() {
        val expected = floatArrayOf(.25f, .25f, .75f, .75f)
        assertArrayEquals(expected, detectionBox(.5f, .5f, .5f, .5f, 640, 320), .001f)
        assertArrayEquals(expected, detectionBox(320f, 160f, 320f, 160f, 640, 320), .001f)
    }

    @Test fun invalidBoxes() {
        assertNull(detectionBox(Float.NaN, .5f, .5f, .5f, 640, 320))
        assertNull(detectionBox(.5f, .5f, -1f, .5f, 640, 320))
    }
}
