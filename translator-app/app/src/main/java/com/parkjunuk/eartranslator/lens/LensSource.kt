package com.parkjunuk.eartranslator.lens

/**
 * What the camera is pointed at, in the user's terms: the source language of the words on the sign,
 * the menu or the label.
 *
 * 1.0.17 has four choices on the lens screen — 일본어 · 영어 · 필핀어 · 언어 감지 — and the choice
 * survives a restart ([com.parkjunuk.eartranslator.prefs.EarPrefs.lensSource]). Chinese is not one of
 * them: the user asked for these four, and the other tabs keep their own five languages.
 *
 * [tag] is the BCP-47 code ML Kit's translation takes; [script] is the OCR model that reads it. The
 * Filipino model is the Latin one — ML Kit has no separate Tagalog OCR, and Tagalog is written in
 * Latin letters — while the translation is the real `tl` model (ML Kit lists Tagalog as `tl`).
 */
enum class LensSource(
    val label: String,
    val flag: String,
    /** The two-letter badge the lens screen shows for a detected language. */
    val badge: String,
    val tag: String?,
    val script: OcrScript,
) {
    JAPANESE("일본어", "🇯🇵", "JA", "ja", OcrScript.JAPANESE),
    ENGLISH("영어", "🇺🇸", "EN", "en", OcrScript.LATIN),
    FILIPINO("필리핀어", "🇵🇭", "TL", "tl", OcrScript.LATIN),
    AUTO("언어 감지", "🌐", "AUTO", null, OcrScript.LATIN);

    val chip: String get() = "$flag $label"

    /** True when the frame has to be read by both OCR models and the language identified. */
    val isAuto: Boolean get() = this == AUTO

    /** The scripts the OCR runs for this choice, in order. */
    fun scripts(): List<OcrScript> = if (isAuto) listOf(OcrScript.JAPANESE, OcrScript.LATIN) else listOf(script)

    companion object {
        /** The four chips, in the order the lens screen shows them. */
        val CHIPS: List<LensSource> = listOf(JAPANESE, ENGLISH, FILIPINO, AUTO)

        /** A stored name from the preferences, or 일본어 when there is none (a fresh install). */
        fun fromName(name: String?): LensSource =
            entries.firstOrNull { it.name == name } ?: JAPANESE
    }
}

/** Which OCR model reads a frame: Japanese script (kana + kanji), or the default Latin one. */
enum class OcrScript { LATIN, JAPANESE }

/**
 * The language ML Kit's identifier settled on for one frame, and how sure it was.
 *
 * [tag] is the BCP-47 code ("ja", "en", "tl", …), [confidence] the identifier's own value between
 * 0 and 1, and [badge] what the screen shows in the corner — `JA`, `EN`, `TL`, or the code in upper
 * case for a language the lens cannot translate to Korean.
 */
data class LensDetected(val tag: String, val confidence: Float) {
    val badge: String
        get() = when (tag.lowercase()) {
            "ja" -> "JA"
            "en" -> "EN"
            "tl", "fil" -> "TL"
            else -> tag.uppercase()
        }

    /**
     * Below this the identifier is guessing: a two-word sign in a mix of scripts. The overlay then
     * shows the original text only, as the user asked — a wrong translation is worse than none.
     */
    val isSure: Boolean get() = confidence >= MIN_CONFIDENCE

    companion object {
        const val MIN_CONFIDENCE = 0.55f

        /** ML Kit's identifier says "und" when it cannot tell; keep it used nowhere. */
        fun fromTag(tag: String, confidence: Float): LensDetected? {
            val cleaned = tag.trim().lowercase()
            if (cleaned.isBlank() || cleaned == "und" || cleaned == "unknown") return null
            return LensDetected(cleaned, confidence.coerceIn(0f, 1f))
        }
    }
}

/** One block ready to be drawn: the recognized text, its Korean (when translated), and its box. */
data class LensItem(
    val original: String,
    val translated: String?,
    val box: LensBox,
)

/**
 * One analyzed frame, in the upright picture's coordinates. The screen maps each box with
 * [LensGeometry.toView] against its own size, so a rotation or a window change needs no re-analysis.
 */
data class LensFrame(
    val width: Int,
    val height: Int,
    val items: List<LensItem>,
)
