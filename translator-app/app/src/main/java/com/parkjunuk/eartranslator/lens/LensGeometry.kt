package com.parkjunuk.eartranslator.lens

import kotlin.math.max
import kotlin.math.min

/**
 * A rectangle on a plain float plane: the camera buffer, the upright picture ML Kit reports, or the
 * view the overlay draws on. Kept free of `android.graphics.RectF` so the arithmetic that decides
 * where a translation lands can be checked on the JVM, without a camera.
 */
data class LensBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val area: Float get() = max(0f, width) * max(0f, height)
    val isEmpty: Boolean get() = width <= 0f || height <= 0f

    /** The same corners in left/top/right/bottom order, whatever order they arrived in. */
    fun ordered(): LensBox = LensBox(
        left = min(left, right),
        top = min(top, bottom),
        right = max(left, right),
        bottom = max(top, bottom),
    )

    /** The shared part of two boxes, empty when they do not meet. */
    fun intersect(other: LensBox): LensBox {
        val left = max(left, other.left)
        val top = max(top, other.top)
        val right = min(right, other.right)
        val bottom = min(bottom, other.bottom)
        return if (right <= left || bottom <= top) LensBox(0f, 0f, 0f, 0f) else LensBox(left, top, right, bottom)
    }

    fun union(other: LensBox): LensBox = LensBox(
        left = min(left, other.left),
        top = min(top, other.top),
        right = max(right, other.right),
        bottom = max(bottom, other.bottom),
    )

    fun grow(byX: Float, byY: Float = byX): LensBox =
        LensBox(left - byX, top - byY, right + byX, bottom + byY)

    /** How much of [this] the other box covers, as a fraction of this box's own area. */
    fun overlapFraction(other: LensBox): Float {
        if (area <= 0f) return 0f
        return intersect(other).area / area
    }

    companion object {
        val EMPTY = LensBox(0f, 0f, 0f, 0f)
    }
}

/** A picture's size in pixels: the buffer the camera hands over, or the upright frame. */
data class LensPane(val width: Int, val height: Int) {
    val isEmpty: Boolean get() = width <= 0 || height <= 0
}

/**
 * Where a recognized text block has to be drawn, worked out by hand because the overlay draws with
 * Compose instead of reusing `PreviewView`'s own matrix.
 *
 * Two things stand between the camera's buffer and the screen, and both are handled here:
 *
 * 1. **The quarter turn.** The sensor delivers a landscape buffer (`rotationDegrees` 90 on a phone
 *    held upright). ML Kit is given that rotation, so the boxes it returns are already in the
 *    turned, upright picture — [upright] is the size of that picture and [rotateBox] turns a box
 *    that came straight from the buffer, kept for the tests and for any caller that reads raw
 *    coordinates.
 * 2. **The crop.** The picture is drawn `FILL_CENTER`, the same way [androidx.camera.view.PreviewView]
 *    draws the preview: scaled by the larger of the two ratios, so it covers the view, and centered,
 *    so the overflow is cropped evenly on both sides. No mirroring: the back camera's preview is
 *    already the way the world is.
 *
 * A box that the crop pushes mostly off screen is reported by [visibleFraction] so the screen can
 * skip drawing a line that the user cannot see the source of.
 */
object LensGeometry {

    /** The upright picture's size: a quarter turn swaps width and height. */
    fun upright(width: Int, height: Int, rotationDegrees: Int): LensPane {
        val turn = ((rotationDegrees % 360) + 360) % 360
        return if (turn == 90 || turn == 270) {
            LensPane(height, width)
        } else {
            LensPane(width, height)
        }
    }

    /**
     * A box measured on the raw camera buffer, turned into the upright picture's coordinates.
     *
     * [rotationDegrees] is CameraX's own: the clockwise quarter turns needed to stand the picture up.
     */
    fun rotateBox(box: LensBox, bufferWidth: Int, bufferHeight: Int, rotationDegrees: Int): LensBox {
        val turn = ((rotationDegrees % 360) + 360) % 360
        val w = bufferWidth.toFloat()
        val h = bufferHeight.toFloat()
        return when (turn) {
            90 -> LensBox(h - box.bottom, box.left, h - box.top, box.right)
            180 -> LensBox(w - box.right, h - box.bottom, w - box.left, h - box.top)
            270 -> LensBox(box.top, w - box.right, box.bottom, w - box.left)
            else -> box
        }
    }

    /** The scale `FILL_CENTER` applies to an [upright] picture inside a view of [viewWidth]×[viewHeight]. */
    fun fillScale(pane: LensPane, viewWidth: Float, viewHeight: Float): Float {
        if (pane.isEmpty || viewWidth <= 0f || viewHeight <= 0f) return 0f
        return max(viewWidth / pane.width, viewHeight / pane.height)
    }

    /** A box on the upright picture, mapped onto a view that fills its screen with the picture. */
    fun toView(box: LensBox, pane: LensPane, viewWidth: Float, viewHeight: Float): LensBox {
        val scale = fillScale(pane, viewWidth, viewHeight)
        if (scale <= 0f) return LensBox.EMPTY
        val offsetX = (viewWidth - pane.width * scale) / 2f
        val offsetY = (viewHeight - pane.height * scale) / 2f
        return LensBox(
            left = offsetX + box.left * scale,
            top = offsetY + box.top * scale,
            right = offsetX + box.right * scale,
            bottom = offsetY + box.bottom * scale,
        )
    }

    /**
     * A box on the raw buffer, all the way to the view: turn, then crop-scale. The pipeline that
     * feeds ML Kit does not need this (its boxes arrive upright), but the rule is the one the whole
     * overlay relies on, so both steps are exercised together.
     */
    fun bufferToView(
        box: LensBox,
        bufferWidth: Int,
        bufferHeight: Int,
        rotationDegrees: Int,
        viewWidth: Float,
        viewHeight: Float,
    ): LensBox = toView(
        rotateBox(box, bufferWidth, bufferHeight, rotationDegrees),
        upright(bufferWidth, bufferHeight, rotationDegrees),
        viewWidth,
        viewHeight,
    )

    /** The share of [box] that falls inside the view: 1 when it is wholly visible, 0 when cropped away. */
    fun visibleFraction(box: LensBox, viewWidth: Float, viewHeight: Float): Float {
        if (box.area <= 0f) return 0f
        val view = LensBox(0f, 0f, viewWidth, viewHeight)
        return box.overlapFraction(view)
    }
}
