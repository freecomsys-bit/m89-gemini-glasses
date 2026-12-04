package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.LanguageScript

/** Which ear one translated line is played into; [BOTH] is the ordinary one-phone interpreter. */
enum class EarChannel { BOTH, LEFT, RIGHT }

/**
 * Reads the writing system of a text, so the app — not the model — can decide which ear a
 * translation belongs to.
 *
 * A `[TO_L]` / `[TO_R]` tag in the instruction was the alternative and it is the worse one: a live
 * speech model can read a tag out loud, and then the person hears "[TO_L]" in the middle of their
 * sentence. The script of the text cannot be spoken by accident and is available on the very first
 * transcript fragment.
 *
 * Pure Kotlin on purpose: this is the part of the dual-ear mode a JVM unit test can pin down.
 */
object LanguageScripts {
    private fun isHangul(codePoint: Int): Boolean =
        codePoint in 0xAC00..0xD7A3 || // syllables
            codePoint in 0x1100..0x11FF || // jamo
            codePoint in 0x3130..0x318F || // compatibility jamo
            codePoint in 0xA960..0xA97F || // jamo extended-A
            codePoint in 0xD7B0..0xD7FF // jamo extended-B

    private fun isKana(codePoint: Int): Boolean =
        codePoint in 0x3040..0x30FF || // hiragana + katakara
            codePoint in 0x31F0..0x31FF || // katakana phonetic extensions
            codePoint in 0xFF66..0xFF9D // halfwidth katakana

    private fun isHan(codePoint: Int): Boolean =
        codePoint in 0x4E00..0x9FFF || // CJK unified ideographs
            codePoint in 0x3400..0x4DBF || // extension A
            codePoint in 0xF900..0xFAFF || // compatibility ideographs
            codePoint in 0x20000..0x2FA1F // extensions B–F

    private fun isLatin(codePoint: Int): Boolean =
        codePoint in 'A'.code..'Z'.code ||
            codePoint in 'a'.code..'z'.code ||
            codePoint in 0x00C0..0x024F // Latin-1 supplement and extended-A/B (ã, ñ, é …)

    /** Letters per script in [text]; spaces, digits and punctuation count for nothing. */
    fun counts(text: String): Map<LanguageScript, Int> {
        var hangul = 0
        var kana = 0
        var han = 0
        var latin = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            when {
                isHangul(codePoint) -> hangul++
                isKana(codePoint) -> kana++
                isHan(codePoint) -> han++
                isLatin(codePoint) -> latin++
            }
            index += Character.charCount(codePoint)
        }
        return mapOf(
            LanguageScript.HANGUL to hangul,
            LanguageScript.KANA to kana,
            LanguageScript.HAN to han,
            LanguageScript.LATIN to latin,
        )
    }

    /**
     * The script [text] is mostly written in, or null when it holds no letter at all.
     *
     * Kana wins over kanji (Japanese is written with kanji *and* kana), Hangul wins over the odd
     * Latin word inside a Korean sentence, and a text of only ideographs reads as Chinese — that
     * last one is only a guess, which [DualEarRouter] resolves against the two chosen languages.
     */
    fun dominant(text: String): LanguageScript? {
        val counts = counts(text)
        val hangul = counts.getValue(LanguageScript.HANGUL)
        val kana = counts.getValue(LanguageScript.KANA)
        val han = counts.getValue(LanguageScript.HAN)
        val latin = counts.getValue(LanguageScript.LATIN)
        return when {
            kana > 0 && kana >= hangul -> LanguageScript.KANA
            hangul > 0 && hangul >= han -> LanguageScript.HANGUL
            han > 0 -> LanguageScript.HAN
            latin > 0 -> LanguageScript.LATIN
            else -> null
        }
    }
}

/**
 * Decides, for each line of the 👥 동시대화통역 conversation, which ear it belongs to.
 *
 * Two people share the phone's single microphone and take turns: whoever speaks [left] language is
 * wearing L, and the translation of that sentence has to reach the other person in the R ear — and
 * the other way round. Both signals are used, because either can arrive first:
 *
 * - the **input transcript** (what the person just said) says who is speaking, which is the
 *   fallback whenever the translation itself is ambiguous;
 * - the **output transcript** (the translation) says which language it is written in, and that is
 *   the direct answer.
 *
 * No Android types, no threads of its own: [InterpreterAudioIo] calls it from the socket thread.
 */
class DualEarRouter(
    val left: ConversationLanguage,
    val right: ConversationLanguage,
) {
    /** The ear of the person who said the last thing the server transcribed. */
    @Volatile
    private var lastSpeaker: EarChannel? = null

    /** Which ear a language is spoken into (the ear of the person who speaks it). */
    fun channelOf(language: ConversationLanguage): EarChannel = when {
        left == right -> EarChannel.BOTH
        language == left -> EarChannel.LEFT
        language == right -> EarChannel.RIGHT
        // Same script on both sides (영어/필리핀어): the text alone cannot separate them.
        else -> EarChannel.BOTH
    }

    /**
     * Which ear the person who just spoke is wearing, read from their own words; null when the
     * text does not show it ([left] and [right] can share one script).
     */
    fun speakerChannel(text: String): EarChannel? {
        if (left == right) return null
        val script = LanguageScripts.dominant(text) ?: return null
        return sidesFor(script).singleOrNull()
    }

    /** Remembers the speaker side for the fallback; called with the growing input transcript. */
    fun noteSpeaker(text: String) {
        speakerChannel(text)?.let { lastSpeaker = it }
    }

    /** Forgets whose turn it was, when a turn ends or the session restarts. */
    fun reset() {
        lastSpeaker = null
    }

    /**
     * Which ear a translated line belongs to.
     *
     * A line whose language is clear goes to the side that speaks it. When it is not — English vs
     * Filipino share the Latin script, or a Japanese sentence happened to carry no kana — it goes
     * to the ear of the person who is *not* talking, which is who a translation is for.
     */
    fun translationChannel(text: String): EarChannel {
        if (left == right) return EarChannel.BOTH
        val script = LanguageScripts.dominant(text) ?: return fallbackChannel()
        return sidesFor(script).singleOrNull() ?: fallbackChannel()
    }

    /** The ear of the person who did not just speak; both ears while nobody has spoken yet. */
    fun fallbackChannel(): EarChannel = when (lastSpeaker) {
        EarChannel.LEFT -> EarChannel.RIGHT
        EarChannel.RIGHT -> EarChannel.LEFT
        else -> EarChannel.BOTH
    }

    /**
     * The sides whose language is written in [script]. Katakana-less Japanese is read as Chinese by
     * [LanguageScripts.dominant]; when the pair holds no Chinese at all that reading is redirected
     * to the Japanese side instead of being thrown away.
     */
    private fun sidesFor(script: LanguageScript): List<EarChannel> {
        val wanted = if (script == LanguageScript.HAN &&
            left.script != LanguageScript.HAN &&
            right.script != LanguageScript.HAN &&
            (left.script == LanguageScript.KANA || right.script == LanguageScript.KANA)
        ) {
            LanguageScript.KANA
        } else {
            script
        }
        return buildList {
            if (left.script == wanted) add(EarChannel.LEFT)
            if (right.script == wanted) add(EarChannel.RIGHT)
        }
    }
}
