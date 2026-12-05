package com.parkjunuk.eartranslator.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.13's viewfinder is only usable if the camera's landscape picture stands upright and fills a
 * portrait phone screen without stretching. That decision is three numbers — the turn, the view
 * size before the turn, and which of the camera's streams to show — and all three are decided by
 * [PreviewGeometry] so they can be pinned here, without a phone in hand.
 */
class PreviewGeometryTest {

    private val portraitWidth = 1080
    private val portraitHeight = 2400

    // ── the turn ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun aBackCameraTurnedNinetyDegreesIsUprightInAPhoneHeldStraight() {
        // The usual phone camera: a landscape sensor, a portrait screen.
        assertEquals(90, PreviewGeometry.rotationDegrees(sensorOrientation = 90, displayRotationDegrees = 0))
        // turned on its side: nothing left to turn
        assertEquals(0, PreviewGeometry.rotationDegrees(sensorOrientation = 90, displayRotationDegrees = 90))
        assertEquals(270, PreviewGeometry.rotationDegrees(sensorOrientation = 90, displayRotationDegrees = 180))
        assertEquals(180, PreviewGeometry.rotationDegrees(sensorOrientation = 90, displayRotationDegrees = 270))
    }

    @Test
    fun everySensorOrientationGivesAQuarterTurn() {
        for (sensor in listOf(0, 90, 180, 270)) {
            for (display in listOf(0, 90, 180, 270)) {
                val rotation = PreviewGeometry.rotationDegrees(sensor, display)
                assertEquals("sensor=$sensor display=$display", 0, rotation % 90)
                assertTrue("sensor=$sensor display=$display", rotation in 0..270)
            }
        }
        assertEquals(0, PreviewGeometry.rotationDegrees(0, 0))
        assertEquals(270, PreviewGeometry.rotationDegrees(270, 0))
    }

    @Test
    fun aQuarterTurnSwapsTheBufferSizeAndAHalfTurnDoesNot() {
        assertEquals(1080 to 1920, PreviewGeometry.rotatedSize(1920, 1080, 90))
        assertEquals(1080 to 1920, PreviewGeometry.rotatedSize(1920, 1080, 270))
        assertEquals(1920 to 1080, PreviewGeometry.rotatedSize(1920, 1080, 180))
        assertEquals(1920 to 1080, PreviewGeometry.rotatedSize(1920, 1080, 0))
    }

    // ── the size the view is laid out at ─────────────────────────────────────────────────────

    @Test
    fun theTurnedPictureCoversTheWholeScreen() {
        val (width, height) = PreviewGeometry.layout(
            viewWidth = portraitWidth,
            viewHeight = portraitHeight,
            bufferWidth = 1920,
            bufferHeight = 1080,
            rotationDegrees = 90,
        )
        // Turned by 90 degrees, a 2400×1350 view covers a 1080×2400 screen with the sides cropped.
        assertEquals(2400f, width, 0.01f)
        assertEquals(1350f, height, 0.01f)
        val turnedWidth = height
        val turnedHeight = width
        assertTrue("turned $turnedWidth×$turnedHeight does not cover the screen", turnedWidth >= portraitWidth)
        assertTrue("turned $turnedWidth×$turnedHeight does not cover the screen", turnedHeight >= portraitHeight)
    }

    @Test
    fun thePictureIsNeverStretchedOutOfItsOwnAspect() {
        val cases = listOf(
            intArrayOf(1920, 1080) to 90,
            intArrayOf(1440, 1080) to 90,
            intArrayOf(1920, 1080) to 0,
            intArrayOf(640, 480) to 270,
        )
        for ((buffer, rotation) in cases) {
            val (width, height) = PreviewGeometry.layout(
                viewWidth = portraitWidth,
                viewHeight = portraitHeight,
                bufferWidth = buffer[0],
                bufferHeight = buffer[1],
                rotationDegrees = rotation,
            )
            val aspect = buffer[0].toFloat() / buffer[1]
            assertEquals(
                "buffer=${buffer[0]}x${buffer[1]} rotation=$rotation",
                aspect,
                width / height,
                0.001f,
            )
        }
    }

    @Test
    fun anUnmeasuredViewOrBufferHasNoLayout() {
        assertEquals(0f to 0f, PreviewGeometry.layout(0, 0, 1920, 1080, 90))
        assertEquals(0f to 0f, PreviewGeometry.layout(1080, 2400, 0, 0, 90))
    }

    // ── which stream to show ───────────────────────────────────────────────────────────────

    @Test
    fun aTallScreenPrefersAWideStreamAndTheCheapestOfEquals() {
        val widths = listOf(1920, 1280, 1440, 640, 320)
        val heights = listOf(1080, 720, 1080, 480, 240)
        // 16:9 is the closest shape to a 9:20 screen; between 1920×1080 and 1280×720 the smaller
        // one wins, because a viewfinder is drawn every frame and 720p already looks sharp.
        assertEquals(
            1,
            PreviewGeometry.pickPreviewIndex(widths, heights, portraitWidth, portraitHeight, 90),
        )
        // The 4:3 streams crop far more, so neither is chosen.
        assertTrue(PreviewGeometry.aspectScore(1440, 1080, 90, 0.45f) >
            PreviewGeometry.aspectScore(1280, 720, 90, 0.45f))
    }

    @Test
    fun aSidewaysScreenPrefersItsOwnWideShape() {
        val widths = listOf(1920, 1280, 1440, 640)
        val heights = listOf(1080, 720, 1080, 480)
        // No turn on a sideways phone: the 16:9 streams are the wide ones, and the smaller 720p
        // one holds the tie against 1920×1080.
        assertEquals(1, PreviewGeometry.pickPreviewIndex(widths, heights, 2400, 1080, 0))
        assertTrue(PreviewGeometry.aspectScore(1440, 1080, 0, 2400f / 1080f) >
            PreviewGeometry.aspectScore(1280, 720, 0, 2400f / 1080f))
    }

    @Test
    fun aCameraWithOnlyNarrowStreamsStillGetsOne() {
        assertEquals(0, PreviewGeometry.pickPreviewIndex(listOf(320), listOf(240), 1080, 2400, 90))
        assertEquals(-1, PreviewGeometry.pickPreviewIndex(emptyList(), emptyList(), 1080, 2400, 90))
        // Mismatched lists are a programming error, not a stream choice.
        assertEquals(-1, PreviewGeometry.pickPreviewIndex(listOf(1920), emptyList(), 1080, 2400, 90))
    }

    @Test
    fun anUnmeasuredViewFallsBackToAPortraitShape() {
        val widths = listOf(1920, 1440)
        val heights = listOf(1080, 1080)
        // With no view yet, 9:16 is assumed and the 16:9 stream is still the right answer.
        assertEquals(0, PreviewGeometry.pickPreviewIndex(widths, heights, 0, 0, 90))
    }
}
