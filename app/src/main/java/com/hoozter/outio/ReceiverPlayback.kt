package com.hoozter.outio

import android.content.Context
import com.hoozter.outio.airplay.AirPlayMode
import com.hoozter.outio.airplay.AirPlayPtpClock
import com.hoozter.outio.airplay.AirPlaySession
import com.hoozter.outio.airplay.AirPlayStreamer
import com.hoozter.outio.airplay.RtspError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.thread

internal enum class StreamProfile(val protocol: CastProtocol, val label: String) {
    Sonos(CastProtocol.Sonos, "Sonos · WAV"),
    AirPlay(CastProtocol.AirPlay, "AirPlay · Standard"),
    AirPlayFast(CastProtocol.AirPlay, "AirPlay · Shorter buffer"),
    GoogleCast(CastProtocol.GoogleCast, "Google Cast · WAV"),
    Dlna(CastProtocol.Dlna, "DLNA · WAV");

    companion object {
        fun default(protocol: CastProtocol) = entries.first { it.protocol == protocol }
    }
}

internal interface ReceiverPlayback {
    val format: String get() = "44.1 kHz Stereo PCM"
    val interruptions: Long get() = 0
    val startupError: String get() = "Receiver did not start playing the live stream"
    suspend fun ready(): Boolean
    suspend fun connected(): Boolean = ready()
    suspend fun audio(): RoomAudio? = null
    suspend fun volume(value: Int) = Unit
    suspend fun mute(enabled: Boolean) = Unit
    suspend fun close()
}

internal suspend fun ReceiverPlayback.awaitReady(timeout: Long = 15_000, requirePlayback: Boolean = true) {
    val available = withTimeoutOrNull(timeout) {
        while (!(if (requirePlayback) ready() else connected())) delay(250)
        true
    }
    check(available == true) { startupError }
}

internal class ReceiverFactory(private val context: Context, private val wifi: WifiLink, private val cast: GoogleCast) {
    fun server(room: Room, profile: StreamProfile, diagnostic: ((String) -> Unit)? = null): LiveWavServer {
        val route = room.routes[profile.protocol]
        val content = if (route is ReceiverRoute.Dlna) DlnaControl(wifi).contentType(route) else "audio/wav"
        return LiveWavServer(wifi.address, content, profile.protocol, diagnostic)
    }

    suspend fun open(room: Room, profile: StreamProfile, stream: LiveWavServer,
                     testing: Boolean = false): ReceiverPlayback {
        val title = if (testing) "Outio · Delay test" else CAST_STREAM_LABEL
        require(wifi.permits(room.address))
        val route = room.routes[profile.protocol] ?: error("Connection method unavailable")
        stream.allow(setOf(room.address))
        return when (route) {
            ReceiverRoute.Sonos -> {
                check(testing)
                testSonos(room, stream, title)
            }
            is ReceiverRoute.AirPlay -> airPlay(room, route, stream, profile == StreamProfile.AirPlayFast, title)
            is ReceiverRoute.Dlna -> dlna(room, route, stream, testing, title)
            is ReceiverRoute.GoogleCast -> {
                val cast = cast.start(route, stream, title, wifi)
                object : ReceiverPlayback {
                    override val interruptions get() = stream.interruptions
                    override val startupError get() = if (stream.deliveredTo(cast.address)) {
                        "Outio sent live audio, but Google Cast did not start playing"
                    } else {
                        "Google Cast connected but did not receive live audio from this phone"
                    }
                    override suspend fun ready() = stream.deliveredTo(cast.address) && cast.playing()
                    override suspend fun connected() = stream.serving(cast.address) &&
                        stream.deliveredTo(cast.address) && cast.connected()
                    override suspend fun audio() = cast.audio()
                    override suspend fun volume(value: Int) = cast.volume(value)
                    override suspend fun mute(enabled: Boolean) = cast.mute(enabled)
                    override suspend fun close() = cast.close(context)
                }
            }
        }
    }

    private suspend fun testSonos(room: Room, stream: LiveWavServer, title: String): ReceiverPlayback {
        val sonos = SonosController(wifi)
        val current = sonos.topology(room).groupFor(room.id)
        check(current?.coordinator == room.id && current.members == setOf(room.id)) {
            "Separate ${room.name} from its Sonos group before testing."
        }
        check(sonos.transportState(room) in setOf("STOPPED", "NO_MEDIA_PRESENT")) {
            "Stop playback on ${room.name} before testing"
        }
        val original = sonos.media(room)
        val playback = object : ReceiverPlayback {
            override val interruptions get() = stream.interruptions
            override suspend fun ready() = stream.deliveredTo(room.address) && sonos.isPlaying(room)
            override suspend fun close() {
                if (sonos.uri(room) != stream.uri) return
                if (sonos.transportState(room) == "PLAYING") {
                    try {
                        sonos.stop(room)
                    } catch (error: java.net.SocketTimeoutException) {
                        // The renderer can act on Stop even if its HTTP response times out.
                        if (sonos.uri(room) != stream.uri) return
                        if (sonos.transportState(room) == "PLAYING") sonos.stop(room)
                    }
                }
                sonos.setUri(room, original.value("CurrentURI"), original.value("CurrentURIMetaData"))
            }
        }
        return try {
            sonos.stream(room, stream.uri, title)
            try { sonos.play(room) } catch (_: java.net.SocketTimeoutException) { /* Check readiness next. */ }
            playback
        } catch (error: Exception) {
            withContext(NonCancellable) { runCatching { playback.close() } }
            throw error
        }
    }

    private suspend fun dlna(room: Room, route: ReceiverRoute.Dlna, stream: LiveWavServer,
                             benchmark: Boolean, title: String): ReceiverPlayback {
        val dlna = DlnaControl(wifi)
        val previous = dlna.media(route)
        val contentType = dlna.contentType(route)
        if (benchmark) check(dlna.state(route) in setOf("STOPPED", "NO_MEDIA_PRESENT")) {
            "Stop playback on ${room.name} before testing"
        }
        val playback = object : ReceiverPlayback {
            override val interruptions get() = stream.interruptions
            override suspend fun ready() = stream.deliveredTo(room.address) && dlna.state(route) == "PLAYING"
            override suspend fun connected() = stream.serving(room.address) &&
                dlna.state(route) in setOf("PLAYING", "TRANSITIONING", "PAUSED_PLAYBACK")
            override suspend fun audio() = dlna.audio(route)
            override suspend fun volume(value: Int) { dlna.volume(route, value) }
            override suspend fun mute(enabled: Boolean) { dlna.mute(route, enabled) }
            override suspend fun close() {
                if (dlna.media(route).value("CurrentURI") != stream.uri) return
                if (dlna.state(route) !in setOf("STOPPED", "NO_MEDIA_PRESENT")) dlna.stop(route)
                if (benchmark) dlna.setUri(route, previous.value("CurrentURI"), previous.value("CurrentURIMetaData"))
            }
        }
        return try {
            dlna.stream(route, stream.uri, contentType, title)
            try { dlna.play(route) } catch (_: java.net.SocketTimeoutException) { /* Check readiness next. */ }
            playback
        } catch (error: Exception) {
            withContext(NonCancellable) { runCatching { playback.close() } }
            throw error
        }
    }

    private suspend fun airPlay(room: Room, route: ReceiverRoute.AirPlay, stream: LiveWavServer,
                                fast: Boolean, title: String): ReceiverPlayback {
        check(!route.features.passwordRequired) { "AirPlay receiver requires a password or pairing" }
        val sonos = SonosController(wifi).takeIf { CastProtocol.Sonos in room.routes }
        val original = sonos?.readRoomAudio(room)
        var failure: Exception? = null
        // A successful handshake can still leave the sender waiting for the speaker's clock.
        for (mode in route.features.modes()) {
            val port = if (mode == AirPlayMode.CLASSIC) route.features.classicPort ?: route.port else route.port
            var playback: ReceiverPlayback? = null
            try {
                playback = startAirPlay(room, port, mode, stream, fast,
                    mode == AirPlayMode.AIRPLAY_2 && route.features.precisionTiming && sonos != null,
                    sonos, original, title)
                playback.awaitReady()
                if (sonos != null && original != null) sonos.restoreRoomAudio(room, original)
                return playback
            } catch (error: Exception) {
                val busy = error is RtspError && error.code == 453
                if (error !is CancellationException) {
                    val reason = if (error is RtspError) "RTSP ${error.code}" else error.diagnosticType()
                    stream.reportEvent("AirPlay $mode startup failed: $reason")
                }
                withContext(NonCancellable) {
                    if (playback != null) {
                        try { playback.close() } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
                    }
                    if (!busy && sonos != null && original != null) {
                        try {
                            sonos.restoreRoomAudio(room, original)
                        } catch (cleanup: Exception) {
                            if (error is CancellationException) {
                                android.util.Log.w("OutioAirPlay", "Could not restore ${room.name} after stopping", cleanup)
                            } else {
                                throw IllegalStateException("Could not restore ${room.name}'s volume after AirPlay failed", error)
                                    .apply { addSuppressed(cleanup) }
                            }
                        }
                    }
                }
                if (error is CancellationException || busy) throw error
                android.util.Log.w("OutioAirPlay", "$mode did not start on ${room.name}", error)
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        throw failure ?: error("AirPlay stream unavailable")
    }

    private fun startAirPlay(room: Room, port: Int, mode: AirPlayMode, stream: LiveWavServer,
                             fast: Boolean, usePtp: Boolean, sonos: SonosController?,
                             original: RoomAudio?, title: String): ReceiverPlayback {
        // Keep the receiver's playback lead on PTP. The short profile can still trim the sender reserve.
        val requested = if (fast && !usePtp) 11_025 else 33_075
        val reserve = if (fast) 2_205 else 4_410
        val clock = if (usePtp) AirPlayPtpClock(room.address, wifi) else null
        val session = try {
            AirPlaySession(room.address.hostAddress.orEmpty(), port, mode, wifi, requested, 88_200,
                clock)
        } catch (error: Exception) {
            clock?.close()
            throw error
        }
        // The timing ports are needed before RECORD; sender timing honors a larger receiver request.
        val sender = try {
            AirPlayStreamer(room.address, wifi, requested.toLong(), reserve, clock)
        } catch (error: Exception) {
            session.close()
            clock?.close()
            throw error
        }
        val accept = sender::write
        try {
            sender.startTiming()
            session.setup(sender.timingPort, sender.controlPort, sender.dataPort)
            session.record(sender.firstSequence, sender.firstTimestamp, title)
            if (original != null) {
                val initial = AirPlaySession.percentToDb(if (original.muted) 0 else original.volume)
                session.setVolumeDb(initial)
            }
            sender.start(session)
            stream.attach(accept)
            android.util.Log.d("OutioAirPlay", "AirPlay ${room.name} using $mode with ${if (usePtp) "PTP" else "NTP"}")
            stream.reportEvent("AirPlay using $mode with ${if (usePtp) "PTP" else "NTP"} timing")
        } catch (error: Exception) {
            sender.stop()
            session.close()
            clock?.close()
            throw error
        }
        val keepAlive = thread(name = "Outio AirPlay keepalive", isDaemon = true) {
            while (session.alive) {
                try { Thread.sleep(session.keepAliveEveryMs) } catch (_: InterruptedException) { break }
                if (!session.keepAlive()) break
            }
        }
        return object : ReceiverPlayback {
            override val format = "44.1 kHz Stereo ALAC"
            override val interruptions get() = sender.interruptions
            override val startupError get() = when {
                !session.alive -> "${room.name} closed the AirPlay connection"
                !sender.timingSeen -> "${room.name} did not synchronise its AirPlay clock"
                else -> "Outio could not send AirPlay audio to ${room.name}"
            }
            private var lastVolume = 35
            override suspend fun ready(): Boolean {
                check(session.alive) { startupError }
                return sender.timingSeen && sender.audioSent && sender.silentForMs < 2_000
            }

            override suspend fun audio(): RoomAudio? {
                if (sonos != null) return sonos.readRoomAudio(room)
                val db = session.volumeDb() ?: return null
                if (db > -140) lastVolume = AirPlaySession.dbToPercent(db)
                return RoomAudio(if (db <= -140) lastVolume else AirPlaySession.dbToPercent(db), db <= -140)
            }

            override suspend fun volume(value: Int) {
                val muted = sonos?.muted(room) == true
                try {
                    session.setVolumeDb(AirPlaySession.percentToDb(if (muted) 0 else value))
                } finally {
                    sonos?.restoreRoomAudio(room, RoomAudio(value.coerceIn(0, 100), muted))
                }
                if (value > 0) lastVolume = value
            }

            override suspend fun mute(enabled: Boolean) {
                val volume = sonos?.volume(room) ?: lastVolume
                try {
                    session.setVolumeDb(AirPlaySession.percentToDb(if (enabled) 0 else volume))
                } finally {
                    sonos?.restoreRoomAudio(room, RoomAudio(volume, enabled))
                }
            }

            override suspend fun close() {
                stream.detach(accept)
                keepAlive.interrupt()
                android.util.Log.d("OutioAirPlay", sender.stats())
                try {
                    sender.stop()
                    session.close()
                } finally {
                    clock?.close()
                }
            }
        }
    }

    private fun SonosController.readRoomAudio(room: Room) = RoomAudio(volume(room), muted(room))

    private fun SonosController.restoreRoomAudio(room: Room, audio: RoomAudio) {
        // Keep the room muted while restoring a level when its original state was muted.
        if (audio.muted && !muted(room)) setMuted(room, true)
        if (volume(room) != audio.volume) setVolume(room, audio.volume)
        if (!audio.muted && muted(room)) setMuted(room, false)
    }
}
