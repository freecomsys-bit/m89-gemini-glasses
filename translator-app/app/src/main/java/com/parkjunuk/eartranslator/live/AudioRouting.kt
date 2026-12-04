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
 *
 * Which device is chosen is [AudioOutputPolicy]'s decision, and it never hands SCO back: a headset
 * appears twice in the output list (A2DP for music, SCO for calls), and the SCO entry can come
 * first. Pinning a `USAGE_MEDIA` track to it is what made 1.0.1 play the translation into silence.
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
        /** The badge device talks Bluetooth (SCO counts). */
        val bluetooth: Boolean,
        /**
         * A media route into an ear was found, so sound really plays there. False when only the
         * headset's SCO call route is connected: the earbud is on the head, but the translation
         * comes out of the phone speaker, and the echo gate must treat it as a speaker.
         */
        val headset: Boolean,
        /** The device to pin a media track to, or null for the system's default media routing. */
        val device: AudioDeviceInfo?,
    )

    /** What a platform output device is, for [AudioOutputPolicy]. Named constants, no magic ints. */
    fun kindOf(type: Int): EarOutputKind = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> EarOutputKind.A2DP
        AudioDeviceInfo.TYPE_BLE_HEADSET -> EarOutputKind.BLE_HEADSET
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> EarOutputKind.BLE_SPEAKER
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> EarOutputKind.WIRED_HEADSET
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> EarOutputKind.WIRED_HEADPHONES
        AudioDeviceInfo.TYPE_USB_HEADSET -> EarOutputKind.USB_HEADSET
        AudioDeviceInfo.TYPE_HEARING_AID -> EarOutputKind.HEARING_AID
        AudioDeviceInfo.TYPE_BLE_HEARING_AID -> EarOutputKind.HEARING_AID
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> EarOutputKind.BLUETOOTH_SCO
        // A generic USB device/USB accessory stays OTHER on purpose: it may be a sound card
        // driving room speakers, and calling that an ear would shorten the echo gate wrongly.
        else -> EarOutputKind.OTHER
    }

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
        val kinds = devices.map { kindOf(it.type) }
        val mediaIndex = AudioOutputPolicy.mediaIndex(kinds)
        val badgeIndex = AudioOutputPolicy.badgeIndex(kinds)
            ?: return Output("폰 스피커", false, false, null)
        val badge = devices[badgeIndex]
        val kind = kinds[badgeIndex]
        val media = mediaIndex?.let { devices[it] }
        val label = nameOf(context, badge).ifBlank {
            when (kind) {
                EarOutputKind.HEARING_AID -> "보청기"
                EarOutputKind.WIRED_HEADSET,
                EarOutputKind.WIRED_HEADPHONES,
                EarOutputKind.USB_HEADSET,
                -> "유선 이어폰"
                EarOutputKind.BLUETOOTH_SCO -> "블루투스 이어폰 (통화 채널)"
                else -> "블루투스 이어폰"
            }
        }
        return Output(
            label = label,
            bluetooth = kind.bluetooth,
            headset = media != null,
            device = media,
        )
    }

    /**
     * The external output playback should pin to, if any. Pinning keeps the translation in the ear
     * for the whole sentence even if the phone hands routing over mid-utterance.
     */
    fun earbuds(context: Context): AudioDeviceInfo? = output(context).device

    /** The microphone "내 말 통역하기" records from, and how to name it on screen. */
    data class Mic(
        val label: String,
        /** True when an earbud/headset microphone was found: the phone microphone is not used. */
        val earbud: Boolean,
        val bluetooth: Boolean,
        val device: AudioDeviceInfo?,
        val type: Int,
    )

    /**
     * Chooses the microphone for my own Korean: the connected earbud's when there is one, the
     * phone's own otherwise. [MicInputPolicy] decides the order; this only reads the platform.
     */
    fun micInput(context: Context): Mic {
        val audio = manager(context)
        val inputs = runCatching { audio?.getDevices(AudioManager.GET_DEVICES_INPUTS) }
            .getOrNull()
            .orEmpty()
        val index = MicInputPolicy.earIndex(inputs.map { it.type }) ?: return phoneMic()
        val device = inputs[index]
        val kind = kindOf(device.type)
        val fallback = when (kind) {
            EarOutputKind.BLUETOOTH_SCO, EarOutputKind.BLE_HEADSET -> "블루투스 이어폰"
            EarOutputKind.WIRED_HEADSET, EarOutputKind.USB_HEADSET -> "유선 이어폰"
            else -> "이어폰"
        }
        return Mic(
            label = nameOf(context, device).ifBlank { fallback } + " 마이크",
            earbud = true,
            bluetooth = kind.bluetooth,
            device = device,
            type = device.type,
        )
    }

    private fun phoneMic(): Mic =
        Mic(MicInputPolicy.label(false), earbud = false, bluetooth = false, device = null, type = 0)

    /**
     * Opens the route an earbud microphone needs and returns true when it is usable.
     *
     * A classic (HFP) headset only carries its microphone inside a call: the audio mode is switched
     * to communication and SCO is started, which is why [closeEarbudMic] must always follow. LE
     * Audio needs the earbud as the communication device instead. Wired and USB headsets need no
     * mode change at all; the preferred-device pin is enough.
     */
    fun openEarbudMic(context: Context, mic: Mic): Boolean {
        val audio = manager(context) ?: return false
        if (mic.device == null) return false
        return runCatching {
            when {
                MicInputPolicy.needsSco(mic.type) -> {
                    audio.mode = AudioManager.MODE_IN_COMMUNICATION
                    @Suppress("DEPRECATION")
                    audio.isSpeakerphoneOn = false
                    @Suppress("DEPRECATION")
                    if (!audio.isBluetoothScoOn) {
                        @Suppress("DEPRECATION")
                        audio.startBluetoothSco()
                        // The SCO link comes up asynchronously; a lost first syllable is worse than
                        // this short wait.
                        val deadline = System.currentTimeMillis() + SCO_WAIT_MS
                        @Suppress("DEPRECATION")
                        while (!audio.isBluetoothScoOn && System.currentTimeMillis() < deadline) {
                            Thread.sleep(20)
                        }
                    }
                    true
                }
                mic.type == AudioDeviceInfo.TYPE_BLE_HEADSET -> {
                    audio.mode = AudioManager.MODE_IN_COMMUNICATION
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val ear = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                        if (ear != null) audio.setCommunicationDevice(ear)
                    }
                    true
                }
                else -> true
            }
        }.getOrDefault(false)
    }

    /** Undoes [openEarbudMic] at once, so the next media route (A2DP) is not held down. */
    fun closeEarbudMic(context: Context) = restore(context)

    private const val SCO_WAIT_MS = 600L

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
