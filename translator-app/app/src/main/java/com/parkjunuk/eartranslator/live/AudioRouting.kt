package com.parkjunuk.eartranslator.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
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
 *
 * [Output.headset] is what the echo gate keys on: with the translation in an earbud only a little
 * of it reaches the microphone, but through the phone speaker all of it does.
 */
object AudioRouting {
    private const val TAG = "AudioRouting"

    /**
     * How long the microphone must stay gated after the translation stops playing; see [EchoGate].
     * Long on the phone speaker (the case that looped), short in an earbud.
     */
    const val SPEAKER_ECHO_TAIL_MS = EchoGate.SPEAKER_TAIL_MS
    const val HEADSET_ECHO_TAIL_MS = EchoGate.HEADSET_TAIL_MS

    data class Output(
        val label: String,
        val bluetooth: Boolean,
        /** Bluetooth, USB, wired or a hearing aid: sound goes into an ear, not into the room. */
        val headset: Boolean,
        val device: AudioDeviceInfo?,
    )

    private val BLUETOOTH_TYPES = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
    )

    // A generic USB device/USB accessory is left out on purpose: it may be a sound card driving
    // room speakers, and calling that an ear device would shorten the echo gate wrongly.
    private val WIRED_TYPES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
    )

    private fun manager(context: Context): AudioManager? =
        runCatching { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()

    /** True when the app may read a Bluetooth device's name (Android 12+ needs the permission). */
    private fun canReadBluetoothName(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private fun nameOf(context: Context, info: AudioDeviceInfo): String =
        if (canReadBluetoothName(context)) {
            runCatching { info.productName?.toString() }.getOrNull().orEmpty()
        } else {
            ""
        }

    /**
     * The device a media track would come out of now: a connected earbud/headset when there is one,
     * otherwise the phone's own speaker. The name is what the badge on the main screen shows.
     */
    fun output(context: Context): Output {
        val audio = manager(context) ?: return Output("폰 스피커", false, false, null)
        val devices = runCatching { audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrNull()
            .orEmpty()
        devices.firstOrNull { it.type in BLUETOOTH_TYPES }?.let { bluetooth ->
            val label = nameOf(context, bluetooth).ifBlank { "블루투스 이어폰" }
            return Output(label, true, true, bluetooth)
        }
        devices.firstOrNull { it.type in WIRED_TYPES }?.let { wired ->
            val label = nameOf(context, wired).ifBlank { "유선 이어폰" }
            return Output(label, false, true, wired)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_HEARING_AID }?.let { aid ->
                val label = nameOf(context, aid).ifBlank { "보청기" }
                return Output(label, true, true, aid)
            }
        }
        return Output("폰 스피커", false, false, null)
    }

    /**
     * The external output playback should pin to, if any. Pinning keeps the translation in the ear
     * for the whole sentence even if the phone hands routing over mid-utterance.
     */
    fun earbuds(context: Context): AudioDeviceInfo? = output(context).takeIf { it.headset }?.device

    /** How long the microphone stays gated after playback, for the current output. */
    fun echoTailMillis(context: Context): Long =
        if (output(context).headset) HEADSET_ECHO_TAIL_MS else SPEAKER_ECHO_TAIL_MS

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

    /**
     * Adds the audio device callback; returns the remover, or null when the service is missing.
     * The callback runs on the main thread so the badge redraws as soon as earbuds come or go.
     */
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
            audio.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
            remover
        }.getOrNull()
    }
}
