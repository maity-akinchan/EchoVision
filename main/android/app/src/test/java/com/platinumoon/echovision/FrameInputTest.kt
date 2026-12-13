package com.platinumoon.echovision

import com.platinumoon.echovision.p2p.readBlock
import java.io.DataInputStream
import java.io.EOFException
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class FrameInputTest {
    private fun read(vararg bytes: Byte) = DataInputStream(bytes.inputStream()).readBlock(3)

    @Test fun acceptsLimit() = assertArrayEquals(byteArrayOf(1, 2, 3), read(0, 0, 0, 3, 1, 2, 3))

    @Test(expected = EOFException::class)
    fun rejectsPartialPayload() { read(0, 0, 0, 2, 1) }

    @Test(expected = EOFException::class)
    fun rejectsPartialPrefix() { read(0, 0) }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsOversize() { read(127, -1, -1, -1) }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNegative() { read(-1, -1, -1, -1) }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsEmpty() { read(0, 0, 0, 0) }
}
