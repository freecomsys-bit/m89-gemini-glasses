package com.parkjunuk.eartranslator.live

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream

/**
 * Push-to-talk recording for "내 말 통역하기": 16 kHz mono PCM16 captured to memory and wrapped as a
 * WAV file for one audio translation request.
 *
 * VOICE_RECOGNITION again — a call-mode source would put the earbuds into HFP and drop the media
 * route the translation is playing on.
 *
 * 1.0.3 records my own Korean through the earbud microphone when one is connected
 * ([MicInputPolicy]): that is the microphone already at my mouth, and it leaves the phone's
 * microphone to the continuous interpreter. With nothing in the ear the phone's own microphone is
 * used. The route is closed again the moment the recording ends, so the earbuds return to A2DP and
 * the live translation keeps playing there.
 */
class SpeechRecorder {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_SECONDS = 20
    }

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val pcm = ByteArrayOutputStream()
    @Volatile private var running = false
    @Volatile var level: Float = 0f
        private set
    @Volatile var startedAt: Long = 0L
        private set

    /** The microphone this recording is using, for the label under the button. */
    @Volatile var mic: AudioRouting.Mic? = null
        private set

    private var context: Context? = null

    val isRecording: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(context: Context): Boolean {
        if (running) return true
        val app = context.applicationContext
        this.context = app
        pcm.reset()
        val chosen = runCatching { AudioRouting.micInput(app) }.getOrNull()
        mic = chosen
        // The earbud route is opened first: the preferred device below only helps once it exists.
        val earbud = chosen != null && chosen.earbud && chosen.device != null &&
            runCatching { AudioRouting.openEarbudMic(app, chosen) }.getOrDefault(false)
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(6_400)
        val created = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(minBuffer * 2)
                .build()
        }.getOrNull()
        if (created == null || created.state != AudioRecord.STATE_INITIALIZED) {
            created?.release()
            if (earbud) closeRoute()
            mic = null
            return false
        }
        if (earbud) {
            val pinned = runCatching { created.setPreferredDevice(chosen?.device) }.getOrDefault(false)
            if (!pinned) {
                // The earbud route could not be pinned: record from the phone instead of nothing.
                closeRoute()
                mic = chosen?.copy(earbud = false)
            }
        }
        record = created
        running = true
        startedAt = System.currentTimeMillis()
        if (runCatching { created.startRecording() }.isFailure) {
            running = false
            created.release()
            record = null
            if (earbud) closeRoute()
            mic = null
            return false
        }
        thread = Thread({
            val buffer = ShortArray(1_600)
            val bytes = ByteArray(3_200)
            while (running) {
                val read = runCatching { created.read(buffer, 0, buffer.size) }.getOrDefault(-1)
                if (read <= 0) continue
                var sum = 0.0
                for (index in 0 until read) {
                    val value = buffer[index].toInt()
                    sum += (value * value).toDouble()
                    bytes[index * 2] = (value and 0xFF).toByte()
                    bytes[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
                }
                level = (kotlin.math.sqrt(sum / read) / 32_768.0).toFloat()
                synchronized(pcm) { pcm.write(bytes, 0, read * 2) }
                if (System.currentTimeMillis() - startedAt > MAX_SECONDS * 1_000L) break
            }
        }, "ear-ptt-mic").apply { isDaemon = true }
        thread?.start()
        return true
    }

    /** Stops and returns a WAV file, or null when nothing usable was captured. */
    fun stop(): ByteArray? {
        if (!running && pcm.size() == 0) return null
        val data = stopCapture()
        if (data == null || data.size < SAMPLE_RATE) return null // under ~0.5 s is not speech
        return wav(data)
    }

    fun cancel() {
        stopCapture()
    }

    /** Releases the microphone and puts the audio route back before this call returns. */
    private fun stopCapture(): ByteArray? {
        running = false
        thread?.join(500)
        thread = null
        record?.let {
            runCatching { it.setPreferredDevice(null) }
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        record = null
        // Immediately: a held SCO route is what would keep the live translation out of the earbuds.
        closeRoute()
        mic = null
        return synchronized(pcm) { pcm.toByteArray() }
    }

    private fun closeRoute() {
        context?.let { runCatching { AudioRouting.closeEarbudMic(it) } }
        context = null
    }

    private fun wav(pcmBytes: ByteArray): ByteArray {
        val total = pcmBytes.size + 44
        val header = ByteArray(44)
        fun putInt(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
            header[offset + 2] = ((value shr 16) and 0xFF).toByte()
            header[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
        fun putShort(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
        "RIFF".toByteArray().copyInto(header, 0)
        putInt(4, total - 8)
        "WAVE".toByteArray().copyInto(header, 8)
        "fmt ".toByteArray().copyInto(header, 12)
        putInt(16, 16)
        putShort(20, 1) // PCM
        putShort(22, 1) // mono
        putInt(24, SAMPLE_RATE)
        putInt(28, SAMPLE_RATE * 2)
        putShort(32, 2)
        putShort(34, 16)
        "data".toByteArray().copyInto(header, 36)
        putInt(40, pcmBytes.size)
        return header + pcmBytes
    }
}
