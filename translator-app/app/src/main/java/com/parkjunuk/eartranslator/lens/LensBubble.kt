package com.parkjunuk.eartranslator.lens

/**
 * Where a Korean translation is drawn when it does not fit inside the box of the words it replaces.
 *
 * 1.0.18 shrank every line to the box and ended it with `…` — the user saw `ベビース / ターと…`. The
 * fix is the one Google Translate's camera uses: the translation goes in a bubble just under the
 * box (above it when there is no room below), full width if it needs it, and no ellipsis at all.
 *
 * Pure arithmetic, checked on the JVM with [LensBubbleTest].
 */
data class LensBubbleRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
}

object LensBubble {

    /**
     * The bubble for a translation of [textWidth]×[textHeight] belonging to [box].
     *
     * It stays inside the box when the text fits there ([fits]). Otherwise it is placed below the
     * box, and above it when the bottom of the screen would cut it; the edges are pulled inside the
     * view so the text never leaves the screen.
     */
    fun place(
        box: LensBox,
        textWidth: Float,
        textHeight: Float,
        viewWidth: Float,
        viewHeight: Float,
        padding: Float,
        gap: Float = 4f,
    ): LensBubbleRect {
        val width = (textWidth + padding * 2)
            .coerceAtMost((viewWidth - 8f).coerceAtLeast(1f))
        val height = (textHeight + padding * 2).coerceAtMost((viewHeight - 8f).coerceAtLeast(1f))
        val fits = textWidth <= box.width * 1.12f && textHeight <= box.height * 1.6f
        val left = if (fits) {
            box.left - padding
        } else {
            box.left.coerceIn(4f, (viewWidth - width - 4f).coerceAtLeast(4f))
        }
        val top = if (fits) {
            box.top - padding
        } else {
            val below = box.bottom + gap
            if (below + height <= viewHeight - 4f) {
                below
            } else {
                (box.top - gap - height).coerceAtLeast(4f)
            }
        }
        return LensBubbleRect(
            left = left.coerceIn(4f - padding, (viewWidth - width - 4f).coerceAtLeast(4f)),
            top = top.coerceIn(0f, (viewHeight - height - 4f).coerceAtLeast(0f)),
            width = width,
            height = height,
        )
    }
}
