package com.platinumoon.echovision.p2p

import java.io.DataInputStream
internal fun DataInputStream.readBlock(limit: Int): ByteArray {
    val length = readInt()
    require(length in 1..limit)
    return ByteArray(length).also { readFully(it) }
}
