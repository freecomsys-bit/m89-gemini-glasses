package com.parkjunuk.eartranslator.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.8's answer to the black picture: when the preview has warmed up enough to shoot, and when a
 * frame that came back black must be shot once more.
 *
 * Both rules decide a physical outcome the user sees (a picture of the menu, or a black rectangle
 * with "완전히 검은 단색 화면만 보입니다"), and neither is visible in the capture code once a phone is
 * in hand — so they are plain functions and pinned here.
 */
class PhotoBrightnessTest {

    private fun pixels(vararg argb: Int) = argb

    private fun gray(level: Int): Int = (0xFF shl 24) or (level shl 16) or (level shl 8) or level

    // ── the warm-up rule ─────────────────────────────────────────────────────────────────────

    @Test
    fun theWarmUpNeverShootsBeforeItsShortestWait() {
        // The 1.0.7 bug: a fixed 350 ms sleep shot before AE had raised the gain.
        assertFalse(SmartPhoneCamera.warmUpDone(previewFrames = 10, aeSettled = true, elapsedMs = 350L))
        assertFalse(SmartPhoneCamera.warmUpDone(previewFrames = 10, aeSettled = true, elapsedMs = 699L))
        assertEquals(700L, SmartPhoneCamera.MIN_WARM_UP_MS)
    }

    @Test
    fun enoughFramesAndAConvergedAutoExposureEndTheWarmUp() {
        assertTrue(SmartPhoneCamera.warmUpDone(previewFrames = 4, aeSettled = true, elapsedMs = 700L))
        assertTrue(SmartPhoneCamera.warmUpDone(previewFrames = 9, aeSettled = true, elapsedMs = 820L))
        // Frames without AE, or AE without frames, is not enough: a Galaxy can deliver preview
        // frames while the exposure is still racing towards the room.
        assertFalse(SmartPhoneCamera.warmUpDone(previewFrames = 3, aeSettled = true, elapsedMs = 900L))
        assertFalse(SmartPhoneCamera.warmUpDone(previewFrames = 12, aeSettled = false, elapsedMs = 900L))
    }

    @Test
    fun aSceneAutoExposureNeverSettlesOnStillGetsItsPhoto() {
        assertFalse(SmartPhoneCamera.warmUpDone(previewFrames = 0, aeSettled = false, elapsedMs = 1_199L))
        assertTrue(SmartPhoneCamera.warmUpDone(previewFrames = 0, aeSettled = false, elapsedMs = 1_200L))
        assertTrue(SmartPhoneCamera.warmUpDone(previewFrames = 40, aeSettled = false, elapsedMs = 5_000L))
        assertEquals(1_200L, SmartPhoneCamera.MAX_WARM_UP_MS)
    }

    @Test
    fun theWarmUpWindowIsTheOneTheBriefAsksFor() {
        assertTrue(SmartPhoneCamera.MIN_PREVIEW_FRAMES in 3..5)
        assertTrue(SmartPhoneCamera.MIN_WARM_UP_MS in 700L..1_200L)
        assertTrue(SmartPhoneCamera.MAX_WARM_UP_MS >= SmartPhoneCamera.MIN_WARM_UP_MS)
    }

    // ── the black-frame verdict ──────────────────────────────────────────────────────────────

    @Test
    fun aBlackFrameIsShotAgain() {
        // Pure black, and the noise floor of a compressed black JPEG.
        assertTrue(PhotoBrightness.isNearlyBlack(pixels(gray(0), gray(0), gray(1), gray(2))))
        assertTrue(PhotoBrightness.needsRetake(0.0))
        assertTrue(PhotoBrightness.needsRetake(4.9))
    }

    @Test
    fun aDimButRealPictureIsKept() {
        // A dim restaurant at ISO 3200 still averages well above 5 of 255.
        assertFalse(PhotoBrightness.isNearlyBlack(pixels(gray(12), gray(18), gray(24), gray(30))))
        assertFalse(PhotoBrightness.needsRetake(5.0))
        assertFalse(PhotoBrightness.needsRetake(37.0))
    }

    @Test
    fun aSmallBrightPatchDoesNotRescueAnOtherwiseBlackFrame() {
        // One lamp in an otherwise unlit frame is 2.55 of 255: still nothing usable.
        val frame = IntArray(100) { gray(0) }
        frame[0] = gray(255)
        assertEquals(2.55, PhotoBrightness.averageLuminance(frame), 0.001)
        assertTrue(PhotoBrightness.isNearlyBlack(frame))
        assertTrue(PhotoBrightness.needsRetake(PhotoBrightness.averageLuminance(frame)))
    }

    @Test
    fun theAverageIsRec601LumaOfTheWholeArray() {
        // Red, green, blue of one pixel each: 0.299 + 0.587 + 0.114 = 1.0 of a full-scale channel.
        val rgb = pixels(0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt())
        assertEquals(85.0, PhotoBrightness.averageLuminance(rgb), 0.001)
        assertEquals(85, PhotoBrightness.roundedLuminance(rgb))
    }

    @Test
    fun anUnreadableFrameIsNotADarkFrame() {
        // A JPEG that cannot even be sampled (null) must not trigger a retake: it would repeat
        // whatever broke the decode and lose the one retake the user is waiting through.
        assertFalse(PhotoBrightness.needsRetake(null))
    }

    @Test
    fun noPixelsIsTreatedAsNothingCaptured() {
        assertTrue(PhotoBrightness.isNearlyBlack(IntArray(0)))
        assertEquals(0.0, PhotoBrightness.averageLuminance(IntArray(0)), 0.0)
    }
}
