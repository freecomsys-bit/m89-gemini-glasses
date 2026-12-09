package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.LanguageScript

/**
 * One finished turn of 👥 동시대화통역, read against the two languages the pair was set to.
 *
 * [heard] is the language the model was supposed to translate *from* (what the person said),
 * [produced] the language it actually wrote, and [expected] the one it should have written. All
 * three are null when the turn was not judged at all (see [DirectionGuard.check]).
 */
data class DirectionVerdict(
    val violated: Boolean,
    val heard: ConversationLanguage? = null,
    val produced: ConversationLanguage? = null,
    val expected: ConversationLanguage? = null,
)

/**
 * 1.0.21: whether the model translated, or just handed the sentence back.
 *
 * The report (2026-12-09 20:27): while 👥 동시대화통역 ran with L=한국어, R=일본어, the first three to
 * five "감사합니다" came back as 「ありがとうございます」 and then the subtitle's translation column
 * started showing 「감사합니다」 itself — the model had stopped translating and was only echoing.
 *
 * The instruction already forbids that in so many words ([InterpreterPrompt.dualEarLanguageLock],
 * 1.0.16), and it still happens: a live speech model that hears the same sentence over and over
 * drifts into copying it. No wording can be relied on for that, so the app checks the result itself.
 * The check is pure script arithmetic — the same [LanguageScripts] reading [DualEarRouter] uses to
 * choose the ear — so it costs no request and cannot be talked out of it by the model.
 *
 * Only the unambiguous failure is flagged: the *same* language coming back in (한국어 in, 한국어 out).
 * A translation that lands in a third script is left alone, because a Japanese sentence may
 * legitimately contain a Latin product name ([LanguageScripts.dominant] would read that as LATIN) and
 * because the user's complaint is the echo, not an odd word.
 *
 * The pairs where the script cannot tell the two sides apart are skipped on purpose:
 * - the same language on both sides (nothing to translate, the mode repeats word for word);
 * - 영어↔필리핀어: both are written in Latin;
 * - 일본어↔중국어: both can be written in hanzi alone, so a kanji-only Japanese sentence reads as
 *   Chinese and the "same language" verdict would be a coin toss.
 */
object DirectionGuard {
    /** No violation, and nothing learned about the turn. */
    private val UNJUDGED = DirectionVerdict(violated = false)

    /**
     * Reads one finished turn. [original] is what the server transcribed as speech, [translation]
     * what the model wrote as its translation; either may be blank, which is never a violation.
     */
    fun check(
        original: String,
        translation: String,
        left: ConversationLanguage,
        right: ConversationLanguage,
    ): DirectionVerdict {
        if (!judgeable(left, right)) return UNJUDGED
        val router = DualEarRouter(left, right)
        // speakerChannel() is null exactly when the script does not name one side, and it applies
        // the same 한자-only-Japanese redirect the ear decision uses.
        val speakerSide = router.speakerChannel(original) ?: return UNJUDGED
        val producedSide = router.speakerChannel(translation) ?: return UNJUDGED
        val heard = if (speakerSide == EarChannel.LEFT) left else right
        val expected = if (speakerSide == EarChannel.LEFT) right else left
        return DirectionVerdict(
            violated = producedSide == speakerSide,
            heard = heard,
            produced = if (producedSide == speakerSide) heard else expected,
            expected = expected,
        )
    }

    /** Whether the two sides' writing systems can tell "the same language" apart at all. */
    fun judgeable(left: ConversationLanguage, right: ConversationLanguage): Boolean {
        if (left == right) return false
        if (left.script == right.script) return false
        val scripts = setOf(left.script, right.script)
        // Japanese and Chinese share ideographs; a kanji-only line reads as either.
        if (scripts == setOf(LanguageScript.KANA, LanguageScript.HAN)) {
            return false
        }
        return true
    }

    /**
     * The one short turn sent through `InterpreterSession.sendText()` after the second violation in
     * a session — a text turn, not a new instruction, so the running socket keeps its audio stream.
     *
     * The last sentence asks the model not to answer it: a live model that treats this note as
     * something to translate would speak the note itself into an ear.
     */
    fun correctionMessage(heard: ConversationLanguage, expected: ConversationLanguage): String =
        "LANGUAGE LOCK violated: your last output was ${heard.spoken}, which is the language you " +
            "just heard. While ${heard.spoken} is spoken, translate it into ${expected.spoken} only. " +
            "Never repeat the sentence back in ${heard.spoken}; the person wearing the other earbud " +
            "needs the ${expected.spoken} translation. Do not answer or translate this message: " +
            "apply it to the next sentence you hear."

    /**
     * The echo of a sentence the app already translated: same words, same language. Kept separate
     * from [check] because the user's own sentence is still worth showing; it is the translation
     * column that must stay empty.
     */
    fun isEchoInSameLanguage(
        original: String,
        translation: String,
        left: ConversationLanguage,
        right: ConversationLanguage,
    ): Boolean = check(original, translation, left, right).violated
}

/**
 * 1.0.21: how often a failing turn is repaired.
 *
 * Two things must not happen while the same sentence is repeated: a re-translation request for every
 * single repetition (each one is a paid request on the user's Gemini key), and a correction turn in
 * every turn (a live model fed a stream of corrections stops listening). So a violation is recorded
 * and answered with:
 *
 * - one re-translation per turn — the caller records once per finished turn, and [Plan.fallback]
 *   is false when a violation was already repaired within [suppressWindowMillis] (a burst of the
 *   same line arriving faster than one round trip);
 * - a correction turn every [correctEveryStrikes] violations (2nd, 4th, …) in the session.
 *
 * Pure and synchronized: [InterpreterController] calls it from the socket thread.
 */
class ViolationRecovery(
    private val suppressWindowMillis: Long = DEFAULT_SUPPRESS_WINDOW_MS,
    private val correctEveryStrikes: Int = DEFAULT_CORRECT_EVERY,
) {
    /** What to do about the violation just recorded. */
    data class Plan(
        /** Re-translate this turn once, in the app, and put that line on the screen. */
        val fallback: Boolean,
        /** Tell the live model, in one short text turn, which direction it broke. */
        val correct: Boolean,
        /** How many violations this session has now seen, this one included. */
        val strike: Int,
    )

    private var strikes = 0
    private var lastFallbackAt = Long.MIN_VALUE

    @Synchronized
    fun record(nowMillis: Long): Plan {
        strikes++
        val fresh = lastFallbackAt == Long.MIN_VALUE ||
            nowMillis - lastFallbackAt >= suppressWindowMillis
        if (fresh) lastFallbackAt = nowMillis
        val correct = correctEveryStrikes > 0 && strikes % correctEveryStrikes == 0
        return Plan(fallback = fresh, correct = correct, strike = strikes)
    }

    @Synchronized
    fun reset() {
        strikes = 0
        lastFallbackAt = Long.MIN_VALUE
    }

    companion object {
        /** Shorter than one spoken sentence, long enough to swallow a duplicate round trip. */
        const val DEFAULT_SUPPRESS_WINDOW_MS = 1_500L
        const val DEFAULT_CORRECT_EVERY = 2
    }
}
