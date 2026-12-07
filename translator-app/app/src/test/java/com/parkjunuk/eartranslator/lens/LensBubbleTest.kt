package com.parkjunuk.eartranslator.lens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where the Korean goes when it is longer than the Japanese it replaces: inside the box when it
 * fits, otherwise in a bubble under (or above) it — never `…`.
 */
class LensBubbleTest {

    private val viewWidth = 1080f
    private val viewHeight = 1920f

    @Test
    fun textThatFitsStaysInItsOwnBox() {
        val box = LensBox(200f, 400f, 500f, 460f)
        val placed = LensBubble.place(box, textWidth = 250f, textHeight = 44f, viewWidth, viewHeight, padding = 6f)
        assertEquals(200f - 6f, placed.left, 0.01f)
        assertEquals(400f - 6f, placed.top, 0.01f)
        assertTrue(placed.width >= 250f)
    }

    @Test
    fun longerKoreanGoesInABubbleUnderTheBox() {
        val box = LensBox(200f, 400f, 520f, 440f)
        val placed = LensBubble.place(box, textWidth = 700f, textHeight = 96f, viewWidth, viewHeight, padding = 6f)
        assertEquals(440f + 4f, placed.top, 0.01f)
        assertTrue(placed.width >= 700f)
        assertTrue(placed.right <= viewWidth - 4f + 0.01f)
    }

    @Test
    fun aBoxAtTheBottomPutsTheBubbleAboveIt() {
        val box = LensBox(100f, 1820f, 500f, 1880f)
        val placed = LensBubble.place(box, textWidth = 600f, textHeight = 120f, viewWidth, viewHeight, padding = 6f)
        assertTrue(placed.bottom <= box.top)
        assertTrue(placed.top >= 0f)
    }

    @Test
    fun theBubbleNeverLeavesTheScreen() {
        val box = LensBox(-40f, 300f, 120f, 340f)
        val placed = LensBubble.place(box, textWidth = 2000f, textHeight = 40f, viewWidth, viewHeight, padding = 6f)
        assertTrue(placed.left >= 0f)
        assertTrue(placed.right <= viewWidth)
        assertTrue(placed.width <= viewWidth - 8f)
    }
}
