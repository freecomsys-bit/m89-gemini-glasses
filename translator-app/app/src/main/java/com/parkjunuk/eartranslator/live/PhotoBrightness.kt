package com.parkjunuk.eartranslator.live

import kotlin.math.roundToInt

/**
 * How bright a captured frame actually is, and whether it is worth keeping.
 *
 * 1.0.8 was reported with a `최근 사진` thumbnail that was a solid black rectangle while the room was
 * lit: the camera had been shot before auto-exposure raised the sensor gain, so the JPEG carried
 * nothing but noise floor. The fix in [SmartPhoneCamera] waits for real preview frames first, and
 * this is the last guard behind it — a frame whose average luminance is under [NEARLY_BLACK_LUMA]
 * of 255 is treated as a failed exposure, never as a dark room, and is shot once more.
 *
 * Kept as plain arithmetic on ARGB pixels (no `Bitmap`, no Android) so the decision itself is
 * covered by a JVM unit test; [SmartPhoneCamera] only supplies the sampled pixels.
 */
object PhotoBrightness {
    /** Average luminance (0..255) under which a frame is unusable: 5 of 255 is a black rectangle. */
    const val NEARLY_BLACK_LUMA = 5.0

    /** Rec. 601 luma of one ARGB pixel: what a compressed JPEG of a black frame still averages near 0. */
    fun luma(argb: Int): Double {
        val red = (argb shr 16) and 0xFF
        val green = (argb shr 8) and 0xFF
        val blue = argb and 0xFF
        return 0.299 * red + 0.587 * green + 0.114 * blue
    }

    /** The mean luma of [pixels], 0.0 for no pixels at all. */
    fun averageLuminance(pixels: IntArray): Double {
        if (pixels.isEmpty()) return 0.0
        var sum = 0.0
        for (pixel in pixels) sum += luma(pixel)
        return sum / pixels.size
    }

    /**
     * True when the frame must be shot again. `null` means the JPEG could not even be sampled, and
     * that is not a dark-frame verdict: a retake would only repeat whatever broke the decode.
     */
    fun needsRetake(averageLuminance: Double?): Boolean =
        averageLuminance != null && averageLuminance < NEARLY_BLACK_LUMA

    /** Convenience for a pixel array: the [needsRetake] verdict of its average luminance. */
    fun isNearlyBlack(pixels: IntArray): Boolean =
        pixels.isEmpty() || needsRetake(averageLuminance(pixels))

    /** A whole number of 0..255 for logs and tests. */
    fun roundedLuminance(pixels: IntArray): Int =
        averageLuminance(pixels).roundToInt().coerceIn(0, 255)
}
