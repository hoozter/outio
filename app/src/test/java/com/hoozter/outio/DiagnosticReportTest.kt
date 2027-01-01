package com.hoozter.outio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticReportTest {
    @Test
    fun keepsRecentEventsAcrossRestoreAndFitsEachEventOnOneLine() {
        val trace = DiagnosticTrace(2)
        trace.record("new\nconnection")
        trace.restore(listOf("older event", "last saved event"))
        trace.record("stop")

        val lines = trace.snapshot()
        assertEquals(2, lines.size)
        assertTrue(lines[0].endsWith("new connection"))
        assertTrue(lines[1].endsWith("stop"))
        assertFalse(lines.any { '\n' in it })
    }

    @Test
    fun describesExceptionsWithoutIncludingTheirRawMessages() {
        val message = "error for http://192.0.2.1/stream.wav?cast=private"
        assertEquals("IOException", java.io.IOException(message).diagnosticType())
        assertEquals("HTTP 500, receiver code 701", ReceiverHttpException(500, 701, message).diagnosticType())
    }
}
