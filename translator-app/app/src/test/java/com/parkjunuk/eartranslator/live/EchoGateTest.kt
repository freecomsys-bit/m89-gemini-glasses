package com.parkjunuk.eartranslator.live

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gate that broke the 1.0.0 feedback loop: the microphone must stay closed to the server while
 * a translation plays and just after it, and the tail must be long on the phone speaker and short
 * on an earbud.
 */
class EchoGateTest {

    @Test
    fun theMicrophoneIsGatedWhileChunksAreStillQueued() {
        assertTrue(EchoGate.shouldMute(nowMillis = 10_000, lastPlaybackEndMillis = 0, pendingChunks = 3, tailMillis = 450))
    }

    @Test
    fun theGateStaysClosedThroughTheTailAfterTheLastWrite() {
        val end = 10_000L
        assertTrue(EchoGate.shouldMute(end + 0, end, 0, 450))
        assertTrue(EchoGate.shouldMute(end + 449, end, 0, 450))
    }

    @Test
    fun theGateOpensOnceTheTailHasPassed() {
        val end = 10_000L
        assertFalse(EchoGate.shouldMute(end + 450, end, 0, 450))
        assertFalse(EchoGate.shouldMute(end + 2_000, end, 0, 450))
    }

    @Test
    fun beforeAnythingPlayedTheMicrophonePassesThrough() {
        assertFalse(EchoGate.shouldMute(nowMillis = 5_000, lastPlaybackEndMillis = 0, pendingChunks = 0, tailMillis = 450))
    }

    @Test
    fun theSpeakerTailIsLongerThanTheEarbudTail() {
        assertTrue(EchoGate.SPEAKER_TAIL_MS >= 450L)
        assertTrue(EchoGate.SPEAKER_TAIL_MS > EchoGate.HEADSET_TAIL_MS)
        // An earbud still gets a short tail: a little of the translation leaks through the seal.
        assertTrue(EchoGate.HEADSET_TAIL_MS > 0L)
    }
}
