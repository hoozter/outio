package com.hoozter.outio

import com.hoozter.outio.airplay.encodeAirPlayLabel
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Test

class AirPlayLabelTest {
    @Test fun castLabelUsesUtf8ByteLengths() {
        val bytes = ByteBuffer.wrap(encodeAirPlayLabel(CAST_STREAM_LABEL))
        fun tag() = String(ByteArray(4).also { bytes.get(it) }, Charsets.US_ASCII)
        fun string() = String(ByteArray(bytes.int).also { bytes.get(it) }, Charsets.UTF_8)
        assertEquals("mlit", tag())
        assertEquals(bytes.capacity() - 8, bytes.int)
        assertEquals("minm", tag())
        assertEquals(CAST_STREAM_LABEL, string())
        assertEquals(0, bytes.remaining())
    }
}
