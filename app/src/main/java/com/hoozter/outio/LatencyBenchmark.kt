package com.hoozter.outio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class BenchmarkTarget(val room: Room) {
    val members = setOf(room.id)
    val profiles get() = StreamProfile.entries.filter { it.protocol in room.routes }

    fun profile(preferred: StreamProfile) = preferred.takeIf { it.protocol in room.routes } ?: profiles.first()
}

internal fun OutioState.benchmarkTarget(id: String): BenchmarkTarget? {
    val room = rooms.firstOrNull { it.id == id && it.routes.isNotEmpty() } ?: return null
    if ((topology.groupFor(id)?.members?.size ?: 1) > 1) return null
    return BenchmarkTarget(room)
}

internal object BenchmarkLevel {
    const val MIN = 14
    const val INITIAL_MAX = 22
    const val MAX = 26

    fun initial(prior: Int) = prior.coerceIn(MIN, INITIAL_MAX)
    fun increase(current: Int) = (current + 6).coerceAtMost(MAX)
}

internal data class BenchmarkResult(
    val profile: StreamProfile,
    val startupMs: Int? = null,
    val delays: List<Int> = emptyList(),
    val interruptions: Long = 0,
    val error: String? = null
) {
    val medianMs: Int? get() = delays.sorted().let {
        if (it.isEmpty()) null else (it[(it.size - 1) / 2] + it[it.size / 2]) / 2
    }
    val reliable get() = error == null && delays.size == PulseProbe.offsets.size &&
        interruptions == 0L && delays.max() - delays.min() <= 100
}

internal data class BenchmarkReport(
    val receiver: String,
    val rooms: List<String>,
    val roomLabel: String,
    val compare: Boolean,
    val profiles: List<StreamProfile>,
    val results: List<BenchmarkResult> = emptyList(),
    val members: Set<String> = rooms.toSet(),
    val measurement: BenchmarkMeasurement? = null
) {
    val complete get() = profiles.size == results.size
    val remainingProfiles get() = profiles.drop(results.size)

    val recommendation: BenchmarkResult? get() {
        if (!compare || !complete) return null
        val reliable = results.filter(BenchmarkResult::reliable).sortedBy { it.medianMs }
        val best = reliable.firstOrNull() ?: return null
        val next = reliable.getOrNull(1) ?: return null
        val spread = maxOf(20, best.delays.max() - best.delays.min(), next.delays.max() - next.delays.min())
        return best.takeIf { requireNotNull(next.medianMs) - requireNotNull(it.medianMs) > spread }
    }

    fun encode(): String = JSONObject()
        .put("receiver", receiver).put("rooms", JSONArray(rooms)).put("label", roomLabel)
        .put("compare", compare).put("profiles", JSONArray(profiles.map(StreamProfile::name)))
        .put("members", JSONArray(members.toList()))
        .put("results", JSONArray(results.map { result ->
            JSONObject().put("profile", result.profile.name).put("startup", result.startupMs)
                .put("delays", JSONArray(result.delays)).put("interruptions", result.interruptions).put("error", result.error)
        })).toString()

    companion object {
        fun decode(encoded: String): BenchmarkReport {
            val json = JSONObject(encoded)
            val plans = json.getJSONArray("profiles")
            val rooms = json.getJSONArray("rooms")
            val results = json.getJSONArray("results")
            val members = json.optJSONArray("members") ?: rooms
            return BenchmarkReport(json.getString("receiver"),
                (0 until rooms.length()).map(rooms::getString), json.getString("label"), json.getBoolean("compare"),
                (0 until plans.length()).map { StreamProfile.valueOf(plans.getString(it)) },
                (0 until results.length()).map { index ->
                    val result = results.getJSONObject(index)
                    val delays = result.getJSONArray("delays")
                    BenchmarkResult(StreamProfile.valueOf(result.getString("profile")),
                        result.optInt("startup").takeIf { it > 0 },
                        (0 until delays.length()).map(delays::getInt), result.getLong("interruptions"),
                        result.optString("error").ifBlank { null })
                }, (0 until members.length()).mapTo(mutableSetOf(), members::getString))
        }
    }
}

// Reuse a single measurement during the same app session and on the same Wi-Fi network.
internal data class BenchmarkMeasurement(val elapsedMs: Long, val network: Long)

internal fun BenchmarkTarget.plan(
    current: StreamProfile, compare: Boolean, recent: BenchmarkReport?, now: BenchmarkMeasurement
): BenchmarkReport {
    val selected = profile(current)
    val candidates = if (compare) (listOf(selected) + profiles).distinct() else listOf(selected)
    val saved = recent?.measurement
    val reuse = if (compare && recent != null && !recent.compare && recent.complete && recent.receiver == room.id &&
        recent.members == members && saved != null && saved.network == now.network &&
        now.elapsedMs - saved.elapsedMs in 0L..300_000L
    ) recent.results.singleOrNull()?.takeIf { it.reliable && it.profile in candidates } else null
    val planned = if (reuse == null) candidates else listOf(reuse.profile) + (candidates - reuse.profile)
    return BenchmarkReport(room.id, listOf(room.id), room.name, compare, planned, listOfNotNull(reuse), members)
}

internal object PulseProbe {
    const val RATE = 48_000
    const val WINDOW = 480
    const val FREQUENCY = 1_600
    const val DURATION_MS = 16_800L
    const val TONE_MS = 150
    const val DEFAULT_MAX_DELAY_MS = 2_700
    const val GOOGLE_CAST_MAX_DELAY_MS = 15_000
    val amplitudes = listOf(12_000, 15_000, 18_000)
    val offsets = listOf(1_000, 2_500, 4_450, 6_950, 10_000, 13_450)

    data class Point(val nanos: Long, val strength: Double)

    fun delays(origin: Long, points: List<Point>, maxDelayMs: Int = DEFAULT_MAX_DELAY_MS): List<Int> {
        if (points.size < 60) return emptyList()
        val powers = points.map(Point::strength).sorted()
        val quiet = powers[powers.size / 2]
        val peaks = powers[(powers.size * 995 / 1000).coerceAtMost(powers.lastIndex)]
        val threshold = maxOf(5.0, quiet * 6, peaks * .035)
        val onsets = mutableListOf<Int>()
        var count = 0
        var start = 0L
        var last = 0L
        for (point in points) {
            if (point.strength < threshold) {
                count = 0
                continue
            }
            if (count == 0) start = point.nanos
            count++
            if (count == 3 && start - last >= 100_000_000L) {
                onsets += ((start - origin) / 1_000_000.0).roundToInt()
                last = start
            }
        }

        val matches = onsets.flatMap { heard ->
            offsets.mapNotNull { sent -> (heard - sent).takeIf { it in 0..maxDelayMs } }
        }.map { estimate ->
            offsets.mapNotNull { sent ->
                onsets.minByOrNull { kotlin.math.abs(it - sent - estimate) }
                    ?.let { it - sent }
                    ?.takeIf { it in 0..maxDelayMs && kotlin.math.abs(it - estimate) <= 75 }
            }
        }
        val ranked = matches.distinct().sortedWith(compareByDescending<List<Int>> { it.size }
            .thenBy { if (it.isEmpty()) Int.MAX_VALUE else it.max() - it.min() })
        // A few accidental tones do not produce a usable latency estimate.
        return ranked.firstOrNull()?.takeIf { it.size >= 4 }.orEmpty()
    }
}

internal class AcousticBenchmark(private val phoneAudio: PhoneAudio) {
    @SuppressLint("MissingPermission")
    suspend fun measure(amplitude: Int, maxDelayMs: Int = PulseProbe.DEFAULT_MAX_DELAY_MS): List<Int> {
        val window = PulseProbe.WINDOW
        val rate = PulseProbe.RATE
        val duration = PulseProbe.DURATION_MS
        val listenDuration = duration + (maxDelayMs - PulseProbe.DEFAULT_MAX_DELAY_MS)
        val sine = DoubleArray(window) { sin(2 * PI * PulseProbe.FREQUENCY * it / rate) }
        val cosine = DoubleArray(window) { cos(2 * PI * PulseProbe.FREQUENCY * it / rate) }
        val waveform = ShortArray((rate * duration / 1_000).toInt())
        for (offset in PulseProbe.offsets) {
            val start = offset * rate / 1_000
            val frames = rate * PulseProbe.TONE_MS / 1_000
            repeat(frames) { i ->
                val fade = minOf(1.0, minOf(i, frames - i) / 240.0)
                waveform[start + i] = (amplitude * fade * sine[i % window]).roundToInt().toShort()
            }
        }

        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val speaker = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(pcm)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(waveform.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
        var microphone: AudioRecord? = null
        try {
            check(speaker.write(waveform, 0, waveform.size) == waveform.size) { "Could not load test tones" }
            val minimum = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, pcm)
            check(minimum > 0) { "Microphone recording unavailable" }
            val mic = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(pcm)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(maxOf(minimum, 8192)).build()
            microphone = mic
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Microphone did not start" }
            speaker.play()
            val started = System.nanoTime()
            val output = AudioTimestamp()
            val input = AudioTimestamp()
            val frames = ShortArray(window)
            val points = ArrayList<PulseProbe.Point>((listenDuration / 10).toInt() + 1)
            var captureFrames = 0L
            var origin = 0L
            var muted = false
            while (System.nanoTime() - started < listenDuration * 1_000_000) {
                currentCoroutineContext().ensureActive()
                val count = mic.read(frames, 0, window, AudioRecord.READ_BLOCKING)
                check(count == window) { "Microphone read failed ($count)" }
                if (!muted && System.nanoTime() - started >= 300_000_000) {
                    phoneAudio.mute()
                    check(phoneAudio.isQuiet()) { "Could not quiet the phone speaker for measurement" }
                    muted = true
                }
                if (origin == 0L && speaker.getTimestamp(output) && output.framePosition > 0) {
                    origin = output.nanoTime - output.framePosition * 1_000_000_000L / rate
                }
                if (mic.getTimestamp(input, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                    val time = input.nanoTime + (captureFrames - input.framePosition) * 1_000_000_000L / rate
                    var re = 0.0
                    var im = 0.0
                    for (i in frames.indices) {
                        re += frames[i] * cosine[i]
                        im += frames[i] * sine[i]
                    }
                    points += PulseProbe.Point(time, hypot(re, im) * 2 / window)
                }
                captureFrames += count
            }
            check(origin != 0L && points.size >= 60) { "Audio timestamps unavailable" }
            check(phoneAudio.isQuiet()) { "Phone audio changed during measurement" }
            return PulseProbe.delays(origin, points, maxDelayMs)
        } finally {
            microphone?.release()
            speaker.release()
        }
    }
}
