package com.parkjunuk.m89assistant.live

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/**
 * Push-to-talk recording for the interpreter tab: 16 kHz mono PCM16 captured to memory and wrapped
 * as a WAV file for one Gemini audio request.
 */
class SpeechRecorder {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val MAX_SECONDS = 15
    }

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val pcm = ByteArrayOutputStream()
    @Volatile private var running = false
    @Volatile var level: Float = 0f
        private set
    @Volatile var startedAt: Long = 0L
        private set

    val isRecording: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        pcm.reset()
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
        }.getOrNull() ?: return false
        if (created.state != AudioRecord.STATE_INITIALIZED) {
            created.release()
            return false
        }
        record = created
        running = true
        startedAt = System.currentTimeMillis()
        if (runCatching { created.startRecording() }.isFailure) {
            running = false
            created.release()
            record = null
            return false
        }
        thread = Thread({
            val buffer = ShortArray(1_600)
            val bytes = ByteArray(3_200)
            while (running) {
                val read = runCatching { created.read(buffer, 0, buffer.size) }.getOrDefault(-1)
                if (read <= 0) continue
                var sum = 0.0
                for (i in 0 until read) {
                    val value = buffer[i].toInt()
                    sum += (value * value).toDouble()
                    bytes[i * 2] = (value and 0xFF).toByte()
                    bytes[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
                }
                level = (sqrt(sum / read) / 32_768.0).toFloat()
                synchronized(pcm) { pcm.write(bytes, 0, read * 2) }
                if (System.currentTimeMillis() - startedAt > MAX_SECONDS * 1_000L) break
            }
        }, "m89-translate-mic").apply { isDaemon = true }
        thread?.start()
        return true
    }

    /** Stops and returns a WAV file, or null when nothing usable was captured. */
    fun stop(): ByteArray? {
        if (!running && pcm.size() == 0) return null
        running = false
        thread?.join(500)
        thread = null
        record?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        record = null
        val data = synchronized(pcm) { pcm.toByteArray() }
        if (data.size < SAMPLE_RATE) return null // under ~0.5 s is not speech
        return wav(data)
    }

    fun cancel() {
        running = false
        thread?.join(300)
        thread = null
        record?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        record = null
        synchronized(pcm) { pcm.reset() }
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
