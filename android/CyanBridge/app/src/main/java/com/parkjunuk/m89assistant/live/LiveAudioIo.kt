package com.parkjunuk.m89assistant.live

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Microphone capture (16 kHz PCM16) and model playback (24 kHz PCM16) for Gemini Live.
 *
 * Capture uses VOICE_COMMUNICATION so the platform's echo canceller keeps the assistant from
 * hearing its own speaker output. Local energy is turned into speech start/end events for the
 * "사진 자동 촬영" toggle.
 */
class LiveAudioIo(
    private val context: Context,
    private val onMicChunk: (ByteArray) -> Unit,
    private val onSpeechStart: () -> Unit,
    private val onSpeechEnd: () -> Unit,
    private val onError: (String) -> Unit,
) {
    companion object {
        private const val TAG = "LiveAudioIo"
        const val INPUT_RATE = 16_000
        const val OUTPUT_RATE = 24_000
        /** 100 ms of 16 kHz mono PCM16: 1,600 samples, 3,200 bytes per Live frame. */
        private const val CHUNK_SAMPLES = 1_600
        private const val SPEECH_RMS = 0.020
        private const val SPEECH_ONSET_FRAMES = 2
        private const val SPEECH_HANGOVER_MS = 800L
    }

    private val playing = AtomicBoolean(false)
    private val captureRunning = AtomicBoolean(false)
    @Volatile private var record: AudioRecord? = null
    @Volatile private var track: AudioTrack? = null
    private var captureThread: Thread? = null
    private val playback = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "m89-live-playback").apply { isDaemon = true }
    }
    private var audioFocus: AudioFocusRequestCompat? = null

    private var speaking = false
    private var speechFrames = 0
    private var lastSpeechAt = 0L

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
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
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
        runCatching { created.startRecording() }
            .onFailure {
                captureRunning.set(false)
                created.release()
                record = null
                onError("마이크 녹음을 시작하지 못했습니다: ${it.message}")
                return
            }
        requestAudioFocus()
        val thread = Thread({ captureLoop(created) }, "m89-live-mic").apply { isDaemon = true }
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
            var sum = 0.0
            for (i in 0 until read) {
                val value = samples[i].toInt()
                sum += (value * value).toDouble()
                bytes[i * 2] = (value and 0xFF).toByte()
                bytes[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
            }
            val chunk = bytes.copyOf(read * 2)
            val rms = sqrt(sum / read) / 32_768.0
            detectSpeech(rms)
            // Always stream: the user must be able to interrupt the model by speaking.
            onMicChunk(chunk)
        }
    }

    private fun detectSpeech(rms: Double) {
        val now = System.currentTimeMillis()
        if (rms >= SPEECH_RMS) {
            lastSpeechAt = now
            speechFrames++
            if (!speaking && speechFrames >= SPEECH_ONSET_FRAMES) {
                speaking = true
                onSpeechStart()
            }
        } else {
            speechFrames = 0
            if (speaking && now - lastSpeechAt >= SPEECH_HANGOVER_MS) {
                speaking = false
                onSpeechEnd()
            }
        }
    }

    fun stopCapture() {
        captureRunning.set(false)
        captureThread?.let { thread -> runCatching { thread.join(500) } }
        captureThread = null
        record?.let { audioRecord ->
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
        }
        record = null
        speaking = false
        speechFrames = 0
        abandonAudioFocus()
    }

    /** Plays one 24 kHz PCM16 chunk from the model. */
    fun play(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        val output = ensureTrack() ?: return
        playing.set(true)
        playback.execute {
            runCatching {
                if (output.playState != AudioTrack.PLAYSTATE_PLAYING) output.play()
                output.write(pcm, 0, pcm.size)
            }.onFailure { Log.w(TAG, "AudioTrack write failed: ${it.message}") }
        }
    }

    /** Stops the model's queued audio after a server-side interruption. */
    fun interrupt() {
        playing.set(false)
        val output = track ?: return
        runCatching {
            output.pause()
            output.flush()
        }
    }

    fun release() {
        stopCapture()
        playing.set(false)
        track?.let { output ->
            runCatching { output.pause() }
            runCatching { output.flush() }
            runCatching { output.release() }
        }
        track = null
        playback.shutdownNow()
    }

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
            onError("스피커를 열지 못했습니다: ${error.message}")
            return null
        }
        track = created
        return created
    }

    // ── audio focus ──────────────────────────────────────────────────────────

    private fun requestAudioFocus() {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val request = AudioFocusRequestCompat(manager)
        audioFocus = request
        request.request()
    }

    private fun abandonAudioFocus() {
        audioFocus?.abandon()
        audioFocus = null
    }

    /** Small wrapper so the session keeps one focus request across Android versions. */
    private class AudioFocusRequestCompat(private val manager: AudioManager) {
        private var request: android.media.AudioFocusRequest? = null

        fun request() {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val focusRequest = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener { }
                .build()
            request = focusRequest
            runCatching { manager.requestAudioFocus(focusRequest) }
        }

        fun abandon() {
            request?.let { runCatching { manager.abandonAudioFocusRequest(it) } }
            request = null
        }
    }
}
