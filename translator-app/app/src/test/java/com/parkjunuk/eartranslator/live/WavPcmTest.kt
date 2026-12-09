package com.parkjunuk.eartranslator.live

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.23: the WAV in and out of the 🧱 3단 mode.
 *
 * Out is one utterance to the translation request; in is whatever the phone's speech engine wrote
 * to disk — a file whose sample rate, channel count and chunk order differ between engines (and
 * between engines that sit at 22.05 kHz and ones at 24 kHz). Everything here is what decides whether
 * a translation is audible in the right ear or is noise.
 */
class WavPcmTest {

    private fun tone(samples: Int, amplitude: Int = 1_000): ByteArray {
        val out = ByteArray(samples * 2)
        for (index in 0 until samples) {
            val value = (amplitude * (index % 10 - 5) / 5)
            out[index * 2] = (value and 0xFF).toByte()
            out[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun wrappedAudioReadsBackExactly() {
        val pcm = tone(1_600)
        val file = WavPcm.wrap(pcm, 16_000)
        assertEquals(44 + pcm.size, file.size)
        assertEquals("RIFF", String(file, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(file, 8, 4, Charsets.US_ASCII))
        val clip = WavPcm.read(file)
        assertNotNull(clip)
        assertEquals(16_000, clip!!.sampleRate)
        assertEquals(1, clip.channels)
        assertArrayEquals(pcm, clip.pcm)
    }

    @Test
    fun aNonWavIsRefusedInsteadOfPlayed() {
        assertNull(WavPcm.read(ByteArray(1000)))
        assertNull(WavPcm.read("RIFF".toByteArray()))
        val text = "이건 오디오가 아닙니다".toByteArray(Charsets.UTF_8)
        assertNull(WavPcm.read(text))
    }

    /** An engine that writes 22.05 kHz is resampled to the track's 24 kHz. */
    @Test
    fun anotherSampleRateIsConvertedToTheTrackRate() {
        val clip = WavPcm.Clip(tone(22_050), 22_050, 1)
        val played = WavPcm.toPlaybackPcm(clip)
        val millis = played.size / 2 * 1000 / 24_000
        assertTrue("length was $millis ms", millis in 990..1010)
    }

    @Test
    fun stereoIsMixedDownBeforeItIsPlayed() {
        // Two identical channels: the downmix is the channel itself, not twice as loud.
        val left = tone(100)
        val interleaved = ByteArray(left.size * 2)
        for (index in 0 until left.size / 2) {
            interleaved[index * 4] = left[index * 2]
            interleaved[index * 4 + 1] = left[index * 2 + 1]
            interleaved[index * 4 + 2] = left[index * 2]
            interleaved[index * 4 + 3] = left[index * 2 + 1]
        }
        val mono = WavPcm.toPlaybackPcm(WavPcm.Clip(interleaved, 24_000, 2), outputRate = 24_000)
        assertArrayEquals(left, mono)
    }

    @Test
    fun aChunkBeforeTheDataDoesNotShiftTheSamples() {
        val pcm = tone(400)
        val base = WavPcm.wrap(pcm, 24_000)
        // Insert a 10-byte LIST chunk (8-byte header + 2 bytes of payload) after fmt.
        val list = ByteArray(10)
        "LIST".toByteArray().copyInto(list, 0)
        list[4] = 2 // little-endian size
        val withList = base.copyOfRange(0, 36) + list + base.copyOfRange(36, base.size)
        // Patch the RIFF size to include the extra chunk.
        val size = withList.size - 8
        withList[4] = (size and 0xFF).toByte()
        withList[5] = ((size shr 8) and 0xFF).toByte()
        withList[6] = ((size shr 16) and 0xFF).toByte()
        withList[7] = ((size shr 24) and 0xFF).toByte()
        val clip = WavPcm.read(withList)
        assertNotNull(clip)
        assertArrayEquals(pcm, clip!!.pcm)
    }

    @Test
    fun eightBitAudioIsRefused() {
        val wav = WavPcm.wrap(tone(100), 24_000)
        // bits per sample sits at offset 14 inside fmt, which starts at 20 in a 44-byte header.
        wav[34] = 8
        assertNull(WavPcm.read(wav))
    }

    @Test
    fun silenceIsRecognised() {
        assertTrue(WavPcm.isSilent(ByteArray(64)))
        assertFalse(WavPcm.isSilent(tone(8)))
    }
}
