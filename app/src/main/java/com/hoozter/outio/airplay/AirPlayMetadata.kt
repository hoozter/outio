package com.hoozter.outio.airplay

import java.nio.ByteBuffer

/** DMAP label for the cast stream. */
internal fun encodeAirPlayLabel(title: String): ByteArray {
    val name = title.toByteArray(Charsets.UTF_8)
    val contents = 8 + name.size
    return ByteBuffer.allocate(8 + contents)
        .put("mlit".toByteArray(Charsets.US_ASCII)).putInt(contents)
        .put("minm".toByteArray(Charsets.US_ASCII)).putInt(name.size).put(name)
        .array()
}
