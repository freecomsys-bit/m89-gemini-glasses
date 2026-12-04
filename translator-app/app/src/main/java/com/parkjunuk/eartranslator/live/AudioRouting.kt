package com.parkjunuk.eartranslator.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Which ear the app talks into, and which one it listens from.
 *
 * The partner's speech is captured by the phone's own microphone and the Korean translation is
 * played as media, so the earbuds stay on A2DP: the app never enters the headset's call mode
 * (HFP/SCO), which would narrow the microphone and take the music-quality route away from the
 * earbuds. My own push-to-talk translation is the opposite case — the person in front of me has to
 * hear it — so that one is routed to the phone's loudspeaker through the communication device.
 */
object AudioRouting {
    private const val TAG = "AudioRouting"

    data class Output(val label: String, val bluetooth: Boolean, val device: AudioDeviceInfo?)

    private fun manager(context: Context): AudioManager? =
        runCatching { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()

    /** True when the app may read a Bluetooth device's name (Android 12+ needs the permission). */
    private fun canReadBluetoothName(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * The device a media track would come out of now: a connected earbud/headset when there is one,
     * otherwise the phone's own speaker. The name is what the badge on the main screen shows.
     */
    fun output(context: Context): Output {
        val audio = manager(context) ?: return Output("폰 스피커", false, null)
        val devices = runCatching { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrNull()
            .orEmpty()
        val bluetoothTypes = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
        )
        val headsetTypes = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
        )
        val bluetooth = devices.firstOrNull { it.type in bluetoothTypes }
        if (bluetooth != null) {
            val name = if (canReadBluetoothName(context)) {
                runCatching { bluetooth.productName?.toString() }.getOrNull().orEmpty()
            } else {
                ""
            }
            val label = if (name.isBlank()) "블루투스 이어폰" else name
            return Output(label, true, bluetooth)
        }
        devices.firstOrNull { it.type in headsetTypes }?.let { wired ->
            val name = runCatching { wired.productName?.toString() }.getOrNull().orEmpty()
            return Output(name.ifBlank { "유선 이어폰" }, false, wired)
        }
        return Output("폰 스피커", false, null)
    }

    /** The Bluetooth output a translation should prefer, when one is connected. */
    fun earbuds(context: Context): AudioDeviceInfo? = output(context).takeIf { it.bluetooth }?.device

    /** Sends my translated Korean-side voice to the phone's own loudspeaker. */
    fun toPhoneSpeaker(context: Context) {
        val audio = manager(context) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val speaker = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                audio.mode = AudioManager.MODE_IN_COMMUNICATION
                if (speaker != null) {
                    audio.setCommunicationDevice(speaker)
                } else {
                    audio.clearCommunicationDevice()
                    @Suppress("DEPRECATION")
                    audio.isSpeakerphoneOn = true
                }
            } else {
                audio.mode = AudioManager.MODE_IN_COMMUNICATION
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn = true
            }
        }.onFailure { Log.w(TAG, "speaker routing failed: ${it.message}") }
    }

    /** Back to plain media playback, so the earbuds take the next translation again. */
    fun restore(context: Context) {
        val audio = manager(context) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audio.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audio.isSpeakerphoneOn = false
            }
            @Suppress("DEPRECATION")
            runCatching { audio.stopBluetoothSco() }
            audio.mode = AudioManager.MODE_NORMAL
        }.onFailure { Log.w(TAG, "restore failed: ${it.message}") }
    }

    /** Adds the audio device callback; returns the remover, or null when the service is missing. */
    fun watchDevices(context: Context, onChange: () -> Unit): (() -> Unit)? {
        val audio = manager(context) ?: return null
        val callback = object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = onChange()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = onChange()
        }
        val remover: () -> Unit = {
            runCatching { audio.unregisterAudioDeviceCallback(callback) }
            Unit
        }
        return runCatching {
            audio.registerAudioDeviceCallback(callback, null)
            remover
        }.getOrNull()
    }
}
