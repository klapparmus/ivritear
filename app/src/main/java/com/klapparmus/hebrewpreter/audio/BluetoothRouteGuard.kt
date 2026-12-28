package com.klapparmus.hebrewpreter.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.klapparmus.hebrewpreter.ai.PrivacySafeLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AudioRouteState(
    val bluetoothConnected: Boolean = false,
    val outputDeviceName: String = "No Bluetooth earbud",
    val inputMicName: String = "Built-in Phone Mic",
)

/**
 * Monitors active audio output routes via AudioDeviceCallback + ACTION_AUDIO_BECOMING_NOISY.
 * Ensures speech playback is strictly allowed only when a Bluetooth earbud/headset (or private
 * wired/USB headset) is connected, preventing any leak to the Pixel 10 phone speaker.
 */
class BluetoothRouteGuard(
    private val context: Context,
    private val onRouteChanged: (AudioRouteState) -> Unit = {},
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val _state = MutableStateFlow(inspectCurrentRoute())
    val state: StateFlow<AudioRouteState> = _state.asStateFlow()

    private var registered = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refresh("device_added")
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refresh("device_removed")
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                PrivacySafeLogger.event("audio_becoming_noisy")
                val forcedDisconnected = _state.value.copy(
                    bluetoothConnected = false,
                    outputDeviceName = "Earbud disconnected",
                )
                _state.value = forcedDisconnected
                onRouteChanged(forcedDisconnected)
            }
        }
    }

    fun startMonitoring() {
        if (registered) return
        registered = true
        audioManager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
        ContextCompat.registerReceiver(
            context,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        refresh("start_monitor")
    }

    fun stopMonitoring() {
        if (!registered) return
        registered = false
        try {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Throwable) {
        }
        try {
            context.unregisterReceiver(noisyReceiver)
        } catch (_: Throwable) {
        }
    }

    fun refresh(reason: String = "manual"): AudioRouteState {
        val next = inspectCurrentRoute()
        if (next != _state.value) {
            PrivacySafeLogger.event(
                "audio_route_changed",
                "reason" to reason,
                "btConnected" to next.bluetoothConnected,
            )
            _state.value = next
            onRouteChanged(next)
        }
        return next
    }

    fun inspectCurrentRoute(): AudioRouteState {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val privateOutput = outputs.firstOrNull { isPrivateEarbudOutput(it.type) }

        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val builtInMic = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

        val outputLabel = privateOutput?.productName?.toString()?.takeIf { it.isNotBlank() }
            ?: if (privateOutput != null) "Bluetooth Earbud" else "No Bluetooth earbud"
        val micLabel = builtInMic?.productName?.toString()?.takeIf { it.isNotBlank() }
            ?: "Built-in Phone Mic"

        return AudioRouteState(
            bluetoothConnected = privateOutput != null,
            outputDeviceName = outputLabel,
            inputMicName = micLabel,
        )
    }

    private fun isPrivateEarbudOutput(type: Int): Boolean {
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_HEARING_AID ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET
        ) {
            return true
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER
    }
}
