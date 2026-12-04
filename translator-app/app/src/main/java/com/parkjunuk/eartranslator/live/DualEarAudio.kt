package com.parkjunuk.eartranslator.live

/**
 * Turns the model's mono PCM16 into the interleaved stereo the earbuds are opened with, so one
 * sentence can be heard on one side only.
 *
 * Bluetooth earbuds are two independent speakers; `CHANNEL_OUT_STEREO` with the sample in the left
 * slot and silence in the right one is what puts a line in the left earbud and nothing in the right
 * one. Pure byte arithmetic, no Android types: the interleaving is unit-tested on the JVM.
 */
object StereoPcm {
    /** Bytes one interleaved stereo frame takes: two 16-bit samples for every mono sample. */
    fun stereoSize(mono: ByteArray): Int = (mono.size / 2) * 4

    /**
     * One 24 kHz mono PCM16 chunk → interleaved `L, R, L, R …`.
     *
     * [EarChannel.LEFT] keeps the sample on the left and writes silence on the right,
     * [EarChannel.RIGHT] the other way round, and [EarChannel.BOTH] copies it to both sides. A
     * trailing odd byte cannot be a sample and is dropped.
     */
    fun interleave(mono: ByteArray, channel: EarChannel): ByteArray {
        val frames = mono.size / 2
        val out = ByteArray(frames * 4)
        for (frame in 0 until frames) {
            val low = mono[frame * 2]
            val high = mono[frame * 2 + 1]
            val at = frame * 4
            if (channel != EarChannel.RIGHT) {
                out[at] = low
                out[at + 1] = high
            }
            if (channel != EarChannel.LEFT) {
                out[at + 2] = low
                out[at + 3] = high
            }
        }
        return out
    }
}

/**
 * Holds the first audio of one translated line for a moment, until its transcript says which ear
 * the line belongs to.
 *
 * The model streams speech and its transcript at the same time, and the audio can arrive a few
 * chunks earlier than the first transcript fragment. Playing it straight away would put the first
 * syllable of a Japanese sentence into the Korean speaker's ear, and the rest into the right one;
 * 1.0.4 therefore keeps the opening chunks here for at most [holdMillis] and then writes them, in
 * one go, into the ear the router chose.
 *
 * The hold is bounded: if the transcript never makes the language clear (or the model speaks
 * before any transcript arrives at all), [flush] and the timeout release the audio with
 * [fallback] instead of leaving it unplayed.
 */
class DualEarPlayback(
    private val holdMillis: Long = HOLD_MILLIS,
    private val fallback: () -> EarChannel,
) {
    companion object {
        /** Long enough for the first transcript fragment, short enough to be inaudible as a delay. */
        const val HOLD_MILLIS = 350L
    }

    data class Frame(val pcm: ByteArray, val channel: EarChannel)

    private val held = ArrayList<ByteArray>()
    private var heldSince = 0L
    private var resolved: EarChannel? = null

    /** True while audio is waiting for its ear and has not timed out yet. */
    @get:Synchronized
    val holding: Boolean get() = held.isNotEmpty()

    /** One chunk of model audio: played at once when the ear is known, held while it is not. */
    @Synchronized
    fun onAudio(pcm: ByteArray, nowMillis: Long): List<Frame> {
        resolved?.let { channel -> return listOf(Frame(pcm, channel)) }
        if (held.isEmpty()) heldSince = nowMillis
        held.add(pcm)
        return if (nowMillis - heldSince >= holdMillis) release(fallback()) else emptyList()
    }

    /**
     * A transcript fragment for the line being spoken. [EarChannel.BOTH] means "not decided" (the
     * two languages share a script), so the line keeps waiting — but only for the rest of its hold
     * window, never for the whole sentence.
     */
    @Synchronized
    fun onTranscript(channel: EarChannel, nowMillis: Long): List<Frame> {
        if (channel == EarChannel.BOTH) {
            return if (held.isNotEmpty() && nowMillis - heldSince >= holdMillis) {
                release(fallback())
            } else {
                emptyList()
            }
        }
        resolved = channel
        return release(channel)
    }

    /** The line is over: whatever is still held is played now, in the best ear known. */
    @Synchronized
    fun flush(nowMillis: Long): List<Frame> {
        if (held.isEmpty()) return emptyList()
        return release(resolved ?: fallback())
    }

    /** The speaker interrupted or the session restarted: the held audio is no longer wanted. */
    @Synchronized
    fun reset() {
        held.clear()
        resolved = null
        heldSince = 0L
    }

    /**
     * Hands over everything held so far as one buffer: a single write is what makes the opening of
     * the sentence come out of the right ear with no seam.
     */
    private fun release(channel: EarChannel): List<Frame> {
        if (held.isEmpty()) return emptyList()
        val merged = ByteArray(held.sumOf { it.size })
        var at = 0
        for (chunk in held) {
            chunk.copyInto(merged, at)
            at += chunk.size
        }
        held.clear()
        resolved = channel
        return listOf(Frame(merged, channel))
    }
}
