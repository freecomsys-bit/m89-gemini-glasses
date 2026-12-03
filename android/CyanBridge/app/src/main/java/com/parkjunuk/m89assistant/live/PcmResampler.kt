package com.parkjunuk.m89assistant.live

import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Streaming mono PCM16 sample-rate converter (linear interpolation).
 *
 * The glasses microphone pipeline runs at 16 kHz; OpenAI's realtime input wants 24 kHz PCM16.
 * The fractional read position carries over from one chunk to the next, so a chunk boundary does
 * not click.
 */
class PcmResampler(
    private val inputRate: Int = 16_000,
    private val outputRate: Int = 24_000,
) {
    private val step = inputRate.toDouble() / outputRate
    private var position = 0.0

    fun resample(input: ByteArray): ByteArray {
        val samples = input.size / 2
        if (samples <= 0) return ByteArray(0)
        val estimated = (samples * outputRate / inputRate + 2) * 2
        val out = ByteArrayOutputStream(estimated)
        var index = position
        while (index < samples) {
            val whole = index.toInt()
            val fraction = index - whole
            val current = readSample(input, whole).toDouble()
            val next = if (whole + 1 < samples) readSample(input, whole + 1).toDouble() else current
            val value = (current + (next - current) * fraction).roundToInt().coerceIn(-32_768, 32_767)
            out.write(value and 0xFF)
            out.write((value shr 8) and 0xFF)
            index += step
        }
        position = index - samples
        if (position < 0.0) position = 0.0
        return out.toByteArray()
    }

    fun reset() {
        position = 0.0
    }

    private fun readSample(bytes: ByteArray, index: Int): Int {
        val offset = index * 2
        if (offset + 1 >= bytes.size) return 0
        val low = bytes[offset].toInt() and 0xFF
        val high = bytes[offset + 1].toInt()
        return (high shl 8) or low
    }
}
