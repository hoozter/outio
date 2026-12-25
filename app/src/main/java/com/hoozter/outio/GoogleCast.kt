package com.hoozter.outio

import android.content.Context
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastDevice
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
            val callback = object : MediaRouter.Callback() {}
            router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or
                MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
            try {
                delay(3_200)
                router.routes.filter { it.matchesSelector(selector) }.mapNotNull { route ->
                    val device = CastDevice.getFromBundle(route.extras) ?: return@mapNotNull null
                    val address = (device.inetAddress as? Inet4Address)?.takeIf(link::permits)
                        ?: return@mapNotNull null
                    ReceiverEndpoint(address, "cast:${device.deviceId}", device.friendlyName,
                        device.modelName.orEmpty(), CastProtocol.GoogleCast, ReceiverRoute.GoogleCast(route.id))
                }
            } finally {
                router.removeCallback(callback)
            }
        } catch (error: RuntimeException) {
            android.util.Log.w("Outio", "Google Cast discovery unavailable", error)
            emptyList()
        }
    }

    @Suppress("DEPRECATION")
    suspend fun start(route: ReceiverRoute.GoogleCast, uri: String, title: String): GoogleCastConnection =
        withContext(Dispatchers.Main.immediate) {
            val router = MediaRouter.getInstance(context)
            val target = router.routes.firstOrNull { it.id == route.routeId }
                ?: error("Cast receiver unavailable. Rescan and try again.")
            val sessions = CastContext.getSharedInstance(context).sessionManager
            check(sessions.currentCastSession?.isConnected != true) { "A Google Cast session is already connected" }
            val deviceId = CastDevice.getFromBundle(target.extras)?.deviceId ?: error("Cast receiver unavailable")
            target.select()
            var started: CastSession? = null
            try {
                val session = withTimeout(12_000) {
                    var current = sessions.currentCastSession
                    while (current?.isConnected != true || current.castDevice?.deviceId != deviceId) {
                        delay(150)
                        current = sessions.currentCastSession
                    }
                    current
                }
                started = session
                val client = session.remoteMediaClient ?: error("No Cast media client")
                val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
                    putString(MediaMetadata.KEY_TITLE, title)
                }
                val info = MediaInfo.Builder(uri).setContentType("audio/wav")
                    .setStreamType(MediaInfo.STREAM_TYPE_LIVE).setMetadata(metadata).build()
                val pending = client.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build())
                withTimeout(12_000) {
                    val result = CompletableDeferred<Boolean>()
                    pending.setResultCallback { result.complete(it.status.isSuccess) }
                    check(result.await()) { "Cast receiver refused the live WAV stream" }
                }
                GoogleCastConnection(session, uri)
            } catch (error: Exception) {
                val active = sessions.currentCastSession
                if (active != null && (active == started || active.castDevice?.deviceId == deviceId)) {
                    sessions.endCurrentSession(false)
                } else if (router.selectedRoute.id == target.id) {
                    router.unselect(MediaRouter.UNSELECT_REASON_STOPPED)
                }
                throw error
            }
        }
}

internal class GoogleCastConnection(private val session: CastSession, private val uri: String) {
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
