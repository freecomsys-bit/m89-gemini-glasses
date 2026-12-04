package com.parkjunuk.eartranslator.live

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The earbud interpreter's two audio paths.
 *
 * Capture is the phone's own microphone at 16 kHz mono PCM16, opened as [MediaRecorder.AudioSource.VOICE_RECOGNITION].
 * That source is deliberate: `VOICE_COMMUNICATION` tells the platform this is a phone call, which
 * on many phones switches the connected earbuds into HFP/SCO — the microphone narrows to call
 * quality and the earbud stops taking the media route, so the translation could not be heard in
 * the earbud. `VOICE_RECOGNITION` keeps full-band audio, keeps A2DP in place, and does not apply
 * the call echo canceller that would eat the other person's voice.
 *
 * Playback is 24 kHz mono PCM16 as [AudioAttributes.USAGE_MEDIA] with the audio mode left at
 * MODE_NORMAL, so the Korean translation comes out of whatever the phone is playing media on —
 * the connected earbuds. When an earbud is connected, the track is pinned to its media route as a
 * preferred device so a speaker/headset change cannot move the translation away mid-sentence.
 * [AudioRouting] never offers the headset's SCO call route for that pin: a media track pinned to
 * SCO plays nothing (the 1.0.1 silence bug). When earbuds come or go while the track is running,
 * the device callback re-pins it instead of waiting for the next sentence.
 *
 * [muted] drops microphone chunks without closing the device (the push-to-talk button uses it so
 * the live interpreter does not translate my own Korean into the earbud).
 *
 * The echo gate is the second, continuous reason to drop microphone chunks: while a translation is
 * queued or playing, and for [AudioRouting.HEADSET_ECHO_TAIL_MS] / [AudioRouting.SPEAKER_ECHO_TAIL_MS]
 * after it, the microphone is still hearing the app's own Korean and must not forward it. Silence of
 * the same length is sent instead of nothing, so the server keeps seeing a live stream at real-time
 * pace and its voice-activity detector never mistakes the gap for the end of the conversation.
 */
class InterpreterAudioIo(
    private val context: Context,
    private val onChunk: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    companion object {
        private const val TAG = "InterpreterAudioIo"
        const val INPUT_RATE = 16_000
        const val OUTPUT_RATE = 24_000

        /** 100 ms of 16 kHz mono PCM16: 1,600 samples, 3,200 bytes per Live frame. */
        private const val CHUNK_SAMPLES = 1_600

        /** How often the echo tail and the pinned device are re-read while running. */
        private const val ROUTING_REFRESH_MS = 1_000L
    }

    val sampleRate: Int get() = INPUT_RATE

    @Volatile
    var muted: Boolean = false

    private val captureRunning = AtomicBoolean(false)
    @Volatile
    private var record: AudioRecord? = null
    @Volatile
    private var track: AudioTrack? = null
    private var captureThread: Thread? = null
    private val playback = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ear-interpreter-playback").apply { isDaemon = true }
    }
    private var focusRequest: android.media.AudioFocusRequest? = null

    /** Chunks handed to [play] that have not finished being written yet. */
    private val pendingPlayback = AtomicInteger(0)

    /** Elapsed realtime of the last finished write; the echo tail counts from here. */
    @Volatile
    private var lastPlaybackEndAtMillis = 0L

    /** Tail for the current output: long on the phone speaker, short in an earbud. */
    @Volatile
    private var echoTailMillis = AudioRouting.SPEAKER_ECHO_TAIL_MS

    /** The ear device the track should currently be pinned to; null = system media routing. */
    @Volatile
    private var preferredDevice: AudioDeviceInfo? = null

    /** [AudioDeviceInfo.id] of the device the running track is pinned to (null when unpinned). */
    @Volatile
    private var pinnedDeviceId: Int? = null

    /** Keeps the routing current the moment earbuds are plugged in or taken out. */
    private var deviceWatch: (() -> Unit)? = null

    @Volatile
    private var lastRoutingReadMillis = 0L

    @Volatile
    private var gateLogged = false

    @SuppressLint("MissingPermission")
    fun startCapture() {
        if (captureRunning.getAndSet(true)) return
        val minBuffer = AudioRecord.getMinBufferSize(
            INPUT_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(CHUNK_SAMPLES * 4)
        val created = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(INPUT_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(minBuffer * 2)
                .build()
        }.getOrElse { error ->
            captureRunning.set(false)
            onError("마이크를 열지 못했습니다: ${error.message}")
            return
        }
        if (created.state != AudioRecord.STATE_INITIALIZED) {
            created.release()
            captureRunning.set(false)
            onError("마이크를 초기화하지 못했습니다")
            return
        }
        record = created
        val started = runCatching { created.startRecording() }
        if (started.isFailure) {
            captureRunning.set(false)
            runCatching { created.release() }
            record = null
            onError("마이크 녹음을 시작하지 못했습니다: ${started.exceptionOrNull()?.message}")
            return
        }
        refreshRouting(SystemClock.elapsedRealtime(), force = true)
        deviceWatch = AudioRouting.watchDevices(context) {
            refreshRouting(SystemClock.elapsedRealtime(), force = true)
        }
        requestAudioFocus()
        val thread = Thread({ captureLoop(created) }, "ear-interpreter-mic").apply { isDaemon = true }
        captureThread = thread
        thread.start()
    }

    private fun captureLoop(audioRecord: AudioRecord) {
        val samples = ShortArray(CHUNK_SAMPLES)
        val bytes = ByteArray(CHUNK_SAMPLES * 2)
        while (captureRunning.get()) {
            val read = runCatching { audioRecord.read(samples, 0, samples.size) }.getOrDefault(-1)
            if (read <= 0) {
                if (read < 0) {
                    Log.w(TAG, "AudioRecord read failed: $read")
                    break
                }
                continue
            }
            if (muted) continue
            val now = SystemClock.elapsedRealtime()
            if (EchoGate.shouldMute(now, lastPlaybackEndAtMillis, pendingPlayback.get(), echoTailMillis)) {
                // Sending silence keeps the 100 ms stream ticking without feeding the app's own voice
                // back to the server.
                if (!gateLogged) {
                    gateLogged = true
                    Log.i(TAG, "echo gate closed (tail ${echoTailMillis}ms)")
                }
                onChunk(ByteArray(read * 2))
                continue
            }
            if (gateLogged) {
                gateLogged = false
                Log.i(TAG, "echo gate open")
            }
            for (index in 0 until read) {
                val value = samples[index].toInt()
                bytes[index * 2] = (value and 0xFF).toByte()
                bytes[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
            }
            onChunk(bytes.copyOf(read * 2))
        }
    }

    fun stopCapture() {
        captureRunning.set(false)
        deviceWatch?.invoke()
        deviceWatch = null
        captureThread?.let { thread -> runCatching { thread.join(500) } }
        captureThread = null
        record?.let { audioRecord ->
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
        }
        record = null
        abandonAudioFocus()
    }

    /** Plays one 24 kHz PCM16 chunk of Korean speech. */
    fun play(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        refreshRouting(SystemClock.elapsedRealtime())
        val output = ensureTrack() ?: return
        pendingPlayback.incrementAndGet()
        val queued = runCatching {
            playback.execute {
                try {
                    if (output.playState != AudioTrack.PLAYSTATE_PLAYING) output.play()
                    output.write(pcm, 0, pcm.size)
                } catch (error: Throwable) {
                    Log.w(TAG, "AudioTrack write failed: ${error.message}")
                } finally {
                    lastPlaybackEndAtMillis = SystemClock.elapsedRealtime()
                    pendingPlayback.decrementAndGet()
                }
            }
        }
        if (queued.isFailure) {
            // The session was released under a late frame: nothing will play, so nothing to gate.
            pendingPlayback.decrementAndGet()
            Log.w(TAG, "playback rejected: ${queued.exceptionOrNull()?.message}")
        }
    }

    /** Drops the queued translation after the speaker interrupted the model. */
    fun interrupt() {
        val output = track ?: return
        runCatching {
            output.pause()
            output.flush()
        }
    }

    fun release() {
        stopCapture()
        track?.let { output ->
            runCatching { output.pause() }
            runCatching { output.flush() }
            runCatching { output.release() }
        }
        track = null
        pinnedDeviceId = null
        preferredDevice = null
        pendingPlayback.set(0)
        lastPlaybackEndAtMillis = 0L
        gateLogged = false
        playback.shutdownNow()
    }

    /**
     * Re-reads where the translation comes out: the echo tail that matches it, and the device the
     * track is pinned to. [force] skips the throttle for a device callback, which is the moment
     * the answer changed.
     */
    private fun refreshRouting(nowMillis: Long, force: Boolean = false) {
        if (!force && nowMillis - lastRoutingReadMillis < ROUTING_REFRESH_MS) return
        lastRoutingReadMillis = nowMillis
        val output = runCatching { AudioRouting.output(context) }.getOrNull()
        echoTailMillis = when {
            output == null -> AudioRouting.SPEAKER_ECHO_TAIL_MS
            output.headset -> AudioRouting.HEADSET_ECHO_TAIL_MS
            else -> AudioRouting.SPEAKER_ECHO_TAIL_MS
        }
        preferredDevice = output?.device
        pinTrack()
    }

    /** Moves a running track onto the current ear device, or back to the system default. */
    private fun pinTrack() {
        val current = track ?: return
        val wanted = preferredDevice
        if (deviceIdOf(wanted) == pinnedDeviceId) return
        runCatching { current.setPreferredDevice(wanted) }
            .onSuccess {
                pinnedDeviceId = deviceIdOf(wanted)
                Log.i(TAG, "preferred device -> " + (wanted?.let { "type ${it.type} #${it.id}" } ?: "system default"))
            }
            .onFailure { Log.w(TAG, "preferred device change failed: ${it.message}") }
    }

    private fun deviceIdOf(device: AudioDeviceInfo?): Int? = device?.id

    private fun ensureTrack(): AudioTrack? {
        track?.let { return it }
        val minBuffer = AudioTrack.getMinBufferSize(
            OUTPUT_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4_800)
        val created = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUTPUT_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBuffer * 2)
                .build()
        }.getOrElse { error ->
            onError("이어폰 출력을 열지 못했습니다: ${error.message}")
            return null
        }
        track = created
        // A fresh track has no preferred device yet; play() read the routing just before this.
        pinnedDeviceId = null
        pinTrack()
        return created
    }

    // ── audio focus ──────────────────────────────────────────────────────────

    private fun requestAudioFocus() {
        val manager = runCatching {
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull() ?: return
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = request
        runCatching { manager.requestAudioFocus(request) }
    }

    private fun abandonAudioFocus() {
        val manager = runCatching {
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull()
        focusRequest?.let { request ->
            manager?.let { runCatching { it.abandonAudioFocusRequest(request) } }
        }
        focusRequest = null
    }
}
