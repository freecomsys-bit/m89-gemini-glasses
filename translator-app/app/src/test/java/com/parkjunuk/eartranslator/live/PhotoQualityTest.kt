package com.parkjunuk.eartranslator.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.14 raised the photo from 1024 px / quality 88 to 1920 px / quality 92, and keeps one smaller
 * copy for the live socket. Both are plain arithmetic in [PhotoQuality], so the rules the user can
 * feel — "a 약병's small print is readable", "the answer does not wait on a megabyte" — are pinned
 * here without a camera or a network.
 */
class PhotoQualityTest {

    @Test
    fun theKeptPictureIs1920AtQuality92() {
        assertEquals(1920, PhotoQuality.MAX_DIMENSION)
        assertEquals(92, PhotoQuality.JPEG_QUALITY)
        // The blind capture hands the model the same numbers the viewfinder does.
        assertEquals(PhotoQuality.MAX_DIMENSION, SmartPhoneCamera.MAX_DIMENSION)
    }

    @Test
    fun aPortraitSensorFrameIsTurnedAndKeptUpright() {
        // A 4000×3000 sensor frame becomes a 1440×1920 upright picture, still 3:4.
        assertEquals(1440 to 1920, PhotoQuality.fit(3000, 4000, 1920))
        // A landscape one keeps its wide side.
        assertEquals(1920 to 1440, PhotoQuality.fit(4000, 3000, 1920))
    }

    @Test
    fun aPictureAlreadySmallEnoughIsNeverEnlarged() {
        assertEquals(640 to 480, PhotoQuality.fit(640, 480, 1920))
        assertEquals(1920 to 1440, PhotoQuality.fit(1920, 1440, 1920))
    }

    @Test
    fun theAspectRatioSurvivesTheScale() {
        val cases = listOf(4032 to 3024, 4624 to 3472, 1080 to 1920, 3000 to 2000)
        for ((width, height) in cases) {
            val (scaledWidth, scaledHeight) = PhotoQuality.fit(width, height, 1920)
            assertEquals("$width×$height", 1920, maxOf(scaledWidth, scaledHeight))
            assertEquals(
                "$width×$height",
                width.toFloat() / height,
                scaledWidth.toFloat() / scaledHeight,
                0.01f,
            )
        }
    }

    @Test
    fun anUnusableSizeHasNoShape() {
        assertEquals(0 to 0, PhotoQuality.fit(0, 0, 1920))
        assertEquals(0 to 0, PhotoQuality.fit(-3, 100, 1920))
        assertEquals(0 to 0, PhotoQuality.fit(100, 100, 0))
    }

    @Test
    fun onlyAPictureOverTheLiveBudgetGetsASmallerCopy() {
        assertFalse(PhotoQuality.needsLiveCopy(0))
        assertFalse(PhotoQuality.needsLiveCopy(420_000))
        assertFalse(PhotoQuality.needsLiveCopy(PhotoQuality.LIVE_MAX_BYTES))
        assertTrue(PhotoQuality.needsLiveCopy(PhotoQuality.LIVE_MAX_BYTES + 1))
        assertTrue(PhotoQuality.needsLiveCopy(2_400_000))
    }

    @Test
    fun theLiveCopyIsSmallerButStillReadable() {
        assertTrue(PhotoQuality.LIVE_MAX_DIMENSION < PhotoQuality.MAX_DIMENSION)
        assertEquals(960 to 1280, PhotoQuality.fit(1440, 1920, PhotoQuality.LIVE_MAX_DIMENSION))
        // The photo itself is handed on untouched when it is already light enough.
        val small = ByteArray(1_000)
        assertSame(small, SmartPhoneCamera.shrinkForLive(small))
    }
}
