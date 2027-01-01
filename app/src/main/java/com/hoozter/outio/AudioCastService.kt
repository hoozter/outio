package com.hoozter.outio

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.VolumeProvider
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import kotlin.concurrent.thread

class AudioCastService : Service() {
    private val outio get() = (application as OutioApplication).outio
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var capture: Capture? = null
    @Volatile private var link: WifiLink? = null
    @Volatile private var group: SonosGroup? = null
    @Volatile private var receiver: ReceiverPlayback? = null
    @Volatile private var receiverId: String? = null
    @Volatile private var testStream: LiveWavServer? = null
    @Volatile private var operation: Job? = null
    @Volatile private var stopping = false
    private var remote: MediaSession? = null
    private var provider: VolumeProvider? = null
    private var topologyMonitor: Job? = null
    private var phoneMuteJob: Job? = null
    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> if (foreground) requestStop("Stop requested by user") else stopSelf()
            START -> if (!foreground) {
                try {
                    val test = intent.getStringExtra(BENCHMARK)
                    val projection = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    val types = if (test != null && Build.VERSION.SDK_INT >= 30) {
                        projection or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    } else projection
                    startForeground(NOTIFICATION, notification(if (test == null) "Starting cast…" else "Testing cast delay…"), types)
                    foreground = true
                    outio.service = this
                    val consent = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(CONSENT, Intent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(CONSENT)
                    }
                    checkNotNull(consent) { "Android audio sharing needs approval" }
                    outio.update { it.copy(phase = if (test == null) CastPhase.Starting else CastPhase.Testing,
                        message = null, sonosRestoreNotice = null) }
                    operation = outio.scope.launch {
                        try {
                            outio.castLock.withLock {
                                if (test == null) begin(consent)
                                else benchmark(consent, test, requireNotNull(intent.getStringExtra(BENCHMARK_ROOM)),
                                    StreamProfile.valueOf(requireNotNull(intent.getStringExtra(BENCHMARK_PROFILE))))
                            }
                            if (test != null) requestStop("Delay test finished")
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            outio.failure(if (test == null) "Start cast" else "Test cast delay", error)
                            requestStop("Startup or test failed: ${error.diagnosticType()}")
                        }
                    }
                } catch (error: Exception) {
                    outio.failure("Start audio sharing", error)
                    if (foreground) requestStop("Android audio sharing failed: ${error.diagnosticType()}") else stopSelf()
                }
            }
            else -> if (!foreground) stopSelf()
        }
        return START_NOT_STICKY
    }

    private suspend fun begin(consent: Intent) {
        check(outio.preferences.pending == null) { "Rescan to finish the previous Sonos session" }
        val state = outio.state.value
        val selection = state.selectable
        check(selection.isNotEmpty()) { "Select a speaker" }
        val wifi = WifiLink.current(outio.connectivity) ?: error("Connect to Wi-Fi")
        link = wifi
        val rooms = state.rooms.associateBy(Room::id)
        val profile = state.profile
        val factory = ReceiverFactory(this, wifi, outio.googleCast)
        val target = rooms.getValue(selection.first())
        outio.diagnostics.cast("Starting ${profile.label} from ${wifi.address.hostAddress} to " +
            "${target.address.hostAddress} (${selection.size} selected)")
        if (profile.protocol != CastProtocol.Sonos) {
            check(selection.size == 1) { "Select one speaker for ${profile.protocol.label}" }
        }
        val stream = factory.server(target, profile, outio.diagnostics::cast)
        try {
            val processor = StereoProcessor()
            val initialOutput = selection.singleOrNull()
            capture = createCapture(consent, stream, process = { pcm, count ->
                val current = outio.state.value
                val output = if (current.phase == CastPhase.Starting) initialOutput else current.active.singleOrNull()
                val balance = if (current.phase == CastPhase.Changing) 0 else current.balances[output] ?: 0
                processor.process(pcm, count, current.tones.forOutput(output), balance)
            })
        } catch (error: Exception) {
            stream.close()
            throw error
        }
        if (profile.protocol != CastProtocol.Sonos) {
            val connected = factory.open(target, profile, stream)
            receiver = connected
            receiverId = target.id
            connected.awaitReady(requirePlayback = false)
            outio.diagnostics.cast("Receiver ready, format ${connected.format}")
            outio.update { it.copy(active = setOf(target.id), phase = CastPhase.Live, liveFormat = connected.format) }
            presentPlayback()
            applyPhoneMute()
            monitorReceiver(connected)
            return
        }
        val session = SonosSession(SonosController(wifi), rooms, outio.preferences, outio.sonosRestore)
        stream.allow(addresses(selection))
        val restore = if (state.restoreSonos) SonosRestoreSnapshot() else null
        outio.preferences.pending = PendingCast(stream.uri, restore = restore)
        val coordinator = session.coordinator(selection)
        session.rememberBeforeCast(selection)
        val confirmed = session.configure(selection, coordinator, journal = true)
        group = confirmed
        session.rememberExpectedCast(coordinator, stream.uri)
        session.playback(confirmed, stream)
        session.awaitPlayback(coordinator, stream)
        outio.diagnostics.cast("Sonos group ready, coordinator ${rooms[coordinator]?.address?.hostAddress}, " +
            "${confirmed.members.size} rooms")
        val pending = requireNotNull(outio.preferences.pending)
        outio.preferences.pending = pending.copy(started = true,
            changes = if (pending.restore != null) pending.changes else emptyList())
        outio.update { it.copy(liveFormat = "44.1 kHz Stereo PCM") }
        updateTopology(confirmed)
        presentPlayback()
        applyPhoneMute()
        monitorTopology()
    }

    internal fun receiverFor(id: String): ReceiverPlayback? = receiver.takeIf { receiverId == id }

    private fun monitorReceiver(connected: ReceiverPlayback) {
        topologyMonitor = outio.scope.launch {
            var misses = 0
            var checks = 0
            while (true) {
                delay(3_000)
                if (++checks % 10 == 0) recordCaptureStatus()
                val stillConnected = try {
                    connected.connected()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    android.util.Log.w("Outio", "Could not check the cast receiver", error)
                    outio.diagnostics.cast("Receiver status check failed: ${error.diagnosticType()}")
                    false
                }
                if (stillConnected && misses != 0) outio.diagnostics.cast("Receiver status recovered")
                if (!stillConnected) outio.diagnostics.cast("Receiver not ready on status check ${misses + 1}")
                misses = if (stillConnected) 0 else misses + 1
                if (misses >= 2) {
                    outio.message("Receiver disconnected")
                    requestStop("Receiver disconnected after two status checks")
                    return@launch
                }
            }
        }
    }

    private suspend fun benchmark(consent: Intent, action: String, roomId: String, profile: StreamProfile) {
        check(outio.preferences.pending == null) { "Rescan to finish the previous Sonos session" }
        val state = outio.state.value
        val target = state.benchmarkTarget(roomId) ?: error("Choose a standalone speaker to measure")
        val room = target.room
        val recent = state.benchmark?.takeIf { it.receiver == roomId }
        val previous = (recent ?: outio.preferences.benchmarkFor(roomId))?.takeIf {
            !it.complete && it.members == target.members
        }
        val wifi = WifiLink.current(outio.connectivity) ?: error("Connect to Wi-Fi")
        val network = wifi.network.networkHandle
        var report = if (action == "resume" && previous != null) {
            previous
        } else {
            check(profile in target.profiles) { "That connection method is no longer available" }
            target.plan(profile, action == "compare", recent,
                BenchmarkMeasurement(android.os.SystemClock.elapsedRealtime(), network))
        }
        check(report.remainingProfiles.all { it.protocol in room.routes }) {
            "A connection method is no longer available. Rescan for speakers."
        }
        if (action == "compare") check(report.profiles.size >= 2) { "This selection has one testable connection method" }
        outio.saveBenchmark(report)
        link = wifi
        val factory = ReceiverFactory(this, wifi, outio.googleCast)
        capture = createCapture(consent, null, testOnly = true) { testStream?.publish(it) }
        var previousStreamStarted = report.results.lastOrNull()?.startupMs != null
        for (profile in report.remainingProfiles) {
            outio.update { it.copy(benchmarkProgress = profile.label) }
            val result = measureProfile(factory, profile, target, wifi, previousStreamStarted)
            previousStreamStarted = result.startupMs != null
            report = report.copy(results = report.results + result,
                measurement = BenchmarkMeasurement(android.os.SystemClock.elapsedRealtime(), network))
            outio.saveBenchmark(report)
        }
    }

    private suspend fun measureProfile(factory: ReceiverFactory, profile: StreamProfile, target: BenchmarkTarget,
                                       wifi: WifiLink, previousStreamStarted: Boolean): BenchmarkResult {
        val room = target.room
        val hasSonosControls = CastProtocol.Sonos in room.routes
        var stream: LiveWavServer? = null
        var opened: ReceiverPlayback? = null
        var levels = emptyList<TestSpeakerLevel>()
        var startup: Int? = null
        var result: BenchmarkResult
        try {
            if (hasSonosControls) {
                val control = SonosController(wifi)
                val actual = control.topology(room).groupFor(room.id)
                check(actual?.coordinator == room.id && actual.members == target.members) {
                    "Separate ${room.name} from its Sonos group before testing."
                }
                val stopped = setOf("STOPPED", "NO_MEDIA_PRESENT")
                var idle = control.transportState(room) in stopped
                if (!idle && previousStreamStarted) {
                    outio.update { it.copy(benchmarkProgress = "${profile.label} · waiting for ${room.name} to stop") }
                    idle = withTimeoutOrNull(5_000) {
                        do {
                            delay(250)
                        } while (control.transportState(room) !in stopped)
                        true
                    } == true
                    outio.update { it.copy(benchmarkProgress = profile.label) }
                }
                check(idle) {
                    "Stop playback on ${room.name} before testing"
                }
                val airPlayPlayback: (() -> ReceiverPlayback)? = if (profile.protocol == CastProtocol.AirPlay) {
                    { requireNotNull(opened) }
                } else null
                levels = listOf(TestSpeakerLevel(RoomAudio(control.volume(room), control.muted(room)),
                    { control.volume(room) }, { control.setVolume(room, it) }, { control.setMuted(room, it) },
                    airPlayPlayback))
            }
            val started = System.nanoTime()
            stream = factory.server(room, profile)
            testStream = stream
            val connected = factory.open(room, profile, stream, testing = true)
            opened = connected
            connected.awaitReady(requirePlayback = profile.protocol != CastProtocol.GoogleCast)
            startup = ((System.nanoTime() - started) / 1_000_000L).toInt()
            if (levels.isEmpty()) {
                val audio = connected.audio() ?: error("The speaker did not report its volume")
                levels = listOf(TestSpeakerLevel(audio,
                    { connected.audio()?.volume ?: error("The speaker stopped reporting its volume") },
                    connected::volume, connected::mute))
            }
            levels.forEach { it.prepare() }
            val probe = AcousticBenchmark(outio.phoneAudio)
            val maxDelay = if (profile.protocol == CastProtocol.GoogleCast) PulseProbe.GOOGLE_CAST_MAX_DELAY_MS
                else PulseProbe.DEFAULT_MAX_DELAY_MS
            var attempts = 0
            do {
                delay(550)
                val before = connected.interruptions
                val delays = probe.measure(PulseProbe.amplitudes[attempts], maxDelay)
                result = BenchmarkResult(profile, startup, delays, connected.interruptions - before,
                    "Could not hear all test tones"
                        .takeIf { delays.size < PulseProbe.offsets.size })
                android.util.Log.d("Outio", "${profile.label}: heard ${delays.size} test tones at ${levels.maxOf { it.current }}%")
                if (delays.size == PulseProbe.offsets.size || ++attempts == PulseProbe.amplitudes.size) break
                outio.update { it.copy(benchmarkProgress = "${profile.label} · retrying with louder tones") }
                levels.forEach { it.raise() }
            } while (true)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            android.util.Log.w("Outio", "Latency test failed for ${profile.label}", error)
            result = BenchmarkResult(profile, startup, error = error.message ?: "Test failed")
        } finally {
            withContext(NonCancellable) {
                try {
                    if (!hasSonosControls && levels.any { it.changed }) {
                        // A session-local volume control has to be restored while still connected.
                        // Stop sending test audio and let any queued tones finish first.
                        testStream = null
                        delay(3_200)
                        restoreTestLevels(levels)
                    }
                } catch (error: Exception) {
                    outio.failure("Restore speaker volume", error)
                    throw error
                } finally {
                    try {
                        opened?.close()
                    } finally {
                        testStream = null
                        stream?.close()
                        try {
                            if (hasSonosControls) restoreTestLevels(levels)
                        } finally {
                            outio.phoneAudio.restore()
                        }
                    }
                }
            }
        }
        return result
    }

    private suspend fun restoreTestLevels(levels: List<TestSpeakerLevel>) {
        var failure: Exception? = null
        for (level in levels) {
            try { level.restore() } catch (error: Exception) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    private class TestSpeakerLevel(
        private val saved: RoomAudio,
        private val readVolume: suspend () -> Int,
        private val volume: suspend (Int) -> Unit,
        private val mute: suspend (Boolean) -> Unit,
        private val playback: (() -> ReceiverPlayback)? = null
    ) {
        var current = saved.volume
            private set
        var changed = false
            private set

        suspend fun prepare() {
            // Opening a different protocol can change the speaker's level.
            setVolume(BenchmarkLevel.initial(saved.volume))
            if (saved.muted) {
                changed = true
                val active = playback?.invoke()
                if (active == null) mute(false) else active.mute(false)
            }
        }

        suspend fun raise() {
            if (current < BenchmarkLevel.MAX) setVolume(BenchmarkLevel.increase(current))
        }

        private suspend fun setVolume(value: Int) {
            changed = true
            val active = playback?.invoke()
            if (active == null) volume(value) else active.volume(value)
            current = readVolume()
            val limited = current <= BenchmarkLevel.MAX || withTimeoutOrNull(1_200) {
                do {
                    delay(100)
                    current = readVolume()
                } while (current > BenchmarkLevel.MAX)
                true
            } == true
            check(limited) { "Could not limit the speaker's test volume" }
        }

        suspend fun restore() {
            if (!changed) return
            try {
                volume(saved.volume)
            } finally {
                if (saved.muted) mute(true)
            }
        }
    }

    internal fun selectRooms(ids: Collection<String>, selected: Boolean) {
        main.post {
            val state = outio.state.value
            if (state.phase != CastPhase.Live || stopping || state.active.isEmpty()) return@post
            val changed = ids.toSet()
            if (!selected && changed.containsAll(state.active)) {
                outio.saveSelection(state.selection - changed)
                requestStop("User deselected all active speakers")
                return@post
            }
            val current = group ?: return@post
            val order = (state.selection.filter { it in current.members } + current.members).distinct()
            val selection = if (selected) (order + ids).distinct() else order - changed
            if (selection == order) return@post
            outio.update { it.copy(phase = CastPhase.Changing, message = null) }
            operation = outio.scope.launch {
                outio.castLock.withLock { changeGroup(current, selection) }
            }
        }
    }

    private suspend fun changeGroup(previous: SonosGroup, selection: List<String>) {
        val wifi = link ?: return
        val stream = capture?.stream ?: return
        val rooms = outio.state.value.rooms.associateBy(Room::id)
        val sonos = SonosController(wifi)
        val session = SonosSession(sonos, rooms, outio.preferences, outio.sonosRestore)
        try {
            val coordinator = session.coordinator(selection, previous.coordinator)
            val restoring = outio.preferences.pending?.restore != null
            session.rememberBeforeCast(selection)
            stream.allow(addresses(previous.members + selection))
            val confirmed = session.configure(selection, coordinator, journal = restoring)
            if (coordinator != previous.coordinator) {
                session.playback(confirmed, stream)
                session.awaitPlayback(coordinator, stream)
                session.stopOwned(previous.coordinator, stream.uri)
            }
            session.rememberExpectedCast(coordinator, stream.uri)
            group = confirmed
            stream.allow(addresses(confirmed.members))
            val hiddenSaved = outio.state.value.selection.filterNot { it in rooms }
            outio.saveSelection(selection + hiddenSaved)
            showGroup(confirmed)
        } catch (error: Exception) {
            outio.failure("Change Sonos group", error)
            // Confirm which coordinator actually plays this session before accepting membership.
            val confirmed = (listOf(previous.coordinator) + selection).distinct().firstNotNullOfOrNull { id ->
                val room = rooms[id] ?: return@firstNotNullOfOrNull null
                runCatching {
                    if (sonos.uri(room) == stream.uri && sonos.isPlaying(room)) {
                        session.group(room).takeIf { it.coordinator == id }
                    } else null
                }.getOrNull()
            }
            if (confirmed == null) {
                requestStop("Could not confirm playback after changing Sonos groups")
                return
            }
            group = confirmed
            stream.allow(addresses(confirmed.members))
            outio.saveSelection(confirmed.members.toList())
            showGroup(confirmed)
        }
    }

    private fun showGroup(confirmed: SonosGroup) {
        updateTopology(confirmed)
        presentPlayback()
    }

    private fun updateTopology(confirmed: SonosGroup) {
        outio.update { state ->
            val others = state.topology.groups.mapNotNull { existing ->
                val members = existing.members - confirmed.members
                when {
                    members.isEmpty() -> null
                    existing.coordinator in members -> existing.copy(members = members)
                    else -> null
                }
            }
            state.copy(topology = Topology(others + confirmed), active = confirmed.members, phase = CastPhase.Live)
        }
    }

    private fun monitorTopology() {
        topologyMonitor = outio.scope.launch {
            var checks = 0
            var statusFailure: String? = null
            while (true) {
                delay(3_000)
                if (outio.state.value.phase != CastPhase.Live) continue
                if (++checks % 10 == 0) recordCaptureStatus()
                outio.castLock.withLock {
                    if (outio.state.value.phase != CastPhase.Live) return@withLock
                    val current = group ?: return@withLock
                    val wifi = link ?: return@withLock
                    val room = outio.state.value.rooms.firstOrNull { it.id == current.coordinator } ?: return@withLock
                    val controller = SonosController(wifi)
                    try {
                        val topology = controller.topology(room)
                        val actual = topology.groupFor(room.id)
                        if (actual == null || actual.coordinator != room.id ||
                            controller.uri(room) != capture?.stream?.uri) {
                            outio.message("Sonos playback changed")
                            requestStop(when {
                                actual == null -> "Sonos group disappeared"
                                actual.coordinator != room.id -> "Sonos group coordinator changed"
                                else -> "Sonos switched away from the outio stream"
                            })
                        } else {
                            if (statusFailure != null) outio.diagnostics.cast("Sonos status check recovered")
                            statusFailure = null
                            group = actual
                            capture?.stream?.allow(addresses(actual.members))
                            outio.update { state ->
                                state.copy(active = actual.members,
                                    topology = state.topology.updatedBy(topology.groups))
                            }
                            if (actual != current) {
                                outio.diagnostics.cast("Sonos group changed to ${actual.members.size} rooms")
                                presentPlayback()
                            }
                        }
                    } catch (error: Exception) {
                        val type = error.diagnosticType()
                        if (statusFailure != type) outio.diagnostics.cast("Sonos status check failed: $type")
                        statusFailure = type
                        outio.failure("Read Sonos group", error)
                    }
                }
            }
        }
    }

    internal fun checkNetwork() {
        val previous = link ?: return
        val current = WifiLink.current(outio.connectivity)
        if (current?.network != previous.network || current?.address != previous.address) {
            outio.message("Wi-Fi connection changed")
            requestStop("Wi-Fi link changed from ${previous.address.hostAddress} to " +
                (current?.address?.hostAddress ?: "unavailable"))
        }
    }

    internal fun applyPhoneMute() {
        main.post {
            val state = outio.state.value
            if (stopping || outio.service !== this ||
                state.phase !in setOf(CastPhase.Live, CastPhase.Changing)) return@post
            phoneMuteJob?.cancel()
            val enabled = state.mutePhone
            phoneMuteJob = outio.scope.launch {
                outio.attemptSuspend("Change phone audio") {
                    // A Sonos receiver can be playing the stream before the phone has a media player.
                    if (enabled) outio.phoneAudio.awaitMediaPlayback()
                    val startedMuted = outio.phoneAudio.isMuted()
                    outio.castLock.withLock {
                        if (!stopping && outio.state.value.mutePhone == enabled) {
                            if (enabled) outio.phoneAudio.mute() else outio.phoneAudio.restore()
                        }
                    }
                    if (enabled) {
                        outio.phoneAudio.mediaAdjustments().collect { change ->
                            val active = {
                                !stopping && outio.state.value.mutePhone &&
                                    outio.state.value.phase in setOf(CastPhase.Live, CastPhase.Changing)
                            }
                            outio.phoneAudio.maintainMute(change, startedMuted, active)
                            if (change.steps != 0 && active()) outio.groupVolume(change.steps.coerceIn(-4, 4) * 3)
                        }
                    }
                }
            }
        }
    }

    private fun recordCaptureStatus() {
        val activeCapture = capture ?: return
        outio.diagnostics.cast("Capture read ${activeCapture.bytesRead} PCM bytes; " +
            "${activeCapture.stream?.interruptions ?: 0} stream queue interruptions")
    }

    private fun requestStop(reason: String) {
        main.post {
            if (stopping || !foreground) return@post
            stopping = true
            outio.diagnostics.cast("Stopping: $reason")
            outio.update { it.copy(phase = CastPhase.Stopping) }
            operation?.cancel()
            topologyMonitor?.cancel()
            phoneMuteJob?.cancel()
            releaseMediaSession()
            outio.scope.launch {
                outio.castLock.withLock { cleanUp() }
                main.post {
                    foreground = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private suspend fun cleanUp() {
        recordCaptureStatus()
        outio.attemptSuspend("Stop receiver") { receiver?.close() }
        receiver = null
        receiverId = null
        capture?.close()
        capture = null
        outio.attempt("Restore phone audio", outio.phoneAudio::restore)
        val wifi = WifiLink.current(outio.connectivity)
        if (wifi != null && outio.preferences.pending != null) {
            outio.attemptSuspend("Finish Sonos cleanup") {
                val known = outio.state.value.rooms.associateBy(Room::id)
                val sonos = SonosController(wifi)
                // Resolve room addresses again from topology before retrying commands on another link.
                val topology = known.values.firstNotNullOfOrNull { room ->
                    runCatching { sonos.topology(room) }.getOrNull()
                }
                val rooms = known.mapNotNull { (id, room) ->
                    val member = topology?.members?.get(id)
                    val address = member?.room?.address ?: room.address
                    if (!wifi.permits(address)) return@mapNotNull null
                    val described = runCatching {
                        sonos.describe(address, member?.descriptionPath ?: "/xml/device_description.xml")
                    }.getOrNull()
                    val verified = if (described == null) member?.room else described.takeIf { it.id == id }
                    verified?.let { id to it }
                }.toMap()
                outio.applySonosRestore(SonosSession(sonos, rooms, outio.preferences, outio.sonosRestore).recover())
            }
        }
        group = null
        link = null
        outio.update { state ->
            state.copy(active = emptySet(), phase = CastPhase.Idle, benchmarkProgress = null, liveFormat = "",
                message = state.message ?: if (outio.preferences.pending != null)
                    "Waiting for a Sonos speaker to reconnect" else null)
        }
        outio.diagnostics.cast("Session cleanup finished, Sonos cleanup pending=${outio.preferences.pending != null}")
    }

    override fun onDestroy() {
        phoneMuteJob?.cancel()
        releaseMediaSession()
        if (outio.service === this) outio.service = null
        if (!stopping) {
            if (foreground) outio.diagnostics.cast("Android destroyed the audio service before stop completed")
            operation?.cancel()
            topologyMonitor?.cancel()
            outio.scope.launch { outio.castLock.withLock { cleanUp() } }
        }
        super.onDestroy()
    }

    private fun addresses(ids: Collection<String>): Set<InetAddress> =
        outio.state.value.rooms.filter { it.id in ids }.mapTo(mutableSetOf()) { it.address }

    @SuppressLint("MissingPermission")
    private fun createCapture(
        consent: Intent, stream: LiveWavServer?, testOnly: Boolean = false,
        process: ((ByteArray, Int) -> Unit)? = null,
        publish: (ByteArray) -> Unit = { stream?.publish(it) }
    ): Capture {
        val projection = getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(Activity.RESULT_OK, consent) ?: error("Android did not start audio sharing")
        val callback = object : MediaProjection.Callback() {
            override fun onStop() = requestStop("Android stopped audio sharing")
        }
        projection.registerCallback(callback, main)
        var record: AudioRecord? = null
        try {
            val configuration = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .apply { if (testOnly) addMatchingUid(android.os.Process.myUid()) }
                .build()
            val minimum = AudioRecord.getMinBufferSize(LiveWavServer.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            check(minimum > 0) { "Stereo PCM capture is unavailable" }
            val audio = AudioRecord.Builder().setAudioPlaybackCaptureConfig(configuration)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(LiveWavServer.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(minimum, 16_384)).build()
            record = audio
            audio.startRecording()
            check(audio.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Android did not start capturing audio" }
            outio.diagnostics.cast(if (testOnly) "Delay test audio capture started" else "Android audio capture started")
            return Capture(projection, callback, audio, stream, process, publish) { error ->
                outio.message("Android audio capture stopped")
                requestStop("Android audio capture stopped: ${error.diagnosticType()}")
            }
        } catch (error: Exception) {
            record?.release()
            projection.unregisterCallback(callback)
            projection.stop()
            throw error
        }
    }

    private fun presentPlayback() {
        main.post {
            if (stopping) return@post
            if (remote == null) {
                val volume = object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, currentRemoteVolume()) {
                    override fun onAdjustVolume(direction: Int) {
                        if (direction == 1 || direction == -1) outio.groupVolume(direction * 3)
                    }
                }
                provider = volume
                remote = MediaSession(this, "Outio").apply {
                    setPlaybackToRemote(volume)
                    setSessionActivity(openApp())
                    setCallback(object : MediaSession.Callback() {
                        override fun onStop() = requestStop("Stop requested from Android media controls")
                    }, main)
                    setPlaybackState(PlaybackState.Builder()
                        .setActions(PlaybackState.ACTION_STOP)
                        .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                        .build())
                    isActive = true
                }
            }
            val active = outio.state.value.active
            val name = outio.state.value.rooms.firstOrNull { it.id == (group?.coordinator ?: receiverId) }?.name ?: "Outio"
            val label = if (active.size > 1) "$name + ${active.size - 1} speaker${if (active.size == 2) "" else "s"}" else name
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification("Casting to $label"))
        }
    }

    private fun releaseMediaSession() {
        remote?.release()
        remote = null
        provider = null
    }

    private fun currentRemoteVolume(): Int {
        val state = outio.state.value
        return state.active.mapNotNull { state.audio[it]?.volume }.average().takeUnless(Double::isNaN)?.toInt() ?: 0
    }

    internal fun syncRemoteVolume() {
        main.post {
            val remoteVolume = provider ?: return@post
            val volume = currentRemoteVolume()
            if (volume != remoteVolume.currentVolume) remoteVolume.setCurrentVolume(volume)
        }
    }

    private fun openApp() = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun notification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Casting", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, AudioCastService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_outio).setContentTitle("Outio")
            .setContentText(text).setOngoing(true).setOnlyAlertOnce(true).setContentIntent(openApp())
            .addAction(Notification.Action.Builder(null, "Stop", stop).build()).build()
    }

    companion object {
        internal const val START = "com.hoozter.outio.START"
        internal const val STOP = "com.hoozter.outio.STOP"
        internal const val CONSENT = "projectionConsent"
        internal const val BENCHMARK = "benchmark"
        internal const val BENCHMARK_ROOM = "benchmarkRoom"
        internal const val BENCHMARK_PROFILE = "benchmarkProfile"
        private const val CHANNEL = "casting"
        private const val NOTIFICATION = 8090
    }
}

private class Capture(
    private val projection: MediaProjection,
    private val callback: MediaProjection.Callback,
    private val recorder: AudioRecord,
    val stream: LiveWavServer?,
    process: ((ByteArray, Int) -> Unit)?,
    publish: (ByteArray) -> Unit,
    onFailure: (Exception) -> Unit
) : AutoCloseable {
    @Volatile private var closed = false
    @Volatile var bytesRead = 0L
        private set
    private val captureThread = thread(name = "Outio audio capture", isDaemon = true) {
        val bytes = ByteArray(4096)
        try {
            while (!closed) {
                val count = recorder.read(bytes, 0, bytes.size, AudioRecord.READ_BLOCKING)
                if (count < 0) error("AudioRecord read failed ($count)")
                if (count > 0 && !closed) {
                    bytesRead += count
                    process?.invoke(bytes, count)
                    publish(bytes.copyOf(count))
                }
            }
        } catch (error: Exception) {
            if (!closed) {
                android.util.Log.w("Outio", "Capture failed", error)
                onFailure(error)
            }
        }
    }

    override fun close() {
        closed = true
        stream?.close()
        runCatching { recorder.stop() }.onFailure { android.util.Log.w("Outio", "Stop audio recorder", it) }
        recorder.release()
        captureThread.join(500)
        projection.unregisterCallback(callback)
        projection.stop()
    }
}
