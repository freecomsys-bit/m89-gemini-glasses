package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode

/**
 * Keeps the app's own noise out of the subtitle list.
 *
 * Even with the echo gate and the silence rule there are two things the server can still hand the
 * screen: the model's guidance filler ("대기 중입니다", "기다리는 중") and a turn whose "original"
 * is Korean because the phone microphone picked up the app's own Korean playback. Neither is a
 * translation, and both are what the user saw as an endless loop of captions in 1.0.0.
 *
 * All of that is about the interpreter. In the AI 비서 mode Korean is the conversation itself — my
 * question and the answer — so the Korean-echo rules are switched off there, while the echo gate
 * in [InterpreterAudioIo] keeps working exactly as before.
 *
 * 1.0.4's 👥 동시대화통역 is the same case for the same reason: one of the two people may be
 * speaking Korean, so a Korean "original" is a real line of the conversation and cannot be thrown
 * away as echo. The echo gate still does the work that matters there — the microphone is closed
 * while a translation plays.
 */
object CaptionFilter {
    /** Filler the model must never speak; the list also guards the screen if it does. */
    private val FILLER_KEYS = listOf(
        "대기중입니다", "대기중이에요", "대기중이야", "대기중", "대기",
        "기다리는중입니다", "기다리는중이에요", "기다리는중", "기다리고있습니다", "기다리고있어요",
        "기다립니다",
        "듣고있습니다", "듣고있어요", "듣는중",
        "번역대기중", "번역중입니다",
        // Phrases like "기다려 주세요" / "말씀해 주세요" are left out on purpose: they are also
        // what a partner's "please wait" or "please tell me" translates to.
        "listening", "iamlistening", "waiting", "iamwaiting", "standby",
    )

    /** Filler as the model tends to write it, longest first so a prefix strip cannot stop short. */
    private val STRIPPABLE = FILLER_KEYS.sortedByDescending { it.length }

    /** "…", "·", "---" and the like: nothing was said. */
    private val PUNCTUATION = Regex("[^0-9A-Za-z가-힣ㄱ-ㅎㅏ-ㅣぁ-ゟ゠-ヿ一-龥]")

    /** Letters that count when deciding whether a sentence is Korean. */
    private val LETTERS = Regex("[0-9A-Za-z가-힣ㄱ-ㅎㅏ-ㅣぁ-ゟ゠-ヿ一-龥]")
    private val HANGUL = Regex("[가-힣ㄱ-ㅎㅏ-ㅣ]")

    fun normalize(text: String): String = PUNCTUATION.replace(text.lowercase(), "")

    /** True when the whole text is one of the model's "I am listening" phrases, or nothing. */
    fun isFiller(text: String): Boolean {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return true
        var rest = normalized
        var stripped = true
        while (stripped && rest.isNotEmpty()) {
            stripped = false
            for (key in STRIPPABLE) {
                if (rest.startsWith(key)) {
                    rest = rest.removePrefix(key)
                    stripped = true
                    break
                }
            }
        }
        return rest.isEmpty()
    }

    /** Mostly Hangul letters: the app never translates Korean, so this is its own playback. */
    fun isMostlyKorean(text: String): Boolean {
        val letters = LETTERS.findAll(text).count()
        if (letters == 0) return false
        val hangul = HANGUL.findAll(text).count()
        return hangul * 2 >= letters
    }

    /**
     * Whether one finished turn should stay off the screen. [original] is what the server heard,
     * [translation] the Korean it produced; either may be blank.
     */
    fun shouldDrop(
        original: String,
        translation: String,
        mode: AssistantMode = AssistantMode.INTERPRET,
    ): Boolean {
        val heard = original.trim()
        val korean = translation.trim()
        if (heard.isEmpty() && korean.isEmpty()) return true
        // AI 비서: my Korean question and its Korean answer are the point, not an echo.
        // 👥 동시대화통역: either of the two people may be speaking Korean, so the same holds.
        if (mode != AssistantMode.INTERPRET) return false
        if (korean.isEmpty()) {
            // No translation at all: a Korean "original" is the app hearing itself, and a filler
            // original is the model clearing its throat.
            return isMostlyKorean(heard) || isFiller(heard)
        }
        val koreanIsFiller = isFiller(korean)
        if (koreanIsFiller && (heard.isEmpty() || isFiller(heard))) return true
        // Korean in, Korean out with the same words is the speaker's own voice coming back.
        if (isMostlyKorean(heard) && normalize(heard) == normalize(korean)) return true
        return false
    }

    /**
     * Whether a fragment of what the server heard should stay off the live row. The interpreter
     * hides its own Korean playback and filler; the assistant shows everything I said.
     */
    fun hideOriginal(fragment: String, mode: AssistantMode): Boolean =
        mode == AssistantMode.INTERPRET && (isMostlyKorean(fragment) || isFiller(fragment))

    /**
     * Same for the Korean side: only the interpreter's "I am listening" filler is hidden.
     *
     * 1.0.4's 👥 동시대화통역 hides the filler as well — it is noise in either person's ear — while
     * the Korean-echo rule above stays off, because a Korean line is a real utterance there.
     */
    fun hideTranslation(fragment: String, mode: AssistantMode): Boolean =
        mode != AssistantMode.ASSISTANT && isFiller(fragment)
}
