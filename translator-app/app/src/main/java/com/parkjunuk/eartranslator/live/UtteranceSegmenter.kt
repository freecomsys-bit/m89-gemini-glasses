package com.parkjunuk.eartranslator.live

import java.io.ByteArrayOutputStream

/**
 * 1.0.23: cuts the continuous microphone stream into single utterances, for the 🧱 3단 mode.
 *
 * The live session let the model decide where a sentence began and ended. This mode cannot: the
 * whole sentence WAV has to be handed to one REST request, so the app has to say "this is one
 * thing that was said" itself.
 *
 * The rule is level only — the expensive part (the room's own noise floor, the quiet-speaker lift,
 * the pre-roll) has already been done by the microphone gate in [InterpreterAudioIo] before a frame
 * reaches here. What is left is:
 *
 * - a frame at or above [thresholdRms] is speech, and starts an utterance when none is open;
 * - the utterance closes after [endSilenceMs] of continuous silence, which is the pause between two
 *   sentences (0.6–0.8 s, shorter than a person changing their mind, longer than a comma);
 * - nothing shorter than [minSpeechMs] of speech is ever sent — a cough, a cup, a chair, a door;
 * - a monologue longer than [maxUtteranceMs] is cut and the rest becomes the next utterance, because
 *   one request per 15 s keeps the wait bounded.
 *
 * Every measurement is taken from the audio itself (samples at [sampleRate]), not from wall-clock
 * time: the gate can hand over a pre-roll burst of four frames at once, and a clock would then
 * mistake 400 ms of speech for an instant of it.
 *
 * Pure Kotlin and Android-free, so the whole rule is pinned by a JVM test ([UtteranceSegmenterTest]).
 */
class UtteranceSegmenter(
    private val sampleRate: Int = 16_000,
    /** Silence after the last speech frame that closes an utterance. The brief allows 600–800 ms. */
    private val endSilenceMs: Int = DEFAULT_END_SILENCE_MS,
    /** One request per this much speech at most; the remainder continues as the next utterance. */
    private val maxUtteranceMs: Int = DEFAULT_MAX_UTTERANCE_MS,
    /** Speech shorter than this is not a sentence and is dropped. */
    private val minSpeechMs: Int = DEFAULT_MIN_SPEECH_MS,
    /** Kept in front of the first speech frame so the opening consonant is never clipped. */
    private val prerollMs: Int = DEFAULT_PREROLL_MS,
    /** The same level the 1.0.12 microphone gate calls speech. */
    private val thresholdRms: Double = AudioNoiseGate.DEFAULT_THRESHOLD_RMS,
) {
    companion object {
        const val DEFAULT_END_SILENCE_MS = 700
        const val DEFAULT_MAX_UTTERANCE_MS = 15_000
        const val DEFAULT_MIN_SPEECH_MS = 300
        const val DEFAULT_PREROLL_MS = 300

        /** What one finished utterance is: 16 kHz mono PCM16 and how much of it was speech. */
        data class Utterance(
            val pcm: ByteArray,
            val speechMs: Int,
            val totalMs: Int,
        ) {
            // A ByteArray field makes the generated equals a reference comparison; the tests and the
            // log read the sizes, so compare those.
            override fun equals(other: Any?): Boolean =
                other is Utterance && other.pcm.contentEquals(pcm) && other.speechMs == speechMs

            override fun hashCode(): Int = pcm.contentHashCode() * 31 + speechMs
        }
    }

    private val bytesPerMs: Int = (sampleRate * 2) / 1_000
    private val endSilenceBytes: Int = endSilenceMs * bytesPerMs
    private val maxBytes: Int = maxUtteranceMs * bytesPerMs
    private val minSpeechBytes: Int = minSpeechMs * bytesPerMs
    private val prerollBytes: Int = prerollMs * bytesPerMs

    /** The last [prerollBytes] of audio, kept while no utterance is open. */
    private val preroll = ByteArray(prerollBytes.coerceAtLeast(1))
    private var prerollLength = 0

    private val current = ByteArrayOutputStream(maxBytes)
    private var speaking = false
    private var speechBytes = 0
    private var silenceBytes = 0

    /** True between the first speech frame of an utterance and the moment it closes. */
    val isSpeaking: Boolean get() = speaking

    /** How much speech the open utterance holds so far, for the log. */
    val openSpeechMs: Int get() = speechBytes / bytesPerMs

    /**
     * Feeds one microphone frame. Returns the utterance that just finished, or null.
     *
     * Frames are expected in order and contiguous (the capture loop hands them over that way); a
     * gap in the stream simply reads as silence here.
     */
    fun accept(chunk: ByteArray): Utterance? {
        if (chunk.isEmpty()) return null
        val voiced = AudioNoiseGate.rmsOf(chunk) >= thresholdRms
        if (!speaking) {
            if (!voiced) {
                rememberPreroll(chunk)
                return null
            }
            speaking = true
            speechBytes = 0
            silenceBytes = 0
            current.reset()
            if (prerollLength > 0) current.write(preroll, 0, prerollLength)
            prerollLength = 0
        }
        if (voiced) {
            speechBytes += chunk.size
            silenceBytes = 0
        } else {
            silenceBytes += chunk.size
        }
        current.write(chunk)
        return finishIfDone()
    }

    /**
     * The capture stopped or the conversation was paused: whatever is open is handed over if it is
     * long enough to be a sentence.
     */
    fun flush(): Utterance? {
        if (!speaking) {
            prerollLength = 0
            return null
        }
        val finished = emit(trimTrailingSilence = false)
        reset()
        return finished
    }

    fun reset() {
        speaking = false
        speechBytes = 0
        silenceBytes = 0
        prerollLength = 0
        current.reset()
    }

    private fun finishIfDone(): Utterance? {
        if (!speaking) return null
        if (silenceBytes >= endSilenceBytes) {
            val finished = emit(trimTrailingSilence = true)
            reset()
            return finished
        }
        if (current.size() >= maxBytes) {
            // Cut at the limit: the rest of this frame becomes the head of the next utterance, so a
            // fast speaker loses no word at the 15 s boundary.
            val pcm = current.toByteArray()
            val tail = pcm.copyOfRange(maxBytes, pcm.size)
            val finished = emit(trimTrailingSilence = false)
            reset()
            if (tail.isNotEmpty()) {
                speaking = true
                speechBytes = tail.size
                silenceBytes = 0
                current.write(tail)
            }
            return finished
        }
        return null
    }

    private fun emit(trimTrailingSilence: Boolean): Utterance? {
        if (speechBytes < minSpeechBytes) return null
        val pcm = current.toByteArray()
        val trimmed = if (trimTrailingSilence && silenceBytes > 0 && pcm.size > silenceBytes) {
            pcm.copyOfRange(0, pcm.size - silenceBytes)
        } else {
            pcm
        }
        if (trimmed.isEmpty()) return null
        return Utterance(trimmed, speechBytes / bytesPerMs, trimmed.size / bytesPerMs)
    }

    private fun rememberPreroll(chunk: ByteArray) {
        if (prerollBytes <= 0) return
        if (chunk.size >= prerollBytes) {
            System.arraycopy(chunk, chunk.size - prerollBytes, preroll, 0, prerollBytes)
            prerollLength = prerollBytes
            return
        }
        val keep = minOf(prerollLength, prerollBytes - chunk.size)
        if (prerollLength > keep) {
            System.arraycopy(preroll, prerollLength - keep, preroll, 0, keep)
            prerollLength = keep
        }
        System.arraycopy(chunk, 0, preroll, prerollLength, chunk.size)
        prerollLength += chunk.size
    }
}
