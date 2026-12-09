package com.parkjunuk.eartranslator.live

import java.io.ByteArrayOutputStream
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 1.0.23: the two WAV directions the 🧱 3단 mode needs.
 *
 * Out: one utterance of 16 kHz mono PCM16 goes to the translation request as a WAV file, built here
 * instead of by [SpeechRecorder] because the pipeline keeps its own buffer and is not a recording.
 *
 * In: the phone's speech engine writes a translation to a file (`synthesizeToFile`), and the app has
 * to hand the samples to the stereo track that puts them in one ear. Engines disagree about the
 * file: most write 22.05 kHz or 24 kHz mono PCM16, some add a LIST chunk or an odd chunk order, a
 * few write 8-bit. [read] takes what it can read and says no to the rest, so a strange engine
 * degrades to "no sound" instead of noise in someone's ear.
 *
 * Pure Kotlin and Android-free, so both directions are pinned by a JVM test ([WavPcmTest]).
 */
object WavPcm {
    /** Mono PCM16, whatever the file said its rate and channel count were. */
    data class Clip(val pcm: ByteArray, val sampleRate: Int, val channels: Int)

    /** 16 kHz mono PCM16 wrapped in a 44-byte RIFF header, the shape the one-shot request expects. */
    fun wrap(pcm16: ByteArray, sampleRate: Int = 16_000): ByteArray {
        val total = pcm16.size + 44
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
        putInt(24, sampleRate)
        putInt(28, sampleRate * 2)
        putShort(32, 2)
        putShort(34, 16)
        "data".toByteArray().copyInto(header, 36)
        putInt(40, pcm16.size)
        return header + pcm16
    }

    /**
     * The samples of a PCM16 WAV file, or null when the file is not one (a header the app does not
     * understand, 8/24-bit samples, or a file the engine left empty).
     *
     * The chunk list is walked instead of assuming `fmt ` and `data` sit at fixed offsets: an engine
     * that writes a LIST chunk after `fmt ` would otherwise be read as noise.
     */
    fun read(wav: ByteArray): Clip? {
        if (wav.size < 44) return null
        if (readAscii(wav, 0, 4) != "RIFF" || readAscii(wav, 8, 4) != "WAVE") return null
        var offset = 12
        var sampleRate = 0
        var channels = 0
        var bits = 0
        var dataStart = -1
        var dataSize = 0
        while (offset + 8 <= wav.size) {
            val id = readAscii(wav, offset, 4)
            val size = readInt(wav, offset + 4).coerceAtLeast(0)
            val body = offset + 8
            when (id) {
                "fmt " -> {
                    if (body + 16 > wav.size) return null
                    channels = readShort(wav, body + 2)
                    sampleRate = readInt(wav, body + 4)
                    bits = readShort(wav, body + 14)
                }
                "data" -> {
                    dataStart = body
                    dataSize = min(size, wav.size - body)
                    break
                }
            }
            // Chunks are word-aligned: an odd size carries one padding byte.
            offset = body + size + (size and 1)
        }
        if (dataStart < 0 || dataSize <= 0) return null
        if (bits != 16) return null
        if (channels <= 0 || sampleRate <= 0) return null
        val end = dataStart + dataSize - (dataSize % (2 * channels))
        return Clip(wav.copyOfRange(dataStart, end), sampleRate, channels)
    }

    /**
     * The clip as the 24 kHz mono PCM16 the earbud track plays: stereo is mixed down first, then the
     * rate is converted, because [PcmResampler] works on one stream.
     */
    fun toPlaybackPcm(clip: Clip, outputRate: Int = InterpreterAudioIo.OUTPUT_RATE): ByteArray {
        val mono = if (clip.channels <= 1) clip.pcm else downmix(clip.pcm, clip.channels)
        if (clip.sampleRate == outputRate) return mono
        return PcmResampler(inputRate = clip.sampleRate, outputRate = outputRate).resample(mono)
    }

    /** True when the samples are all zero: the engine said it spoke but said nothing. */
    fun isSilent(pcm: ByteArray): Boolean = pcm.all { it == 0.toByte() }

    private fun downmix(pcm: ByteArray, channels: Int): ByteArray {
        val frames = pcm.size / (2 * channels)
        val out = ByteArrayOutputStream(frames * 2)
        for (frame in 0 until frames) {
            var sum = 0
            for (channel in 0 until channels) {
                sum += readSample(pcm, (frame * channels + channel) * 2)
            }
            val mixed = (sum.toDouble() / channels).roundToInt().coerceIn(-32_768, 32_767)
            out.write(mixed and 0xFF)
            out.write((mixed shr 8) and 0xFF)
        }
        return out.toByteArray()
    }

    private fun readSample(bytes: ByteArray, offset: Int): Int {
        if (offset + 1 >= bytes.size) return 0
        val low = bytes[offset].toInt() and 0xFF
        val high = bytes[offset + 1].toInt()
        return (high shl 8) or low
    }

    private fun readAscii(bytes: ByteArray, offset: Int, length: Int): String {
        if (offset + length > bytes.size) return ""
        return String(bytes, offset, length, Charsets.US_ASCII)
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int {
        if (offset + 4 > bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun readShort(bytes: ByteArray, offset: Int): Int {
        if (offset + 2 > bytes.size) return 0
        return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }
}
