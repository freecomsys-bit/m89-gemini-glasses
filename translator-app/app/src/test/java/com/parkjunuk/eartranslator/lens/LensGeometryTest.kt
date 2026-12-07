package com.parkjunuk.eartranslator.lens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The arithmetic that decides where a translation is drawn. Nothing here needs a camera: a wrong
 * box means Korean text floating over the wrong part of a menu, which is exactly the kind of bug a
 * unit test can catch before the user's trip.
 *
 * The two steps pinned here are the ones the phone really applies:
 *  - CameraX's `rotationDegrees` quarter turn (90° for a phone held upright, sensor landscape);
 *  - `PreviewView.FILL_CENTER`: scale by the larger ratio, center the overflow, crop evenly.
 */
class LensGeometryTest {

    @Test
    fun aQuarterTurnSwapsWidthAndHeight() {
        assertEquals(720 to 1280, LensGeometry.upright(1280, 720, 90).let { it.width to it.height })
        assertEquals(720 to 1280, LensGeometry.upright(1280, 720, 270).let { it.width to it.height })
        assertEquals(1280 to 720, LensGeometry.upright(1280, 720, 0).let { it.width to it.height })
        assertEquals(1280 to 720, LensGeometry.upright(1280, 720, 180).let { it.width to it.height })
        // Negative and over-turned values are normalized, never trusted.
        assertEquals(720 to 1280, LensGeometry.upright(1280, 720, -270).let { it.width to it.height })
        assertEquals(1280 to 720, LensGeometry.upright(1280, 720, 720).let { it.width to it.height })
    }

    @Test
    fun aBufferBoxIsTurnedWithThePicture() {
        // A box at the buffer's top-left corner: after a 90° clockwise turn it is at the top-right.
        val corner = LensBox(0f, 0f, 10f, 20f)
        assertEquals(
            LensBox(80f, 0f, 100f, 10f),
            LensGeometry.rotateBox(corner, bufferWidth = 100, bufferHeight = 100, rotationDegrees = 90),
        )
        assertEquals(
            LensBox(90f, 80f, 100f, 100f),
            LensGeometry.rotateBox(corner, bufferWidth = 100, bufferHeight = 100, rotationDegrees = 180),
        )
        assertEquals(
            LensBox(0f, 90f, 20f, 100f),
            LensGeometry.rotateBox(corner, bufferWidth = 100, bufferHeight = 100, rotationDegrees = 270),
        )
        // 0° is the identity: a landscape sensor frame already upright.
        assertEquals(
            corner,
            LensGeometry.rotateBox(corner, bufferWidth = 100, bufferHeight = 100, rotationDegrees = 0),
        )
    }

    @Test
    fun aPortraitPhoneCropsTheSidesOfTheUprightPicture() {
        // A 1280×720 buffer turned 90° is a 720×1280 picture on a 1080×2400 screen.
        val pane = LensPane(720, 1280)
        // scale = max(1080/720, 2400/1280) = max(1.5, 1.875) = 1.875
        assertEquals(1.875f, LensGeometry.fillScale(pane, 1080f, 2400f), 0.0001f)
        // The picture is 1350 wide at that scale: 135 px cropped from each side.
        val whole = LensGeometry.toView(LensBox(0f, 0f, 720f, 1280f), pane, 1080f, 2400f)
        assertEquals(-135f, whole.left, 0.01f)
        assertEquals(1215f, whole.right, 0.01f)
        assertEquals(0f, whole.top, 0.01f)
        assertEquals(2400f, whole.bottom, 0.01f)
    }

    @Test
    fun theCentreOfThePictureLandsInTheCentreOfTheView() {
        val pane = LensPane(720, 1280)
        val middle = LensGeometry.toView(LensBox(340f, 620f, 380f, 660f), pane, 1080f, 2400f)
        assertEquals(540f, (middle.left + middle.right) / 2f, 0.01f)
        assertEquals(1200f, (middle.top + middle.bottom) / 2f, 0.01f)
    }

    @Test
    fun aWideScreenViewCropsTopAndBottom() {
        val pane = LensPane(1280, 720)
        // A landscape view: 2400×1080, scale = max(1.875, 1.5) = 1.875 → 135 px off top and bottom.
        val whole = LensGeometry.toView(LensBox(0f, 0f, 1280f, 720f), pane, 2400f, 1080f)
        assertEquals(0f, whole.left, 0.01f)
        assertEquals(2400f, whole.right, 0.01f)
        assertEquals(-135f, whole.top, 0.01f)
        assertEquals(1215f, whole.bottom, 0.01f)
    }

    @Test
    fun theWholePipelineTurnsThenCrops() {
        // A box in the middle of the buffer (1280×720, rotation 90) drawn on a 1080×2400 view.
        val view = LensGeometry.bufferToView(
            box = LensBox(600f, 300f, 680f, 380f),
            bufferWidth = 1280,
            bufferHeight = 720,
            rotationDegrees = 90,
            viewWidth = 1080f,
            viewHeight = 2400f,
        )
        // Turned: x = 720 - 380..720 - 300 = 340..420, y = 600..680; scaled by 1.875 and shifted -135.
        assertEquals(502.5f, view.left, 0.01f)
        assertEquals(652.5f, view.right, 0.01f)
        assertEquals(1125f, view.top, 0.01f)
        assertEquals(1275f, view.bottom, 0.01f)
    }

    @Test
    fun aBoxCroppedAwayIsKnownToBeAlmostInvisible() {
        val pane = LensPane(720, 1280)
        // The leftmost 100 px of the picture sit at -135..52.5 in the view: 52.5 of 187.5 visible.
        val edge = LensGeometry.toView(LensBox(0f, 0f, 100f, 1280f), pane, 1080f, 2400f)
        val visible = LensGeometry.visibleFraction(edge, 1080f, 2400f)
        assertTrue("visible=$visible", visible in 0.25f..0.30f)
        // Wholly inside: 1.
        assertEquals(
            1f,
            LensGeometry.visibleFraction(LensBox(200f, 200f, 500f, 500f), 1080f, 2400f),
            0.0001f,
        )
        // Wholly outside: 0.
        assertEquals(
            0f,
            LensGeometry.visibleFraction(LensBox(-400f, 200f, -200f, 500f), 1080f, 2400f),
            0.0001f,
        )
    }

    @Test
    fun aDegeneratePictureOrViewHasNoMapping() {
        assertEquals(0f, LensGeometry.fillScale(LensPane(0, 0), 1080f, 2400f), 0.0001f)
        assertEquals(0f, LensGeometry.fillScale(LensPane(720, 1280), 0f, 0f), 0.0001f)
        assertEquals(LensBox.EMPTY, LensGeometry.toView(LensBox(0f, 0f, 10f, 10f), LensPane(0, 0), 10f, 10f))
    }
}
