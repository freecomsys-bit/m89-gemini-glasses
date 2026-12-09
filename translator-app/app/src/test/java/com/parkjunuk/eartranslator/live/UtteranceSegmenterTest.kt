package com.parkjunuk.eartranslator.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

/**
 * 1.0.23: the utterance detector behind the 🧱 3단 mode.
 *
 * The live session let the model decide where a sentence ended; the pipeline has to hand one WAV per
 * sentence to one REST request, so these tests pin the three rules the brief set — short noise is
 * dropped, a real pause splits two sentences, and a long monologue is cut at 15 s — plus the silence
 * that a closed microphone gate sends (digital zeros) reading as the pause it is.
 */
class UtteranceSegmenterTest {

    private val rate = 16_000

    /** 100 ms of a sine at [amplitude]: voiced at 2000, room tone at 40. */
    private fun frame(amplitude: Int, millis: Int = 100): ByteArray {
        val samples = rate * millis / 1000
        val bytes = ByteArray(samples * 2)
        for (index in 0 until samples) {
            val value = (sin(2.0 * Math.PI * 440.0 * index / rate) * amplitude).toInt()
            bytes[index * 2] = (value and 0xFF).toByte()
            bytes[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private fun silence(millis: Int) = ByteArray(rate * 2 * millis / 1000)

    private fun feed(
        segmenter: UtteranceSegmenter,
        chunk: ByteArray,
        millis: Int = 100,
    ): List<UtteranceSegmenter.Utterance> {
        val out = mutableListOf<UtteranceSegmenter.Utterance>()
        var remaining = chunk
        while (remaining.isNotEmpty()) {
            val size = minOf(rate * 2 * millis / 1000, remaining.size)
            val piece = remaining.copyOfRange(0, size)
            segmenter.accept(piece)?.let { out.add(it) }
            remaining = remaining.copyOfRange(size, remaining.size)
        }
        return out
    }

    @Test
    fun silenceNeverProducesAnUtterance() {
        val segmenter = UtteranceSegmenter(sampleRate = rate)
        repeat(30) {
            assertNull(segmenter.accept(silence(100)))
        }
        assertNull(segmenter.flush())
    }

    @Test
    fun aCoughIsDropped() {
        val segmenter = UtteranceSegmenter(sampleRate = rate)
        val out = mutableListOf<UtteranceSegmenter.Utterance>()
        // 200 ms of speech: under the 300 ms floor.
        out += feed(segmenter, frame(2_000, millis = 200))
        // The pause after it closes the utterance, and it is thrown away.
        out += feed(segmenter, silence(1_000))
        assertTrue(out.isEmpty())
    }

    @Test
    fun aRealSentenceComesOutWithItsPause() {
        val segmenter = UtteranceSegmenter(sampleRate = rate)
        val out = mutableListOf<UtteranceSegmenter.Utterance>()
        // Room tone first (as the microphone always has): that is what the preroll carries.
        out += feed(segmenter, silence(300))
        out += feed(segmenter, frame(2_000, millis = 1_000))
        assertTrue(out.isEmpty()) // still being said
        out += feed(segmenter, silence(800))
        assertEquals(1, out.size)
        val utterance = out.first()
        // 300 ms of pre-roll + the second of speech, and no trailing silence.
        assertTrue("total was ${utterance.totalMs} ms", utterance.totalMs in 1_200..1_400)
        assertEquals(1_000, utterance.speechMs)
    }

    @Test
    fun twoSentencesWithAPauseBecomeTwoRequests() {
        val segmenter = UtteranceSegmenter(sampleRate = rate)
        val out = mutableListOf<UtteranceSegmenter.Utterance>()
        out += feed(segmenter, frame(2_000, millis = 900))
        out += feed(segmenter, silence(800))
        out += feed(segmenter, frame(2_000, millis = 900))
        out += feed(segmenter, silence(800))
        assertEquals(2, out.size)
        assertTrue(out.all { it.speechMs == 900 })
    }

    @Test
    fun aMonologueIsCutAtFifteenSeconds() {
        val segmenter = UtteranceSegmenter(sampleRate = rate)
        val out = mutableListOf<UtteranceSegmenter.Utterance>()
        // 16 s of uninterrupted speech (160 frames), never a pause.
        repeat(160) {
            out += feed(segmenter, frame(2_000, millis = 100))
        }
        assertTrue("expected a cut before the end", out.isNotEmpty())
        assertTrue(out.first().totalMs <= 15_000)
        // Whatever was cut off is not lost: the rest continues as the next utterance.
        val rest = segmenter.flush()
        assertNotNull(rest)
        assertTrue((rest!!.speechMs > 0))
    }

    @Test
    fun thePrerollKeepsTheOpeningConsonant() {
        val segmenter = UtteranceSegmenter(sampleRate = rate)
        val out = mutableListOf<UtteranceSegmenter.Utterance>()
        // 300 ms of room tone, then speech: the preroll rides along with the sentence.
        out += feed(segmenter, silence(300))
        out += feed(segmenter, frame(2_000, millis = 700))
        out += feed(segmenter, silence(800))
        assertEquals(1, out.size)
        assertTrue("total ${out.first().totalMs}", out.first().totalMs >= 1_000)
    }

    @Test
    fun flushHandsOverWhatIsOpen() {
        val segmenter = UtteranceSegmenter(sampleRate = rate)
        feed(segmenter, frame(2_000, millis = 600))
        assertTrue(segmenter.isSpeaking)
        val flushed = segmenter.flush()
        assertNotNull(flushed)
        assertEquals(600, flushed!!.speechMs)
        assertNull(segmenter.flush())
    }

    @Test
    fun theGateSilenceDoesNotSplitASentence() {
        // The microphone gate sends zeros for its hangover instead of stopping the stream; 400 ms of
        // that is inside the 700 ms end rule and must not cut the sentence in half.
        val segmenter = UtteranceSegmenter(sampleRate = rate)
        val out = mutableListOf<UtteranceSegmenter.Utterance>()
        out += feed(segmenter, frame(2_000, millis = 500))
        out += feed(segmenter, silence(400))
        out += feed(segmenter, frame(2_000, millis = 500))
        assertTrue(out.isEmpty())
        out += feed(segmenter, silence(800))
        assertEquals(1, out.size)
        assertEquals(1_000, out.first().speechMs)
    }

    @Test
    fun resetForgetsEverything() {
        val segmenter = UtteranceSegmenter(sampleRate = rate)
        feed(segmenter, frame(2_000, millis = 800))
        assertTrue(segmenter.isSpeaking)
        segmenter.reset()
        assertTrue(!segmenter.isSpeaking)
        assertNull(segmenter.flush())
    }
}
