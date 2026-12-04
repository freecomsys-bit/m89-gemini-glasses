package com.parkjunuk.eartranslator.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gate that keeps room noise out of the live session, and the hangover that keeps a sentence's
 * quiet ending in it. Every case is a 100 ms frame of 16 kHz mono PCM16, the size the capture loop
 * really sends.
 */
class AudioNoiseGateTest {

    /** 100 ms at 16 kHz: 1,600 samples, 3,200 bytes — one frame of the capture loop. */
    private val frameSamples = 1_600

    /** A frame whose RMS is exactly [amplitude] (a square wave alternates ±amplitude). */
    private fun frame(amplitude: Int, samples: Int = frameSamples): ByteArray {
        val bytes = ByteArray(samples * 2)
        for (index in 0 until samples) {
            val value = if (index % 2 == 0) amplitude else -amplitude
            bytes[index * 2] = (value and 0xFF).toByte()
            bytes[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    @Test
    fun roomToneIsReplacedByDigitalSilenceOfTheSameLength() {
        val gate = AudioNoiseGate()
        val roomTone = frame(80)
        val forwarded = gate.filter(roomTone, nowMillis = 1_000L)

        assertEquals(roomTone.size, forwarded.size)
        assertTrue("every byte must be zero", forwarded.all { it == 0.toByte() })
        assertNotEquals("it must not be the noisy frame itself", roomTone, forwarded)
        assertFalse(gate.isOpen)
    }

    @Test
    fun speechIsForwardedUntouchedAndOpensTheGate() {
        val gate = AudioNoiseGate()
        val speech = frame(1_200)

        val forwarded = gate.filter(speech, nowMillis = 1_000L)

        assertSame("a speech frame must go out as it was captured", speech, forwarded)
        assertTrue(gate.isOpen)
        assertEquals(1_000L, gate.lastSpeechAtMillis)
    }

    @Test
    fun theHangoverKeepsTheQuietEndingOfASentence() {
        val gate = AudioNoiseGate()
        gate.filter(frame(1_200), nowMillis = 0L)

        // 500 ms of quiet right after the sentence: "...입니다" is quieter than the rest.
        var now = 100L
        while (now <= AudioNoiseGate.DEFAULT_HANGOVER_MS) {
            val quiet = frame(60)
            assertSame("the hangover must still be open at ${now}ms", quiet, gate.filter(quiet, now))
            now += 100L
        }
    }

    @Test
    fun afterTheHangoverTheRoomIsSilencedAgain() {
        val gate = AudioNoiseGate()
        gate.filter(frame(1_200), nowMillis = 0L)

        val quiet = frame(60)
        gate.filter(quiet, nowMillis = AudioNoiseGate.DEFAULT_HANGOVER_MS)

        val late = frame(60)
        val forwarded = gate.filter(late, nowMillis = AudioNoiseGate.DEFAULT_HANGOVER_MS + 1L)
        assertTrue(forwarded.all { it == 0.toByte() })
        assertFalse(gate.isOpen)
    }

    @Test
    fun theHangoverCountsFromTheLastSpeechFrameNotTheFirstOne() {
        val gate = AudioNoiseGate()
        gate.filter(frame(1_200), nowMillis = 0L)
        gate.filter(frame(1_200), nowMillis = 400L)

        val quiet = frame(60)
        // 800 ms after the first frame, but only 400 ms after the last speech: still open.
        assertSame(quiet, gate.filter(quiet, nowMillis = 800L))

        val later = frame(60)
        // 950 ms: 550 ms after the last speech frame, so the hangover is over.
        assertTrue(gate.filter(later, nowMillis = 950L).all { it == 0.toByte() })
    }

    @Test
    fun aNewUtteranceOpensAClosedGateOnItsFirstFrame() {
        val gate = AudioNoiseGate()
        gate.filter(frame(60), nowMillis = 0L)
        assertFalse(gate.isOpen)

        val speech = frame(900)
        // No attack delay: the frame that carries the first word is the frame that is forwarded.
        assertSame(speech, gate.filter(speech, nowMillis = 100L))
        assertTrue(gate.isOpen)
        assertEquals(100L, gate.lastSpeechAtMillis)
    }

    @Test
    fun aFrameBelowTheThresholdNeverOpensTheGateEvenWhenItIsLoudForRoomTone() {
        val gate = AudioNoiseGate()
        val belowThreshold = frame((AudioNoiseGate.DEFAULT_THRESHOLD_RMS - 1).toInt())
        assertTrue(gate.filter(belowThreshold, nowMillis = 0L).all { it == 0.toByte() })
        assertFalse(gate.isOpen)
    }

    @Test
    fun theThresholdSitsBetweenRoomToneAndQuietSpeech() {
        val threshold = AudioNoiseGate.DEFAULT_THRESHOLD_RMS
        // A fan, a fridge, distant traffic.
        assertTrue(AudioNoiseGate.rmsOf(frame(120)) < threshold)
        // A partner speaking across a table, quieter than a phone call but still words.
        assertTrue(AudioNoiseGate.rmsOf(frame(400)) >= threshold)
        // Ordinary speech close to the microphone.
        assertTrue(AudioNoiseGate.rmsOf(frame(2_000)) >= threshold)
    }

    @Test
    fun theDefaultHangoverIsInsideTheWindowTheBriefAsksFor() {
        assertTrue(AudioNoiseGate.DEFAULT_HANGOVER_MS >= AudioNoiseGate.MIN_HANGOVER_MS)
        assertTrue(AudioNoiseGate.DEFAULT_HANGOVER_MS <= AudioNoiseGate.MAX_HANGOVER_MS)
    }

    @Test
    fun theRmsOfDigitalSilenceIsZeroAndOfASquareWaveIsItsAmplitude() {
        assertEquals(0.0, AudioNoiseGate.rmsOf(ByteArray(3_200)), 0.0001)
        assertEquals(1_000.0, AudioNoiseGate.rmsOf(frame(1_000)), 0.5)
        // A negative sample is energy too: -1000 is as loud as +1000.
        val negative = ByteArray(4)
        negative[0] = 0x18
        negative[1] = 0xFC.toByte() // -1000
        negative[2] = 0x18
        negative[3] = 0xFC.toByte()
        assertEquals(1_000.0, AudioNoiseGate.rmsOf(negative), 0.5)
    }

    @Test
    fun thePeakShowsASingleClickThatTheRmsAveragesAway() {
        val frame = ByteArray(3_200)
        frame[0] = 0xFF.toByte()
        frame[1] = 0x7F // +32767 on one sample only
        assertEquals(32_767, AudioNoiseGate.peakOf(frame))
        assertTrue("one click in 1,600 samples is not speech-level energy", AudioNoiseGate.rmsOf(frame) < 2_000)
    }

    @Test
    fun anEmptyFrameIsLeftAlone() {
        val gate = AudioNoiseGate()
        val empty = ByteArray(0)
        assertSame(empty, gate.filter(empty, nowMillis = 0L))
    }

    @Test
    fun resetClosesTheGateAndDropsTheOpenHangover() {
        val gate = AudioNoiseGate()
        gate.filter(frame(1_200), nowMillis = 0L)
        assertTrue(gate.isOpen)

        gate.reset()

        assertFalse(gate.isOpen)
        assertEquals(0L, gate.lastSpeechAtMillis)
        val quiet = frame(60)
        assertTrue(gate.filter(quiet, nowMillis = 100L).all { it == 0.toByte() })
    }

    @Test
    fun aCustomHangoverIsHonoured() {
        val gate = AudioNoiseGate(hangoverMillis = 0L)
        gate.filter(frame(1_200), nowMillis = 0L)
        val quiet = frame(60)
        assertTrue("a zero hangover must close on the next frame", gate.filter(quiet, nowMillis = 1L).all { it == 0.toByte() })
    }
}
