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
    suspend fun ready(): Boolean
    suspend fun audio(): RoomAudio? = null
    suspend fun volume(value: Int) = Unit
    suspend fun mute(enabled: Boolean) = Unit
    suspend fun close()
}

internal suspend fun ReceiverPlayback.awaitReady(timeout: Long = 15_000) {
    val available = withTimeoutOrNull(timeout) {
        while (!ready()) delay(250)
        true
    }
    check(available == true) { "Receiver did not start playing the live stream" }
}

internal class ReceiverFactory(private val context: Context, private val wifi: WifiLink, private val cast: GoogleCast) {
    fun server(room: Room, profile: StreamProfile, port: Int = 8090): LiveWavServer {
        val route = room.routes[profile.protocol]
        val content = if (route is ReceiverRoute.Dlna) DlnaControl(wifi).contentType(route) else "audio/wav"
        return LiveWavServer(wifi.address, port, content, castCors = route is ReceiverRoute.GoogleCast)
    }

    suspend fun open(room: Room, profile: StreamProfile, stream: LiveWavServer, testMembers: Set<String>? = null,
                     testPeers: Set<java.net.InetAddress> = emptySet()): ReceiverPlayback {
        require(wifi.permits(room.address))
        val route = room.routes[profile.protocol] ?: error("Connection method unavailable")
        stream.allow(setOf(room.address))
        return when (route) {
            ReceiverRoute.Sonos -> {
                stream.allow(testPeers + room.address)
                testSonos(room, stream, requireNotNull(testMembers))
            }
            is ReceiverRoute.AirPlay -> airPlay(room, route, stream, profile == StreamProfile.AirPlayFast)
            is ReceiverRoute.Dlna -> dlna(room, route, stream, testMembers != null)
            is ReceiverRoute.GoogleCast -> {
                val cast = cast.start(route, stream.uri)
                object : ReceiverPlayback {
                    override val interruptions get() = stream.interruptions
                    override suspend fun ready() = stream.deliveredTo(room.address) && cast.playing()
                    override suspend fun audio() = cast.audio()
                    override suspend fun volume(value: Int) = cast.volume(value)
                    override suspend fun mute(enabled: Boolean) = cast.mute(enabled)
                    override suspend fun close() = cast.close(context)
                }
            }
        }
    }

    private suspend fun testSonos(room: Room, stream: LiveWavServer, members: Set<String>): ReceiverPlayback {
        val sonos = SonosController(wifi)
        val current = sonos.topology(room).groupFor(room.id)
        check(current?.coordinator == room.id && current.members == members) {
            "The Sonos group changed. Select its current rooms and try again."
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
            sonos.stream(room, stream.uri)
            try { sonos.play(room) } catch (_: java.net.SocketTimeoutException) { /* Check readiness next. */ }
            playback
        } catch (error: Exception) {
            withContext(NonCancellable) { runCatching { playback.close() } }
            throw error
        }
    }

    private suspend fun dlna(room: Room, route: ReceiverRoute.Dlna, stream: LiveWavServer,
                             benchmark: Boolean): ReceiverPlayback {
        val dlna = DlnaControl(wifi)
        val previous = dlna.media(route)
        if (benchmark) check(dlna.state(route) in setOf("STOPPED", "NO_MEDIA_PRESENT")) {
            "Stop playback on ${room.name} before testing"
        }
        val playback = object : ReceiverPlayback {
            override val interruptions get() = stream.interruptions
            override suspend fun ready() = stream.deliveredTo(room.address) && dlna.state(route) == "PLAYING"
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
            dlna.stream(route, stream.uri, dlna.contentType(route))
            try { dlna.play(route) } catch (_: java.net.SocketTimeoutException) { /* Check readiness next. */ }
            playback
        } catch (error: Exception) {
            withContext(NonCancellable) { runCatching { playback.close() } }
            throw error
        }
    }

    private fun airPlay(room: Room, route: ReceiverRoute.AirPlay, stream: LiveWavServer,
                        fast: Boolean): ReceiverPlayback {
        check(!route.features.passwordRequired) { "AirPlay receiver requires a password or pairing" }
        var failure: Exception? = null
        // Pairing uses the receiver's advertised mode first. A busy receiver is left alone.
        for (mode in route.features.modes()) {
            val port = if (mode == AirPlayMode.CLASSIC) route.features.classicPort ?: route.port else route.port
            try {
                return startAirPlay(room, port, mode, stream, fast,
                    mode == AirPlayMode.AIRPLAY_2 && route.features.precisionTiming && CastProtocol.Sonos in room.routes)
            } catch (error: Exception) {
                if (error is CancellationException || (error is RtspError && error.code == 453)) throw error
                if (failure == null) failure = error
            }
        }
        throw failure ?: error("AirPlay stream unavailable")
    }

    private fun startAirPlay(room: Room, port: Int, mode: AirPlayMode, stream: LiveWavServer,
                             fast: Boolean, usePtp: Boolean): ReceiverPlayback {
        // Keep the receiver's playback lead on PTP. The short profile can still trim the sender reserve.
        val requested = if (fast && !usePtp) 11_025 else 33_075
        val reserve = if (fast) 2_205 else 4_410
        val sonosAudio = if (CastProtocol.Sonos in room.routes) {
            runCatching { SonosController(wifi).let { RoomAudio(it.volume(room), it.muted(room)) } }.getOrNull()
        } else null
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
            session.record(sender.firstSequence, sender.firstTimestamp)
            if (sonosAudio != null) {
                val initial = AirPlaySession.percentToDb(if (sonosAudio.muted) 0 else sonosAudio.volume)
                session.setVolumeDb(initial)
            }
            sender.start(session)
            stream.attach(accept)
            android.util.Log.d("OutioAirPlay", "AirPlay ${room.name} using $mode with ${if (usePtp) "PTP" else "NTP"}")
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
            private var lastVolume = 35

            override suspend fun ready() = session.alive && sender.timingSeen && sender.audioSent && sender.silentForMs < 2_000

            override suspend fun audio(): RoomAudio? {
                val db = session.volumeDb() ?: return null
                if (db > -140) lastVolume = AirPlaySession.dbToPercent(db)
                return RoomAudio(if (db <= -140) lastVolume else AirPlaySession.dbToPercent(db), db <= -140)
            }

            override suspend fun volume(value: Int) {
                session.setVolumeDb(AirPlaySession.percentToDb(value))
                if (value > 0) lastVolume = value
            }

            override suspend fun mute(enabled: Boolean) {
                session.setVolumeDb(if (enabled) -144.0 else AirPlaySession.percentToDb(lastVolume))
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
}
