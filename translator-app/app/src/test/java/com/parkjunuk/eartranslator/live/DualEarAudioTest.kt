package com.parkjunuk.eartranslator.live

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The stereo half of 👥 동시대화통역: one ear per person.
 *
 * [StereoPcm] is the byte layout Android's `CHANNEL_OUT_STEREO` needs, and [DualEarPlayback] is the
 * short hold that keeps the first syllable of a line out of the wrong ear while the transcript
 * decides which ear it belongs to.
 */
class DualEarAudioTest {

    // ── interleaving ─────────────────────────────────────────────────────────

    @Test
    fun leftOnlyKeepsTheSampleOnTheLeftAndSilenceOnTheRight() {
        val mono = byteArrayOf(0x01, 0x02)
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x00, 0x00), StereoPcm.interleave(mono, EarChannel.LEFT))
    }

    @Test
    fun rightOnlyKeepsTheSampleOnTheRightAndSilenceOnTheLeft() {
        val mono = byteArrayOf(0x01, 0x02)
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x01, 0x02), StereoPcm.interleave(mono, EarChannel.RIGHT))
    }

    @Test
    fun bothEarsGetTheSameSampleTheInterpreterAlwaysHad() {
        val mono = byteArrayOf(0x01, 0x02)
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x01, 0x02), StereoPcm.interleave(mono, EarChannel.BOTH))
    }

    @Test
    fun framesAreInterleavedOneAfterAnother() {
        // Three samples: L, R, L, R, L, R in that order.
        val mono = byteArrayOf(0x11, 0x11, 0x22, 0x22, 0x33, 0x33)
        assertArrayEquals(
            byteArrayOf(
                0x11, 0x11, 0x00, 0x00,
                0x22, 0x22, 0x00, 0x00,
                0x33, 0x33, 0x00, 0x00,
            ),
            StereoPcm.interleave(mono, EarChannel.LEFT),
        )
    }

    @Test
    fun theStereoBufferIsTwiceTheMonoLength() {
        val mono = ByteArray(480) // 240 samples: 10 ms at 24 kHz
        assertEquals(960, StereoPcm.stereoSize(mono))
        assertEquals(960, StereoPcm.interleave(mono, EarChannel.RIGHT).size)
    }

    @Test
    fun aTrailingByteThatCannotBeASampleIsDroppedInsteadOfBreakingTheLayout() {
        val mono = byteArrayOf(0x01, 0x02, 0x03)
        val stereo = StereoPcm.interleave(mono, EarChannel.LEFT)
        assertEquals(4, stereo.size)
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x00, 0x00), stereo)
    }

    // ── the hold before the ear is known ─────────────────────────────────────

    private fun playback(fallback: EarChannel = EarChannel.BOTH) =
        DualEarPlayback(holdMillis = 350L, fallback = { fallback })

    @Test
    fun theOpeningOfALineIsHeldUntilTheTranscriptNamesItsEar() {
        val gate = playback()
        assertTrue(gate.onAudio(byteArrayOf(1, 2), 0).isEmpty())
        assertTrue(gate.onAudio(byteArrayOf(3, 4), 100).isEmpty())
        assertTrue(gate.holding)

        // The first transcript fragment settles it: everything held goes out at once, on one side.
        val frames = gate.onTranscript(EarChannel.RIGHT, 120)
        assertEquals(1, frames.size)
        assertEquals(EarChannel.RIGHT, frames[0].channel)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), frames[0].pcm)
        assertFalse(gate.holding)
    }

    @Test
    fun onceTheEarIsKnownLaterChunksPlayStraightAway() {
        val gate = playback()
        gate.onTranscript(EarChannel.LEFT, 0)
        val frames = gate.onAudio(byteArrayOf(5, 6), 10)
        assertEquals(1, frames.size)
        assertEquals(EarChannel.LEFT, frames[0].channel)
        assertArrayEquals(byteArrayOf(5, 6), frames[0].pcm)
    }

    @Test
    fun aLineWhoseLanguageNeverShowsIsReleasedByTheTimeoutInsteadOfStayingSilent() {
        val gate = playback(fallback = EarChannel.LEFT)
        assertTrue(gate.onAudio(byteArrayOf(1, 2), 0).isEmpty())
        val frames = gate.onAudio(byteArrayOf(3, 4), 350)
        assertEquals(1, frames.size)
        assertEquals(EarChannel.LEFT, frames[0].channel)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), frames[0].pcm)
        // The timeout decides for the rest of the line too: no second 350 ms wait per chunk.
        assertEquals(EarChannel.LEFT, gate.onAudio(byteArrayOf(7, 8), 360)[0].channel)
    }

    @Test
    fun anUndecidedTranscriptKeepsHoldingOnlyForTheRestOfTheHoldWindow() {
        val gate = playback(fallback = EarChannel.RIGHT)
        gate.onAudio(byteArrayOf(1, 2), 0)
        // "Both" means the text could not tell the two sides apart: still nothing released…
        assertTrue(gate.onTranscript(EarChannel.BOTH, 100).isEmpty())
        assertTrue(gate.holding)
        // …but the window is not extended, so the next fragment or the clock releases it.
        val frames = gate.onTranscript(EarChannel.BOTH, 400)
        assertEquals(1, frames.size)
        assertEquals(EarChannel.RIGHT, frames[0].channel)
    }

    @Test
    fun theEndOfATurnPlaysWhateverIsStillHeld() {
        val gate = playback(fallback = EarChannel.LEFT)
        gate.onAudio(byteArrayOf(9, 9), 0)
        val frames = gate.flush(500)
        assertEquals(1, frames.size)
        assertEquals(EarChannel.LEFT, frames[0].channel)
        assertArrayEquals(byteArrayOf(9, 9), frames[0].pcm)
        assertTrue(gate.flush(600).isEmpty())
    }

    @Test
    fun theNextLineStartsWithoutThePreviousLinesEar() {
        val gate = playback()
        gate.onTranscript(EarChannel.LEFT, 0)
        gate.onAudio(byteArrayOf(1, 2), 10)
        gate.reset()
        // Somebody else is talking now: the new line has to be decided again.
        assertTrue(gate.onAudio(byteArrayOf(3, 4), 20).isEmpty())
        assertEquals(EarChannel.RIGHT, gate.onTranscript(EarChannel.RIGHT, 30)[0].channel)
    }
}
