package com.parkjunuk.eartranslator.live

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.17's `🔉 작은 목소리도 잡기`. The user's report was that a quiet partner's words were not
 * translated at all, and the fixed 250 RMS gate of 1.0.12 is where they disappeared. These tests
 * pin the replacement: a threshold that follows the room, a pre-roll so the first syllable survives,
 * a hangover long enough for a soft ending, a leveler with a limiter, and one gain state per ear.
 *
 * The other half of the rule matters just as much: 1.0.12 added the gate to stop a quiet room from
 * being turned into invented sentences, and a noisier gate must not undo that. [quietRoomNeverOpensTheGate]
 * and [aRoomThatNeverFallsQuietClosesAgain] are that half.
 */
class SmallVoiceTest {

    /** 100 ms of a square wave at [amplitude]: RMS == amplitude, and a real signal, not DC. */
    private fun frame(amplitude: Int, samples: Int = 1_600): ByteArray {
        val out = ByteArray(samples * 2)
        for (index in 0 until samples) {
            val value = if (index % 2 == 0) amplitude else -amplitude
            out[index * 2] = (value and 0xFF).toByte()
            out[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun ByteArray.isSilent(): Boolean = VoiceLevel.isSilent(this)

    @Test
    fun voiceLevelMeasuresWhatItSaysItMeasures() {
        assertEquals(100.0, VoiceLevel.rmsOf(frame(100)), 0.5)
        assertEquals(100, VoiceLevel.peakOf(frame(100)))
        // percentile(0) is the minimum, percentile(1) the maximum, the middle the median.
        assertEquals(1.0, VoiceLevel.percentile(listOf(3.0, 2.0, 1.0), 0.0), 0.0001)
        assertEquals(2.0, VoiceLevel.percentile(listOf(3.0, 2.0, 1.0), 0.5), 0.0001)
        assertEquals(3.0, VoiceLevel.percentile(listOf(3.0, 2.0, 1.0), 1.0), 0.0001)
        assertEquals(0.0, VoiceLevel.percentile(emptyList(), 0.15), 0.0001)
        assertTrue(VoiceLevel.isSilent(ByteArray(8)))
        assertFalse(VoiceLevel.isSilent(frame(1, samples = 4)))
    }

    @Test
    fun quietSpeechInAQuietRoomOpensTheGate() {
        val gate = SmallVoiceGate()
        var now = 0L
        // Two seconds of a silent room: 20 RMS.
        repeat(20) {
            val out = gate.filter(frame(20), now)
            now += 100
            assertTrue("room tone must stay closed", out.single().isSilent())
        }
        assertFalse(gate.isOpen)
        // A partner speaking at 150 RMS — well under the old fixed 250 — must open it.
        val opening = gate.filter(frame(150), now)
        now += 100
        assertTrue(gate.isOpen)
        assertTrue(opening.any { !it.isSilent() })
        // …and keep it open for a whole quiet sentence.
        repeat(30) {
            val out = gate.filter(frame(150), now)
            now += 100
            assertFalse(out.single().isSilent())
        }
        assertTrue(gate.isOpen)
    }

    @Test
    fun quietRoomNeverOpensTheGate() {
        val gate = SmallVoiceGate()
        var now = 0L
        repeat(120) {
            val out = gate.filter(frame(30), now)
            now += 100
            assertTrue(out.single().isSilent())
        }
        assertFalse(gate.isOpen)
    }

    @Test
    fun aRoomThatNeverFallsQuietClosesAgain() {
        // A food court: a steady 400 RMS, never a pause. It opens like speech at first — a loud
        // voice is indistinguishable from a loud room on one frame — and the long-open rule must
        // conclude it is the room within a few seconds, so noise does not stream to the model all
        // afternoon.
        val gate = SmallVoiceGate()
        var now = 0L
        repeat(70) {
            gate.filter(frame(400), now)
            now += 100
        }
        assertFalse("a steady loud room must end up closed", gate.isOpen)
        assertTrue(gate.filter(frame(400), now).single().isSilent())
        // And a real voice over that room is still heard.
        assertTrue(gate.filter(frame(2_500), now + 100).any { !it.isSilent() })
        assertTrue(gate.isOpen)
    }

    @Test
    fun theFirstSyllableArrivesWithItsPreRoll() {
        val gate = SmallVoiceGate()
        var now = 0L
        repeat(10) {
            gate.filter(frame(20), now)
            now += 100
        }
        val opening = gate.filter(frame(300), now)
        // The 400 ms kept before the gate opened come with the first speech frame.
        assertTrue("pre-roll missing: ${opening.size}", opening.size >= 3)
        // The last chunk is the speech itself; the ones before it are the quiet frames.
        assertTrue(VoiceLevel.rmsOf(opening.last()) > 250.0)
        assertTrue(VoiceLevel.rmsOf(opening.first()) < 40.0)
        // The next speech frame is sent alone: the pre-roll is handed over once.
        assertEquals(1, gate.filter(frame(300), now + 100).size)
    }

    @Test
    fun aSoftEndingIsKeptForEightHundredMilliseconds() {
        val gate = SmallVoiceGate()
        var now = 0L
        repeat(5) {
            gate.filter(frame(600), now)
            now += 100
        }
        assertTrue(gate.isOpen)
        // Right after the words, a quiet frame is still the tail of the sentence.
        assertFalse(gate.filter(frame(30), now).single().isSilent())
        now += 900
        assertTrue("800 ms hangover is over", gate.filter(frame(30), now).single().isSilent())
        assertFalse(gate.isOpen)
    }

    @Test
    fun aQuietFrameIsLeveledUpButNeverPastTheLimiter() {
        val leveler = VoiceLeveler(targetRms = 2_500.0, maxGainDb = 18.0)
        val quiet = frame(150)
        repeat(12) { leveler.process(quiet) }
        val lifted = leveler.process(quiet)
        val liftedRms = VoiceLevel.rmsOf(lifted)
        assertTrue("gain ${leveler.gainDb} dB, rms $liftedRms", leveler.gainDb > 15.0)
        assertTrue(liftedRms > 1_000.0)
        assertTrue("must not exceed the +18 dB ceiling", leveler.gainDb <= 18.0 + 0.01)

        // A frame with one loud spike and a low overall level: the gain would push the spike past
        // full scale, so the limiter has to hold it at 32,000 and not wrap around into noise.
        val spiky = ByteArray(3_200)
        val spike = 20_000
        spiky[0] = (spike and 0xFF).toByte()
        spiky[1] = ((spike shr 8) and 0xFF).toByte()
        val fresh = VoiceLeveler(targetRms = 2_500.0, maxGainDb = 18.0)
        val limited = fresh.process(spiky)
        assertTrue(VoiceLevel.peakOf(limited) <= 32_000)
        assertTrue(VoiceLevel.peakOf(limited) >= 20_000)
        // Digital silence is never gained: the gate's zeroes must stay zeroes.
        val silence = ByteArray(3_200)
        assertEquals(true, VoiceLevel.isSilent(fresh.process(silence)))
    }

    @Test
    fun aLoudFrameCutsTheGainAtOnce() {
        val leveler = VoiceLeveler(targetRms = 2_500.0, maxGainDb = 18.0)
        repeat(8) { leveler.process(frame(300)) }
        assertTrue(leveler.gainDb > 10.0)
        val loud = frame(9_000)
        val out = leveler.process(loud)
        // The attack is immediate: a loud syllable after a quiet one is not carried into the
        // limiter, and what already fits is left as it is.
        assertEquals(0.0, leveler.gainDb, 0.0001)
        assertArrayEquals(frame(9_000), out)
    }

    @Test
    fun eachEarHasItsOwnGain() {
        val ears = EarLevelers(targetRms = 4_000.0, maxGainDb = 6.0)
        repeat(8) { ears.process(frame(120), EarChannel.LEFT) }
        val leftGain = ears.gainDb(EarChannel.LEFT)
        assertTrue("left gain $leftGain", leftGain > 3.0)
        // The right ear has not been touched: its state is untouched by the left one's boost.
        assertEquals(0.0, ears.gainDb(EarChannel.RIGHT), 0.0001)
        val rightIn = frame(120)
        val rightOut = ears.process(rightIn, EarChannel.RIGHT)
        assertEquals(rightIn.size, rightOut.size)
        assertTrue(ears.gainDb(EarChannel.RIGHT) > 0.0)
        // …and the left state survived the right ear's call.
        assertEquals(leftGain, ears.gainDb(EarChannel.LEFT), 0.0001)
    }

    @Test
    fun resettingStartsAFreshConversation() {
        val gate = SmallVoiceGate()
        gate.filter(frame(600), 0)
        assertTrue(gate.isOpen)
        gate.reset()
        assertFalse(gate.isOpen)
        val leveler = VoiceLeveler()
        repeat(10) { leveler.process(frame(150)) }
        assertTrue(leveler.gainDb > 1.0)
        leveler.reset()
        assertEquals(0.0, leveler.gainDb, 0.0001)
    }
}
