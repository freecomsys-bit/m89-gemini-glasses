package com.parkjunuk.eartranslator.live

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The microphone gate that keeps room noise out of the live session.
 *
 * 1.0.11 and earlier forwarded every 100 ms of microphone audio as it was. A fan, traffic, a
 * clinking cup or the tail of a room's air conditioning is not speech, but a speech model that is
 * told to produce something will sometimes produce something for it: the invented sentences the
 * user heard as "가끔 이상한 말". Nothing in the prompt can fix audio that was never words, so the
 * gate closes before the audio leaves the phone.
 *
 * The decision is one frame at a time, on the frame's own RMS energy:
 *
 * - **Above [thresholdRms]** the frame is speech: it is forwarded untouched and the gate opens.
 * - **Below it** the frame is forwarded only while the hangover runs — [hangoverMillis] after the
 *   last speech frame — because a speaker's last syllable ("...입니다", "...です") is quieter than
 *   the rest of the sentence and must not be cut off mid-word.
 * - **After the hangover** the frame is replaced by digital silence of the same length. Silence is
 *   sent rather than nothing for the same reason the echo gate sends it: the server keeps seeing a
 *   live 100 ms stream at real-time pace, and its voice-activity detector reads the quiet as
 *   quiet instead of as a gap it never heard.
 *
 * A sound that starts while the gate is closed opens it on its first above-threshold frame, so
 * there is no added latency at the start of an utterance; the 100 ms frame's RMS over 1,600
 * samples is already too long for a single click to open the gate.
 *
 * Pure Kotlin and Android-free, so the whole rule is unit tested on the JVM ([AudioNoiseGateTest]).
 * It is asked only after [EchoGate]: the app's own translation is never forwarded, whatever its
 * level.
 */
class AudioNoiseGate(
    /** Frame RMS, on the 0..32767 scale of a PCM16 sample, at or above which a frame is speech. */
    private val thresholdRms: Double = DEFAULT_THRESHOLD_RMS,
    /** How long the gate stays open after the last speech frame: longer than an ordinary syllable. */
    private val hangoverMillis: Long = DEFAULT_HANGOVER_MS,
) {
    companion object {
        /**
         * About -42 dBFS. Room tone on a phone microphone sits around 20–120 and ordinary speech
         * around 800–4000, so this sits in the gap: low enough that quiet speech (a partner
         * speaking across a table) still passes, high enough that a fan or a passing car does not.
         */
        const val DEFAULT_THRESHOLD_RMS = 250.0

        /** 500 ms: inside the 400–600 ms an utterance's tail needs, and no longer. */
        const val DEFAULT_HANGOVER_MS = 500L

        /** The window the brief allows for the hangover. */
        const val MIN_HANGOVER_MS = 400L
        const val MAX_HANGOVER_MS = 600L

        /** The RMS of a little-endian PCM16 buffer; the trailing odd byte, if any, is ignored. */
        fun rmsOf(pcm16: ByteArray): Double {
            val samples = pcm16.size / 2
            if (samples == 0) return 0.0
            var sum = 0.0
            for (index in 0 until samples) {
                val low = pcm16[index * 2].toInt() and 0xFF
                val high = pcm16[index * 2 + 1].toInt()
                val value = (high shl 8) or low
                sum += value.toDouble() * value.toDouble()
            }
            return sqrt(sum / samples)
        }

        /** The largest absolute sample, which is what a single click shows up in. */
        fun peakOf(pcm16: ByteArray): Int {
            var peak = 0
            val samples = pcm16.size / 2
            for (index in 0 until samples) {
                val low = pcm16[index * 2].toInt() and 0xFF
                val high = pcm16[index * 2 + 1].toInt()
                val value = (high shl 8) or low
                val magnitude = abs(value)
                if (magnitude > peak) peak = magnitude
            }
            return peak
        }
    }

    /** True while the gate lets audio through: a speech frame or the hangover after one. */
    @Volatile
    var isOpen: Boolean = false
        private set

    /** Elapsed realtime of the last frame that carried speech; 0 before the first one. */
    @Volatile
    var lastSpeechAtMillis: Long = 0L
        private set

    /** The last frame's RMS, for the log a crash report carries. */
    @Volatile
    var lastRms: Double = 0.0
        private set

    /**
     * The bytes to forward for one frame: [pcm16] itself while the gate is open, otherwise a buffer
     * of the same length filled with zeros. [nowMillis] is elapsed realtime, so the hangover is
     * counted on the same clock as the rest of the capture loop.
     */
    fun filter(pcm16: ByteArray, nowMillis: Long): ByteArray {
        if (pcm16.isEmpty()) return pcm16
        val rms = rmsOf(pcm16)
        lastRms = rms
        if (rms >= thresholdRms) {
            isOpen = true
            lastSpeechAtMillis = nowMillis
            return pcm16
        }
        // isOpen is only ever set by a speech frame, so this is also the "has speech been heard"
        // test: a speech frame at elapsed time 0 is as valid as one at any other moment.
        val hangoverRunning = isOpen && nowMillis - lastSpeechAtMillis <= hangoverMillis
        if (hangoverRunning) return pcm16
        isOpen = false
        return ByteArray(pcm16.size)
    }

    /** Starts a new capture with a closed gate and no hangover. */
    fun reset() {
        isOpen = false
        lastSpeechAtMillis = 0L
        lastRms = 0.0
    }
}
