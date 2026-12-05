package com.parkjunuk.eartranslator.live

/**
 * How large a phone photo is kept and how hard it is compressed — the numbers 1.0.14 changed.
 *
 * 1.0.5–1.0.13 handed the model a 1024 px JPEG at quality 88. That is enough to say "this is a
 * bottle", but the user held it over a medicine bottle and asked for the small print: at 1024 px a
 * 줄글 label, a menu's prices or a sign's fine line comes out as a grey smear. The picture kept on
 * the phone (최근 사진) and the one read by 🔍 정밀 사진 분석 are now 1920 px at quality 92, which
 * is roughly 3.5× the pixels and keeps the strokes of Korean and Japanese glyphs separate.
 *
 * The one place a smaller copy still matters is the live socket: 📸 sends the picture as one base64
 * frame to Gemini Live or OpenAI Realtime, and a slow mobile connection should not wait on a
 * megabyte before the AI starts answering. A picture over [LIVE_MAX_BYTES] therefore travels as a
 * [LIVE_MAX_DIMENSION] px / quality [LIVE_JPEG_QUALITY] copy while the sharp original stays on the
 * phone and is what 🔍 reads. The rule is plain arithmetic, so `PhotoQualityTest` pins it without a
 * camera.
 */
object PhotoQuality {

    /** The long side of the picture kept for 최근 사진 and read by 🔍 정밀 사진 분석. */
    const val MAX_DIMENSION = 1920

    /** JPEG quality of that picture: high enough that a glyph stroke stays a stroke. */
    const val JPEG_QUALITY = 92

    /** The most a 📸 picture may weigh before the live session gets a smaller copy. */
    const val LIVE_MAX_BYTES = 900_000

    /** The long side and the quality of that copy. */
    const val LIVE_MAX_DIMENSION = 1280
    const val LIVE_JPEG_QUALITY = 85

    /**
     * [width]×[height] scaled so its long side is at most [maxDimension], keeping the aspect ratio.
     *
     * A picture already small enough is returned unchanged — never upscaled, because enlarging a
     * 640 px photo only makes it softer. `(0, 0)` means the numbers are not usable.
     */
    fun fit(width: Int, height: Int, maxDimension: Int = MAX_DIMENSION): Pair<Int, Int> {
        if (width <= 0 || height <= 0 || maxDimension <= 0) return 0 to 0
        val longSide = maxOf(width, height)
        if (longSide <= maxDimension) return width to height
        val ratio = maxDimension.toFloat() / longSide
        return (width * ratio).toInt().coerceAtLeast(1) to
            (height * ratio).toInt().coerceAtLeast(1)
    }

    /** Whether a 📸 picture of [byteCount] bytes has to travel to the live session as a smaller copy. */
    fun needsLiveCopy(byteCount: Int): Boolean = byteCount > LIVE_MAX_BYTES
}
