package com.parkjunuk.eartranslator.live

import kotlin.math.abs
import kotlin.math.max

/**
 * Where the camera's picture has to stand in the viewfinder, as plain arithmetic.
 *
 * 1.0.13 shows a live camera preview before the picture is taken: the user frames the bottle, the
 * menu or the sign and only then presses the shutter. A `TextureView` draws a camera buffer that is
 * almost always landscape (1920×1080) into a portrait phone screen, so without correction the
 * preview is both turned by [rotationDegrees] and stretched. The view is laid out at the aspect of
 * the buffer and then turned by a `Modifier.rotate`, which needs exactly two numbers:
 * [rotationDegrees] and the pre-rotation size from [layout]. Both are functions of the sensor
 * orientation and the buffer size, so they are decided here — away from any camera handle — and
 * pinned by `PreviewGeometryTest`.
 *
 * Only the phone's back camera is used (the same one [SmartPhoneCamera] shoots with), so a preview
 * is never mirrored; [rotationDegrees] still names the front-camera rule for completeness.
 */
object PreviewGeometry {

    /** A quarter turn of the buffer, one of 0 · 90 · 180 · 270 (clockwise degrees). */
    fun rotationDegrees(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        frontFacing: Boolean = false,
    ): Int {
        val raw = if (frontFacing) {
            sensorOrientation + displayRotationDegrees
        } else {
            sensorOrientation - displayRotationDegrees
        }
        return ((raw % 360) + 360) % 360 / 90 * 90
    }

    /** The buffer's size once [rotationDegrees] is applied: a quarter turn swaps width and height. */
    fun rotatedSize(width: Int, height: Int, rotationDegrees: Int): Pair<Int, Int> =
        if (((rotationDegrees % 360) + 360) % 360 % 180 == 90) height to width else width to height

    /**
     * The size the preview view itself must measure before it is turned by [rotationDegrees], so
     * that afterwards it covers [viewWidth]×[viewHeight] completely and the camera's picture keeps
     * its own aspect ratio — a crop at the edges, never a stretched face or a squashed menu.
     *
     * `(0, 0)` means the numbers are not usable yet (the view or the buffer is not measured).
     */
    fun layout(
        viewWidth: Int,
        viewHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        rotationDegrees: Int,
    ): Pair<Float, Float> {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return 0f to 0f
        val (rotatedWidth, rotatedHeight) = rotatedSize(bufferWidth, bufferHeight, rotationDegrees)
        val scale = max(
            viewWidth.toFloat() / rotatedWidth,
            viewHeight.toFloat() / rotatedHeight,
        )
        return bufferWidth * scale to bufferHeight * scale
    }

    /**
     * How far a preview size is from the viewfinder's shape, smaller is better.
     *
     * The viewfinder is tall (a phone screen), every camera stream is wide, so the closest stream is
     * the one whose *turned* aspect ratio is nearest the view's — a 16:9 stream in a portrait
     * viewfinder crops the sides, a 4:3 one crops much more.
     */
    fun aspectScore(
        width: Int,
        height: Int,
        rotationDegrees: Int,
        viewAspectRatio: Float,
    ): Float {
        if (width <= 0 || height <= 0 || viewAspectRatio <= 0f) return Float.MAX_VALUE
        val (rotatedWidth, rotatedHeight) = rotatedSize(width, height, rotationDegrees)
        return abs(rotatedWidth.toFloat() / rotatedHeight - viewAspectRatio)
    }

    /**
     * The index of the camera stream to show in the viewfinder, or -1 when there is none.
     *
     * [widths] and [heights] are the parallel size lists of the camera's preview output. The stream
     * with the closest shape wins; between two equally shaped streams the smaller one wins, because
     * a preview is drawn 30–60 times a second and 720p already looks sharp full screen. Streams
     * narrower than [MIN_VIEWFINDER_WIDTH] are dropped unless nothing else is offered.
     */
    fun pickPreviewIndex(
        widths: List<Int>,
        heights: List<Int>,
        viewWidth: Int,
        viewHeight: Int,
        rotationDegrees: Int,
        minWidth: Int = MIN_VIEWFINDER_WIDTH,
    ): Int {
        if (widths.isEmpty() || widths.size != heights.size) return -1
        val viewAspect = if (viewWidth > 0 && viewHeight > 0) {
            viewWidth.toFloat() / viewHeight
        } else {
            9f / 16f
        }
        var best = -1
        var bestScore = Float.MAX_VALUE
        for (index in widths.indices) {
            val wideEnough = widths[index] >= minWidth
            val score = aspectScore(widths[index], heights[index], rotationDegrees, viewAspect) +
                (if (wideEnough) 0f else WIDE_PENALTY) +
                // A hair of width as the tie-break: two 16:9 streams are equally shaped, the smaller
                // one is cheaper per frame and this makes it win.
                widths[index] * WIDTH_TIE_BREAK
            // Strictly smaller wins.
            if (score < bestScore) {
                best = index
                bestScore = score
            }
        }
        return best
    }

    /** A stream below this width makes a full-screen viewfinder look soft. */
    const val MIN_VIEWFINDER_WIDTH = 640

    /** How much a too-narrow stream is pushed behind every wide one. */
    private const val WIDE_PENALTY = 100f

    /** Per-pixel tie-break, far smaller than any real aspect difference. */
    private const val WIDTH_TIE_BREAK = 1e-6f
}
