package com.hoozter.outio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private var testAction: String? = null
    private var testRoom: String? = null
    private var testProfile: String? = null
    private val outio get() = (application as OutioApplication).outio

    private val sharing = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val consent = result.data
        if (result.resultCode == RESULT_OK && consent != null) {
            startForegroundService(Intent(this, AudioCastService::class.java)
                .setAction(AudioCastService.START).putExtra(AudioCastService.CONSENT, consent)
                .putExtra(AudioCastService.BENCHMARK, testAction)
                .putExtra(AudioCastService.BENCHMARK_ROOM, testRoom)
                .putExtra(AudioCastService.BENCHMARK_PROFILE, testProfile))
        } else {
            outio.message("Audio sharing was cancelled")
        }
        testAction = null
        testRoom = null
        testProfile = null
    }

    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        requestProjection()
    }

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) requestNotifications() else outio.message("Allow audio access to cast")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        testAction = savedInstanceState?.getString(AudioCastService.BENCHMARK)
        testRoom = savedInstanceState?.getString(AudioCastService.BENCHMARK_ROOM)
        testProfile = savedInstanceState?.getString(AudioCastService.BENCHMARK_PROFILE)
        if (Build.VERSION.SDK_INT < 35) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        setContent {
            val state = outio.state.collectAsStateWithLifecycle().value
            OutioTheme {
                OutioScreen(state, outio, onCast = ::castPressed, onWifi = ::openWiFi, onTest = ::requestTest)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        outio.onScreenVisibilityChanged(true)
    }

    override fun onStop() {
        outio.onScreenVisibilityChanged(false)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(AudioCastService.BENCHMARK, testAction)
        outState.putString(AudioCastService.BENCHMARK_ROOM, testRoom)
        outState.putString(AudioCastService.BENCHMARK_PROFILE, testProfile)
        super.onSaveInstanceState(outState)
    }

    private fun requestTest(room: String, action: String, profile: StreamProfile) {
        val state = outio.state.value
        if (state.phase != CastPhase.Idle || !state.online || state.benchmarkTarget(room) == null) return
        testRoom = room
        testAction = action
        testProfile = profile.name
        requestPermissionsForCast()
    }

    private fun castPressed() {
        when (outio.state.value.phase) {
            CastPhase.Starting, CastPhase.Live, CastPhase.Changing, CastPhase.Testing -> {
                startService(Intent(this, AudioCastService::class.java).setAction(AudioCastService.STOP))
            }
            CastPhase.Stopping -> Unit
            CastPhase.Idle -> continueCast()
        }
    }

    private fun continueCast() {
        val state = outio.state.value
        if (state.phase != CastPhase.Idle || !state.online || state.selectable.isEmpty()) return
        testAction = null
        testRoom = null
        testProfile = null
        requestPermissionsForCast()
    }

    private fun requestPermissionsForCast() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestNotifications()
        } else {
            microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !getPreferences(MODE_PRIVATE).getBoolean("askedNotifications", false)
        ) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("askedNotifications", true).apply()
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requestProjection()
        }
    }

    private fun requestProjection() {
        outio.message(null)
        val manager = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        sharing.launch(intent)
    }

    private fun openWiFi() {
        startActivity(Intent(Settings.Panel.ACTION_WIFI))
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val delta = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> 3
            KeyEvent.KEYCODE_VOLUME_DOWN -> -3
            else -> return super.onKeyDown(keyCode, event)
        }
        return when (outio.state.value.phase) {
            CastPhase.Live -> {
                outio.groupVolume(delta)
                true
            }
            CastPhase.Changing -> true
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val phase = outio.state.value.phase
        val volume = keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        return volume && (phase == CastPhase.Live || phase == CastPhase.Changing) || super.onKeyUp(keyCode, event)
    }
}
