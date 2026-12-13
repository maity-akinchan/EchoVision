package com.platinumoon.echovision.connection.pi

internal fun blePackets(data: ByteArray): List<ByteArray> {
    require(data.size <= 4096)
    if (data.size <= 20) return listOf(data)
    return data.indices.step(17).map { offset ->
        val end = minOf(offset + 17, data.size)
        byteArrayOf(-1, (offset / 17).toByte(), if (end == data.size) 1 else 0) +
            data.copyOfRange(offset, end)
    }
}

internal class BleDecoder {
    private val buffer = java.io.ByteArrayOutputStream()

    fun accept(data: ByteArray): ByteArray? {
        if (data.isEmpty() || data[0].toInt() != -1) {
            buffer.reset()
            return data
        }
        if (data.size < 4) {
            buffer.reset()
            return null
        }
        val index = data[1].toInt() and 255
        val last = data[2].toInt()
        if (index == 0) buffer.reset()
        if (buffer.size() != index * 17 || last !in 0..1 || data.size > 20 ||
            (last == 0 && data.size != 20) || buffer.size() + data.size - 3 > 4096) {
            buffer.reset()
            return null
        }
        buffer.write(data, 3, data.size - 3)
        return if (last == 1) buffer.toByteArray().also { buffer.reset() } else null
    }
}
