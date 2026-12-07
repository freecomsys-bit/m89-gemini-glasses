package com.parkjunuk.eartranslator.live

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 1.0.17: a quiet voice must still be translated.
 *
 * 1.0.12 closed the microphone with a **fixed** level (`AudioNoiseGate`, 250 RMS ≈ −42 dBFS) and a
 * 500 ms hangover. That works in a room where the partner speaks at a normal volume and fails in
 * the two situations a trip actually produces: a shop assistant answering softly across a counter,
 * and one of the two people in 👥 동시대화통역 speaking much more quietly than the other. Their
 * whole sentence sits under 250 and left the phone as digital silence, which is why the app
 * "작은 소리의 번역 기능을 제대로 하지를 못하는 것 같아요".
 *
 * What replaces it, when `🔉 작은 목소리도 잡기` is on:
 *  - [SmallVoiceGate]: the threshold follows the room. The 15th percentile of the last 4 s of frame
 *    energy is taken as the noise floor, the gate opens at `max(80, floor × 2.5)` and closes at
 *    `max(55, floor × 1.6)` — the gap is the hysteresis that keeps a sentence from breaking at every
 *    soft syllable. A room that never falls quiet (traffic, a food court) lifts the floor after five
 *    seconds of uninterrupted sound, so the gate does not sit open on noise all day.
 *  - Its **pre-roll**: the 400 ms before the gate opens are kept and sent with the first speech
 *    frame, so the first syllable ("스…", "え…") is not cut off. The hangover is 800 ms, longer than
 *    a Japanese sentence's quiet tail.
 *  - [VoiceLeveler]: soft speech is lifted toward a target loudness (up to +18 dB) with a limiter,
 *    so the far end hears it at a normal level. Digital silence is never gained up.
 *  - [EarLevelers]: in the dual-ear mode each ear's translation gets its own leveler, so the quiet
 *    speaker's line is as loud as the other's without one side's settings touching the other's.
 *
 * Everything here is plain Kotlin over PCM16 bytes, so each rule is unit-tested on the JVM
 * ([SmallVoiceTest]) without a microphone — and the 1.0.12 rule it must not break, "quiet room
 * stays quiet, so no invented sentences", is one of the tests.
 */
object VoiceLevel {
    /** RMS of a little-endian PCM16 buffer, on the 0..32767 scale; a trailing odd byte is ignored. */
    fun rmsOf(pcm16: ByteArray): Double {
        val samples = pcm16.size / 2
        if (samples == 0) return 0.0
        var sum = 0.0
        for (index in 0 until samples) {
            val value = sampleAt(pcm16, index)
            sum += value.toDouble() * value.toDouble()
        }
        return sqrt(sum / samples)
    }

    fun peakOf(pcm16: ByteArray): Int {
        var peak = 0
        for (index in 0 until pcm16.size / 2) {
            val magnitude = abs(sampleAt(pcm16, index))
            if (magnitude > peak) peak = magnitude
        }
        return peak
    }

    /** The [fraction] quantile (0..1) of [values], or 0 when there are none. */
    fun percentile(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val at = ((sorted.size - 1) * fraction.coerceIn(0.0, 1.0)).roundToInt()
        return sorted[at]
    }

    fun isSilent(pcm16: ByteArray): Boolean {
        for (byte in pcm16) if (byte.toInt() != 0) return false
        return true
    }

    private fun sampleAt(pcm16: ByteArray, index: Int): Int {
        val low = pcm16[index * 2].toInt() and 0xFF
        val high = pcm16[index * 2 + 1].toInt()
        return (high shl 8) or low
    }
}

/**
 * The adaptive microphone gate. [filter] answers with the chunks that should leave the phone for
 * one captured frame: the pre-roll plus the frame when speech starts, the frame itself while it
 * continues, and digital silence once the utterance is over.
 */
class SmallVoiceGate(
    /** The gate never opens below this, whatever the room looks like (a silent room). */
    private val minOpenRms: Double = 80.0,
    /** …and never closes below this, so the hysteresis holds in a silent room too. */
    private val minCloseRms: Double = 55.0,
    /** The floor estimate is capped here: a loud room must not make the app deaf. */
    private val maxFloorRms: Double = 300.0,
    private val openRatio: Double = 2.5,
    private val closeRatio: Double = 1.6,
    /** 800 ms: longer than a soft syllable's tail, short enough to end a turn promptly. */
    private val hangoverMs: Long = 800L,
    private val windowMs: Long = 4_000L,
    /** Sound that never pauses for this long is treated as the room, not as speech. */
    private val longOpenMs: Long = 5_000L,
    /** How much audio before the first speech frame is sent along with it. */
    private val preRollMs: Long = 400L,
    private val floorPercentile: Double = 0.15,
) {
    companion object {
        const val MIN_FLOOR_RMS = 15.0
    }

    private val history = ArrayDeque<Pair<Long, Double>>()
    private val preRoll = ArrayDeque<Pair<Long, ByteArray>>()
    private var floorRms = 50.0
    private var openSinceMillis = 0L

    @Volatile
    var isOpen: Boolean = false
        private set

    @Volatile
    var lastSpeechAtMillis: Long = 0L
        private set

    @Volatile
    var lastRms: Double = 0.0
        private set

    /** The floor the last frame was judged against, for the log and the tests. */
    val noiseFloorRms: Double get() = floorRms

    /** The level this frame had to reach to open the gate. */
    val openThresholdRms: Double get() = max(minOpenRms, floorRms * openRatio)

    /** The level below which the gate closes again (after the hangover). */
    val closeThresholdRms: Double get() = max(minCloseRms, floorRms * closeRatio)

    fun filter(pcm16: ByteArray, nowMillis: Long): List<ByteArray> {
        if (pcm16.isEmpty()) return listOf(pcm16)
        val rms = VoiceLevel.rmsOf(pcm16)
        lastRms = rms
        history.addLast(nowMillis to rms)
        while (history.isNotEmpty() && nowMillis - history.first().first > windowMs) {
            history.removeFirst()
        }

        val openThreshold = openThresholdRms
        val closeThreshold = closeThresholdRms
        updateFloor(nowMillis)

        if (rms >= openThreshold) {
            val wasClosed = !isOpen
            isOpen = true
            lastSpeechAtMillis = nowMillis
            if (wasClosed) {
                openSinceMillis = nowMillis
                val opening = preRoll.map { it.second }.toMutableList()
                preRoll.clear()
                opening.add(pcm16)
                return opening
            }
            return listOf(pcm16)
        }

        if (isOpen && nowMillis - lastSpeechAtMillis <= hangoverMs) {
            // The quiet end of a sentence: still its words, still sent.
            return listOf(pcm16)
        }

        isOpen = false
        rememberForPreRoll(nowMillis, pcm16)
        return listOf(ByteArray(pcm16.size))
    }

    /**
     * The floor follows the quiet end of the last window. It drops quickly when the room gets
     * quieter, rises slowly (a long sentence must not lift it), and after [longOpenMs] of
     * uninterrupted sound it is lifted to the quietest frame of the window — the only evidence
     * available that the "speech" was a fan or a street.
     */
    private fun updateFloor(nowMillis: Long) {
        val values = history.map { it.second }
        val low = VoiceLevel.percentile(values, floorPercentile)
        floorRms = when {
            low <= floorRms -> floorRms * 0.5 + low * 0.5
            !isOpen -> floorRms * 0.85 + low * 0.15
            else -> floorRms
        }.coerceIn(SmallVoiceGate.MIN_FLOOR_RMS, maxFloorRms)

        if (isOpen && nowMillis - openSinceMillis >= longOpenMs) {
            val quietest = values.minOrNull() ?: return
            floorRms = max(floorRms, min(quietest, low) * 0.6)
                .coerceIn(SmallVoiceGate.MIN_FLOOR_RMS, maxFloorRms)
            openSinceMillis = nowMillis
        }
    }

    private fun rememberForPreRoll(nowMillis: Long, pcm16: ByteArray) {
        preRoll.addLast(nowMillis to pcm16)
        while (preRoll.isNotEmpty() && nowMillis - preRoll.first().first > preRollMs) {
            preRoll.removeFirst()
        }
    }

    fun reset() {
        history.clear()
        preRoll.clear()
        floorRms = 50.0
        isOpen = false
        lastSpeechAtMillis = 0L
        lastRms = 0.0
        openSinceMillis = 0L
    }
}

/**
 * Lifts a quiet frame toward [targetRms] and never past [maxGainDb], with a limiter so a loud
 * syllable cannot wrap around into noise. Silence is returned untouched: amplifying nothing is
 * still nothing, and the noise gate's digital silence must stay digital.
 */
class VoiceLeveler(
    private val targetRms: Double = 2_500.0,
    private val maxGainDb: Double = 18.0,
    private val limiterPeak: Int = 32_000,
    private val smoothing: Double = 0.35,
) {
    private var gain = 1.0

    /** The gain the last frame left with, in dB, for the log and the tests. */
    @Volatile
    var gainDb: Double = 0.0
        private set

    /** The largest gain allowed: +18 dB is about eight times the amplitude. */
    val maxGain: Double get() = 10.0.pow(maxGainDb / 20.0)

    fun process(pcm16: ByteArray): ByteArray {
        if (VoiceLevel.isSilent(pcm16)) {
            gainDb = 0.0
            return pcm16
        }
        val rms = VoiceLevel.rmsOf(pcm16)
        if (rms <= 0.0) return pcm16
        val wanted = (targetRms / rms).coerceIn(1.0, maxGain)
        // Attack downward at once, release upward smoothly: a sudden loud syllable must never be
        // carried into the limiter by the gain the quiet sentence before it needed.
        gain = if (wanted < gain) wanted else gain + (wanted - gain) * smoothing
        gain = gain.coerceIn(1.0, maxGain)
        gainDb = 20.0 * kotlin.math.log10(gain)
        val samples = pcm16.size / 2
        val out = ByteArray(samples * 2)
        for (index in 0 until samples) {
            val value = (
                ((pcm16[index * 2].toInt() and 0xFF) or (pcm16[index * 2 + 1].toInt() shl 8))
                )
            val lifted = (value * gain).roundToInt().coerceIn(-limiterPeak, limiterPeak)
            out[index * 2] = (lifted and 0xFF).toByte()
            out[index * 2 + 1] = ((lifted shr 8) and 0xFF).toByte()
        }
        return out
    }

    fun reset() {
        gain = 1.0
        gainDb = 0.0
    }
}

/**
 * One leveler per ear for 👥 동시대화통역: the two people can speak at very different volumes, and
 * each ear's translation is lifted on its own. Separate state is the point — the quiet speaker's
 * boost must not ride on the loud speaker's gain — and it is what [SmallVoiceTest] checks.
 */
class EarLevelers(
    targetRms: Double = 4_000.0,
    maxGainDb: Double = 6.0,
) {
    private val left = VoiceLeveler(targetRms, maxGainDb)
    private val right = VoiceLeveler(targetRms, maxGainDb)
    private val both = VoiceLeveler(targetRms, maxGainDb)

    fun process(pcm16: ByteArray, channel: EarChannel): ByteArray = when (channel) {
        EarChannel.LEFT -> left.process(pcm16)
        EarChannel.RIGHT -> right.process(pcm16)
        EarChannel.BOTH -> both.process(pcm16)
    }

    fun gainDb(channel: EarChannel): Double = when (channel) {
        EarChannel.LEFT -> left.gainDb
        EarChannel.RIGHT -> right.gainDb
        EarChannel.BOTH -> both.gainDb
    }

    fun reset() {
        left.reset()
        right.reset()
        both.reset()
    }
}
