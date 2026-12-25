package com.hoozter.outio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StereoProcessorTest {
    @Test fun changingGroupToneDoesNotOverwriteIndividualPresets() {
        val baseline = ToneSettings(enabled = true, mid = 2)
        val edith = ToneSettings(enabled = true, bass = 4)
        val elsa = ToneSettings(enabled = true, treble = -3)
        val group = ToneSettings(enabled = true, mid = -1)
        val profiles = ToneProfiles(default = baseline).edit("edith", edith).edit("elsa", elsa).edit(null, group)
        assertEquals(edith, profiles.forOutput("edith"))
        assertEquals(elsa, profiles.forOutput("elsa"))
        assertEquals(group, profiles.forOutput(null))
        assertEquals(baseline, profiles.forOutput("kitchen"))
    }

    @Test fun flatAndCentredLeavesPcmIntact() {
        val original = pcm(12345, -12345, -32768, 32767)
        val output = original.copyOf()
        StereoProcessor().process(output, output.size, ToneSettings(enabled = true), 0)
        assertArrayEquals(original, output)
    }

    @Test fun balanceAttenuatesOnlyTheOppositeChannelAndOnlyValidBytes() {
        val processor = StereoProcessor()
        val left = pcm(12000, -12000, 300, -300)
        processor.process(left, 4, ToneSettings(), -50)
        assertArrayEquals(pcm(12000, -6000, 300, -300), left)

        val right = pcm(-32768, 32767)
        processor.process(right, right.size, ToneSettings(), 100)
        assertArrayEquals(pcm(0, 32767), right)
    }

    @Test fun bassCutMostlyAffectsLowFrequencies() {
        fun level(hz: Int): Int {
            val frames = 4_410
            val pcm = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
            repeat(frames) {
                val value = (10_000 * sin(2 * PI * hz * it / LiveWavServer.SAMPLE_RATE)).toInt().toShort()
                pcm.putShort(value).putShort(value)
            }
            StereoProcessor().process(pcm.array(), pcm.capacity(), ToneSettings(true, bass = -12), 0)
            return (frames / 2 until frames).maxOf {
                val left = pcm.getShort(it * 4)
                assertEquals(left, pcm.getShort(it * 4 + 2))
                abs(left.toInt())
            }
        }
        assertTrue(level(50) < 4000)
        assertTrue(level(1500) > 9000)
    }

    @Test fun recognisesBondedStereoPairWithoutMistakingTheatreForPair() {
        assertTrue(isSonosStereoPair("RINCON_LEFT", "RINCON_LEFT:LF,LF;RINCON_RIGHT:RF,RF;RINCON_SUB:SW"))
        assertFalse(isSonosStereoPair("RINCON_BAR", "RINCON_BAR:LF,RF;RINCON_REAR:LR;RINCON_SUB:SW"))
        assertFalse(isSonosStereoPair("RINCON_LEFT", "RINCON_LEFT:LF"))
        assertFalse(isSonosStereoPair("RINCON_LEFT", ""))
    }

    private fun pcm(vararg samples: Int): ByteArray = ByteBuffer.allocate(samples.size * 2)
        .order(ByteOrder.LITTLE_ENDIAN).apply { samples.forEach { putShort(it.toShort()) } }.array()
}
