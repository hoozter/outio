package com.hoozter.outio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first

internal class PhoneAudio(private val context: Context, private val preferences: PreferencesManager) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val stream = AudioManager.STREAM_MUSIC

    suspend fun awaitMediaPlayback() {
        callbackFlow {
            val callback = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
                    if (hasMediaPlayback(configs)) trySend(Unit)
                }
            }
            audio.registerAudioPlaybackCallback(callback, Handler(Looper.getMainLooper()))
            // Check after registration so a player starting here cannot be missed.
            if (hasMediaPlayback(audio.activePlaybackConfigurations)) trySend(Unit)
            awaitClose { audio.unregisterAudioPlaybackCallback(callback) }
        }.first()
    }

    private fun hasMediaPlayback(configs: List<AudioPlaybackConfiguration>) = audio.isMusicActive ||
        configs.any {
            when (it.audioAttributes.usage) {
                AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN -> true
                else -> false
            }
        }

    fun isQuiet() = audio.isStreamMute(stream) || audio.getStreamVolume(stream) == 0

    @Synchronized
    fun mute() {
        if (preferences.phoneMute != null || audio.isStreamMute(stream)) return
        val volume = audio.getStreamVolume(stream)
        if (volume == 0) return
        preferences.phoneMute = PhoneMute(volume, null)
        audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
        if (!audio.isStreamMute(stream)) {
            preferences.phoneMute = null
            error("Could not mute phone audio")
        }
        preferences.phoneMute = PhoneMute(volume, audio.getStreamVolume(stream))
    }

    data class MediaAdjustment(val from: Int?, val to: Int?) {
        val steps get() = if (from != null && to != null) to - from else 0
    }

    fun mediaAdjustments() = callbackFlow {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) != stream) return
                val old = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1)
                val new = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                trySend(MediaAdjustment(old.takeIf { it >= 0 }, new.takeIf { it >= 0 }))
            }
        }
        // Android can route keys to the source app's local stream even with a remote MediaSession.
        // Both notifications are protected broadcasts from the Android audio service.
        val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION").apply {
            addAction("android.media.STREAM_MUTE_CHANGED_ACTION")
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(receiver, filter)
        trySend(MediaAdjustment(null, null))
        awaitClose { context.unregisterReceiver(receiver) }
    }

    @Synchronized
    fun maintainMute(change: MediaAdjustment, startedMuted: Boolean, enabled: () -> Boolean) {
        if (!enabled()) return
        val quiet = isQuiet()
        val saved = preferences.phoneMute
        if (saved != null && change.steps != 0 && !saved.restoreIndex) {
            preferences.phoneMute = saved.copy(restoreIndex = true)
        } else if (saved == null && change.steps != 0) {
            preferences.phoneMute = PhoneMute(requireNotNull(change.from), 0, true, startedMuted)
        }
        if (!quiet) {
            if (preferences.phoneMute == null) {
                preferences.phoneMute = PhoneMute(audio.getStreamVolume(stream), 0, false, startedMuted)
            }
            audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
            check(audio.isStreamMute(stream)) { "Could not keep phone audio muted" }
        }
    }

    fun isMuted() = audio.isStreamMute(stream)

    @Synchronized
    fun restore() {
        val saved = preferences.phoneMute ?: return
        val current = audio.getStreamVolume(stream)
        val owned = current == 0 || current == saved.mutedVolume || current == saved.priorVolume
        if (saved.restoreIndex && (isQuiet() || owned)) {
            audio.setStreamVolume(stream, saved.priorVolume, 0)
        }
        if (saved.originallyMuted) {
            if (!audio.isStreamMute(stream)) audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
        } else if (audio.isStreamMute(stream) && owned && (saved.priorVolume > 0 || !saved.restoreIndex)) {
            audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
            check(!audio.isStreamMute(stream)) { "Could not restore phone audio" }
        }
        preferences.phoneMute = null
    }
}
