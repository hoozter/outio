package com.hoozter.outio

import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

internal data class ToneSettings(
    val enabled: Boolean = false,
    val bass: Int = 0,
    val mid: Int = 0,
    val treble: Int = 0
)

internal data class ToneProfiles(
    val default: ToneSettings = ToneSettings(),
    val group: ToneSettings? = null,
    val rooms: Map<String, ToneSettings> = emptyMap()
) {
    fun forOutput(id: String?) = (if (id == null) group else rooms[id]) ?: default

    fun edit(id: String?, settings: ToneSettings): ToneProfiles = if (id == null) {
        copy(group = settings.takeUnless { it == default })
    } else {
        copy(rooms = if (settings == default) rooms - id else rooms + (id to settings))
    }
}

/** Processes interleaved little-endian PCM in place, before the receiver reads it. */
internal class StereoProcessor {
    private var tone = ToneSettings()
    private var equalizing = false
    private var bassDelta = 0f
    private var midGain = 1f
    private var trebleDelta = 0f
    private val low = FloatArray(2)
    private val belowHigh = FloatArray(2)

    fun process(pcm: ByteArray, count: Int, settings: ToneSettings, balance: Int) {
        if (settings != tone) updateTone(settings)
        if (!equalizing && balance == 0) return

        val leftGain = 1f - balance.coerceIn(0, 100) / 100f
        val rightGain = 1f + balance.coerceIn(-100, 0) / 100f
        for (frame in 0..(count - 4) step 4) {
            apply(pcm, frame, 0, leftGain)
            apply(pcm, frame + 2, 1, rightGain)
        }
    }

    private fun updateTone(settings: ToneSettings) {
        tone = settings
        val wasEqualizing = equalizing
        equalizing = tone.enabled && (tone.bass != 0 || tone.mid != 0 || tone.treble != 0)
        if (!equalizing) return

        if (!wasEqualizing) {
            low.fill(0f)
            belowHigh.fill(0f)
        }
        // Make room for boosts before converting back to 16-bit PCM.
        val headroom = maxOf(0, tone.bass, tone.mid, tone.treble)
        midGain = gain(tone.mid - headroom)
        bassDelta = gain(tone.bass - headroom) - midGain
        trebleDelta = gain(tone.treble - headroom) - midGain
    }

    private fun apply(pcm: ByteArray, offset: Int, channel: Int, balanceGain: Float) {
        if (!equalizing && balanceGain == 1f) return
        val input = ((pcm[offset].toInt() and 0xff) or (pcm[offset + 1].toInt() shl 8)).toFloat()
        val filtered = if (equalizing) {
            low[channel] += LOW * (input - low[channel])
            belowHigh[channel] += HIGH * (input - belowHigh[channel])
            input * midGain + low[channel] * bassDelta + (input - belowHigh[channel]) * trebleDelta
        } else input
        val output = (filtered * balanceGain).roundToInt().coerceIn(-32768, 32767)
        pcm[offset] = output.toByte()
        pcm[offset + 1] = (output shr 8).toByte()
    }

    private companion object {
        val LOW = coefficient(250)
        val HIGH = coefficient(4_000)
        fun coefficient(hz: Int) = (1 - exp(-2 * Math.PI * hz / LiveWavServer.SAMPLE_RATE)).toFloat()
        fun gain(db: Int) = 10.0.pow(db / 20.0).toFloat()
    }
}
