package com.parkjunuk.m89assistant.live

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * Output routing for the interpreter tab.
 *
 * "내가 말하기" must be heard by the person in front of the user, so it goes to the phone's
 * loudspeaker. "상대 말 듣기" must stay private, so it prefers a connected Bluetooth audio device
 * (the glasses when they pair as a headset) and falls back to the earpiece, which is quiet enough
 * to keep the translation to the wearer.
 */
object AudioRouting {
    private const val TAG = "AudioRouting"

    fun speaker(context: Context) {
        val manager = audioManager(context) ?: return
        runCatching {
            if (manager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                manager.mode = AudioManager.MODE_NORMAL
            }
            manager.isSpeakerphoneOn = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                manager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                manager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                manager.isBluetoothScoOn = false
            }
        }
    }

    /** Returns true when a Bluetooth device actually took the audio. */
    fun glasses(context: Context): Boolean {
        val manager = audioManager(context) ?: return false
        // Listing the communication devices touches the audio service and the BLE stack; a phone
        // without the BLUETOOTH_CONNECT grant throws here, so the lookup itself is guarded.
        val bluetooth = runCatching { bluetoothOutput(manager) }
            .onFailure { Log.w(TAG, "bluetooth lookup failed: ${it.message}") }
            .getOrNull()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (bluetooth != null) {
                    manager.setCommunicationDevice(bluetooth)
                } else {
                    manager.clearCommunicationDevice()
                    manager.isSpeakerphoneOn = false
                }
            } else {
                @Suppress("DEPRECATION")
                if (bluetooth != null) {
                    manager.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    manager.isBluetoothScoOn = true
                }
                manager.mode = AudioManager.MODE_IN_COMMUNICATION
                manager.isSpeakerphoneOn = false
            }
        }.onFailure { Log.w(TAG, "glasses routing failed: ${it.message}") }
        Log.i(TAG, "private route bluetooth=${bluetooth?.productName ?: "none"}")
        return bluetooth != null
    }

    fun release(context: Context) {
        val manager = audioManager(context) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                manager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                manager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                manager.isBluetoothScoOn = false
            }
            manager.isSpeakerphoneOn = false
            manager.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun bluetoothOutput(manager: AudioManager): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val candidates = manager.availableCommunicationDevices
            val types = setOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
            )
            return candidates.firstOrNull { it.type in types }
        }
        @Suppress("DEPRECATION")
        val devices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: return null
        return devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
    }

    private fun audioManager(context: Context): AudioManager? =
        runCatching { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
}
