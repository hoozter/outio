package com.hoozter.outio

import android.content.Context
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.api.Status
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address

class OutioCastOptions : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions = CastOptions.Builder()
        .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        .setResumeSavedSession(false)
        .setEnableReconnectionService(false)
        .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider> = emptyList()
}

internal class GoogleCast(private val context: Context) {
    private val selector = MediaRouteSelector.Builder().addControlCategory(
        CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
    ).build()

    @Suppress("DEPRECATION")
    suspend fun scan(link: WifiLink): List<ReceiverEndpoint> = withContext(Dispatchers.Main.immediate) {
        try {
            // Initializing CastContext also installs the receiver routes for this app.
            CastContext.getSharedInstance(context)
            val router = MediaRouter.getInstance(context)
            discover(router) {
                delay(3_200)
                router.routes.mapNotNull { route ->
                    val device = castDevice(route) ?: return@mapNotNull null
                    val address = (device.inetAddress as? Inet4Address)?.takeIf(link::permits)
                        ?: return@mapNotNull null
                    ReceiverEndpoint(address, "cast:${device.deviceId}", device.friendlyName,
                        device.modelName.orEmpty(), CastProtocol.GoogleCast, ReceiverRoute.GoogleCast(device.deviceId))
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: RuntimeException) {
            android.util.Log.w("Outio", "Google Cast discovery unavailable", error)
            emptyList()
        }
    }

    private suspend fun <T> discover(router: MediaRouter, action: suspend () -> T): T {
        val callback = object : MediaRouter.Callback() {}
        router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or
            MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        try {
            return action()
        } finally {
            router.removeCallback(callback)
        }
    }

    private fun castDevice(route: MediaRouter.RouteInfo) =
        if (route.isEnabled && route.matchesSelector(selector)) CastDevice.getFromBundle(route.extras) else null

    @Suppress("DEPRECATION")
    private fun findRoute(router: MediaRouter, deviceId: String, link: WifiLink) =
        router.routes.firstNotNullOfOrNull { route ->
            val device = castDevice(route)?.takeIf { it.deviceId == deviceId } ?: return@firstNotNullOfOrNull null
            val address = (device.inetAddress as? Inet4Address)?.takeIf(link::permits) ?: return@firstNotNullOfOrNull null
            route to address
        }

    @Suppress("DEPRECATION")
    suspend fun start(route: ReceiverRoute.GoogleCast, stream: LiveWavServer, title: String,
                      link: WifiLink): GoogleCastConnection =
        withContext(Dispatchers.Main.immediate) {
            val router = MediaRouter.getInstance(context)
            val sessions = CastContext.getSharedInstance(context).sessionManager
            check(sessions.currentCastSession?.isConnected != true) { "A Google Cast session is already connected" }
            val deviceId = route.deviceId
            // MediaRouter may discard the old route when the earlier discovery request ends.
            val (target, address) = discover(router) {
                val resolved = withTimeoutOrNull(6_000) {
                    var match = findRoute(router, deviceId, link)
                    while (match == null) {
                        delay(150)
                        match = findRoute(router, deviceId, link)
                    }
                    match
                } ?: error("Google Cast receiver could not be found on this Wi-Fi network")
                stream.allow(setOf(resolved.second))
                resolved.first.select()
                resolved
            }
            val uri = stream.uri
            var started: CastSession? = null
            try {
                val session = withTimeoutOrNull(12_000) {
                    var current = sessions.currentCastSession
                    while (current?.isConnected != true || current.castDevice?.deviceId != deviceId) {
                        delay(150)
                        current = sessions.currentCastSession
                    }
                    current
                } ?: error("Google Cast did not open a session on the receiver")
                started = session
                val client = session.remoteMediaClient ?: error("No Cast media client")
                val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
                    putString(MediaMetadata.KEY_TITLE, title)
                }
                val info = MediaInfo.Builder(uri).setContentType("audio/wav")
                    .setStreamType(MediaInfo.STREAM_TYPE_LIVE).setMetadata(metadata).build()
                val request = MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build()
                loadAudio(client, request, stream, address)
                GoogleCastConnection(session, uri, address)
            } catch (error: Exception) {
                val active = sessions.currentCastSession
                if (active != null && (active == started || active.castDevice?.deviceId == deviceId)) {
                    sessions.endCurrentSession(active.remoteMediaClient?.mediaInfo?.contentId == uri)
                } else if (router.selectedRoute.id == target.id) {
                    router.unselect(MediaRouter.UNSELECT_REASON_STOPPED)
                }
                throw error
            }
        }

    private suspend fun loadAudio(client: RemoteMediaClient, request: MediaLoadRequestData,
                                  stream: LiveWavServer, address: Inet4Address) {
        repeat(2) { attempt ->
            val result = CompletableDeferred<Status>()
            client.load(request).setResultCallback { result.complete(it.status) }
            val status = withTimeoutOrNull(8_000) { result.await() }
            if (status != null) {
                check(status.isSuccess) { "Cast receiver refused the live audio stream (${status.statusCode})" }
                val received = withTimeoutOrNull(6_000) {
                    while (!stream.deliveredTo(address)) delay(150)
                    true
                }
                if (received == true) return
            }
            if (status == null && stream.deliveredTo(address)) {
                error("Google Cast received audio but did not confirm playback startup")
            }
            if (attempt == 0) {
                android.util.Log.i("Outio", "Google Cast did not open the live audio stream; retrying the load")
                stream.reportEvent("Google Cast did not open the live stream. Retrying the load.")
            }
        }
        error("Google Cast did not open the live audio stream after two attempts")
    }
}

internal class GoogleCastConnection(private val session: CastSession, private val uri: String,
                                    val address: Inet4Address) {
    suspend fun audio() = withContext(Dispatchers.Main.immediate) {
        if (session.isConnected) RoomAudio((session.volume * 100).toInt().coerceIn(0, 100), session.isMute)
        else null
    }

    suspend fun volume(value: Int) = withContext(Dispatchers.Main.immediate) {
        session.volume = value.coerceIn(0, 100) / 100.0
    }

    suspend fun mute(enabled: Boolean) = withContext(Dispatchers.Main.immediate) {
        session.isMute = enabled
    }

    suspend fun playing() = withContext(Dispatchers.Main.immediate) {
        session.isConnected && session.remoteMediaClient?.isPlaying == true
    }

    suspend fun connected() = withContext(Dispatchers.Main.immediate) {
        if (!session.isConnected) return@withContext false
        val client = session.remoteMediaClient ?: return@withContext false
        val currentUri = client.mediaInfo?.contentId
        if (currentUri != null && currentUri != uri) return@withContext false
        client.playerState != MediaStatus.PLAYER_STATE_IDLE || client.idleReason == MediaStatus.IDLE_REASON_NONE
    }

    suspend fun close(context: Context) = withContext(NonCancellable + Dispatchers.Main.immediate) {
        @Suppress("DEPRECATION")
        val sessions = CastContext.getSharedInstance(context).sessionManager
        if (sessions.currentCastSession === session) {
            val client = session.remoteMediaClient
            if (client?.mediaInfo?.contentId == uri) {
                client.stop()
                sessions.endCurrentSession(true)
            } else {
                sessions.endCurrentSession(false)
            }
        }
    }
}
