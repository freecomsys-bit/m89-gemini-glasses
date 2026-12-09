package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.21: the 👥 동시대화통역 turn that came back untranslated.
 *
 * The report (2026-12-09 20:27): with L=한국어, R=일본어, "감사합니다" was translated three to five
 * times and then the translation column started showing 「감사합니다」 itself. The instruction already
 * forbids it (1.0.16's LANGUAGE LOCK), so 1.0.21 reads the model's own output instead and these tests
 * pin that reading, the repair budget and the correction turn.
 */
class DirectionGuardTest {

    private val ko = ConversationLanguage.KOREAN
    private val ja = ConversationLanguage.JAPANESE
    private val en = ConversationLanguage.ENGLISH
    private val fil = ConversationLanguage.FILIPINO
    private val zh = ConversationLanguage.CHINESE

    // ── the failure the user reported ────────────────────────────────────────

    @Test
    fun theSameSentenceComingBackInKoreanIsAViolation() {
        val verdict = DirectionGuard.check("감사합니다", "감사합니다", ko, ja)
        assertTrue(verdict.violated)
        assertEquals(ko, verdict.heard)
        assertEquals(ja, verdict.expected)
    }

    @Test
    fun aRealJapaneseTranslationIsNotAViolation() {
        val verdict = DirectionGuard.check("감사합니다", "ありがとうございます", ko, ja)
        assertFalse(verdict.violated)
        assertEquals(ko, verdict.heard)
        assertEquals(ja, verdict.expected)
    }

    @Test
    fun theSameRuleHoldsWithTheLanguagesTheOtherWayRound() {
        // Japanese in, Korean out: the Korean side of the pair must be judged the same way.
        assertFalse(DirectionGuard.check("ありがとうございます", "감사합니다", ja, ko).violated)
        assertTrue(DirectionGuard.check("ありがとうございます", "ありがとうございます", ja, ko).violated)
    }

    @Test
    fun everyKoreanPairFlagsTheEchoAndAcceptsTheTranslation() {
        val translations = mapOf(
            ConversationLanguage.JAPANESE to "ありがとうございます",
            ConversationLanguage.ENGLISH to "Thank you very much",
            ConversationLanguage.CHINESE to "谢谢您",
            ConversationLanguage.FILIPINO to "Maraming salamat po",
        )
        translations.forEach { (partner, translated) ->
            val pair = "Korean -> ${partner.name}"
            assertFalse(pair, DirectionGuard.check("감사합니다", translated, ko, partner).violated)
            assertTrue(pair, DirectionGuard.check("감사합니다", "감사합니다", ko, partner).violated)
            // And the reverse direction of the same pair.
            assertTrue(pair, DirectionGuard.check(translated, translated, partner, ko).violated)
            assertFalse(pair, DirectionGuard.check(translated, "감사합니다", partner, ko).violated)
        }
    }

    @Test
    fun anEmptyOrMissingSideIsNotAViolation() {
        assertFalse(DirectionGuard.check("", "", ko, ja).violated)
        assertFalse(DirectionGuard.check("감사합니다", "", ko, ja).violated)
        assertFalse(DirectionGuard.check("", "감사합니다", ko, ja).violated)
        // Punctuation and numbers name no language.
        assertFalse(DirectionGuard.check("감사합니다", "…", ko, ja).violated)
    }

    // ── no false positives where the script cannot tell the sides apart ──────

    @Test
    fun englishAndFilipinoAreNeverJudgedFromTheScript() {
        // Both are written in Latin, so a Tagalog answer and an English echo read the same. The
        // check stays out of the way rather than accusing a good translation.
        assertFalse(DirectionGuard.judgeable(en, fil))
        assertFalse(DirectionGuard.check("Thank you", "Thank you", en, fil).violated)
        assertFalse(DirectionGuard.check("Salamat", "Salamat", fil, en).violated)
    }

    @Test
    fun japaneseAndChineseAreNeverJudgedFromTheScript() {
        // A kanji-only Japanese sentence reads as Chinese, so "same language" would be a coin toss.
        assertFalse(DirectionGuard.judgeable(ja, zh))
        assertFalse(DirectionGuard.check("今日はいい天気ですね", "今日はいい天気ですね", ja, zh).violated)
    }

    @Test
    fun theSameLanguageOnBothSidesIsNotJudged() {
        assertFalse(DirectionGuard.judgeable(ko, ko))
        assertFalse(DirectionGuard.check("감사합니다", "감사합니다", ko, ko).violated)
    }

    @Test
    fun aThirdScriptInTheTranslationIsLeftAlone() {
        // A Japanese translation may legitimately carry a Latin product name; it is not the echo the
        // user reported, and 1.0.21 does not touch it.
        val verdict = DirectionGuard.check("아이폰 주세요", "iPhone kudasai", ko, ja)
        assertFalse(verdict.violated)
        assertNull(verdict.produced)
    }

    @Test
    fun kanjiOnlyJapaneseInputStillFindsTheJapaneseSide() {
        // The 한자 → 가나 redirect DualEarRouter already uses for the ear decision.
        val verdict = DirectionGuard.check("東京駅", "도쿄역", ja, ko)
        assertFalse(verdict.violated)
        assertEquals(ja, verdict.heard)
        assertEquals(ko, verdict.expected)
        assertTrue(DirectionGuard.check("東京駅", "東京駅", ja, ko).violated)
    }

    // ── the correction turn ─────────────────────────────────────────────────

    @Test
    fun theCorrectionNamesBothLanguagesOfThePair() {
        val message = DirectionGuard.correctionMessage(ko, ja)
        assertTrue(message.startsWith("LANGUAGE LOCK violated"))
        assertTrue(message.contains("your last output was Korean"))
        assertTrue(message.contains("translate it into Japanese only"))
        // The model must not treat the note itself as something to translate into an ear.
        assertTrue(message.contains("Do not answer or translate this message"))

        val reverse = DirectionGuard.correctionMessage(ja, ko)
        assertTrue(reverse.contains("your last output was Japanese"))
        assertTrue(reverse.contains("translate it into Korean only"))
    }

    @Test
    fun theCorrectionIsBuiltForEveryPairNotJustKoreanJapanese() {
        ConversationLanguage.entries.forEach { heard ->
            ConversationLanguage.entries.filter { it != heard }.forEach { expected ->
                val message = DirectionGuard.correctionMessage(heard, expected)
                assertTrue(
                    "${heard.name}->${expected.name}",
                    message.contains("translate it into ${expected.spoken} only"),
                )
                assertTrue(
                    "${heard.name}->${expected.name}",
                    message.contains("your last output was ${heard.spoken}"),
                )
            }
        }
    }

    // ── how often the repair runs ───────────────────────────────────────────

    @Test
    fun theFirstViolationIsReTranslatedButDoesNotCorrectTheSessionYet() {
        val recovery = ViolationRecovery()
        val plan = recovery.record(nowMillis = 10_000L)
        assertTrue(plan.fallback)
        assertFalse(plan.correct)
        assertEquals(1, plan.strike)
    }

    @Test
    fun theSecondViolationSendsTheCorrectionTurn() {
        val recovery = ViolationRecovery()
        recovery.record(nowMillis = 10_000L)
        val second = recovery.record(nowMillis = 20_000L)
        assertTrue(second.fallback)
        assertTrue(second.correct)
        assertEquals(2, second.strike)
        // …and not again on the third, which keeps a live model from being corrected every turn.
        val third = recovery.record(nowMillis = 30_000L)
        assertFalse(third.correct)
        assertTrue(third.fallback)
    }

    @Test
    fun aBurstOfTheSameLineIsNotReTranslatedTwice() {
        val recovery = ViolationRecovery(suppressWindowMillis = 1_500L)
        assertTrue(recovery.record(nowMillis = 10_000L).fallback)
        // A duplicate round trip 400 ms later: the line is already being repaired.
        assertFalse(recovery.record(nowMillis = 10_400L).fallback)
        // A new sentence after the window is translated again — a repetition is not throttled away.
        assertTrue(recovery.record(nowMillis = 12_000L).fallback)
    }

    @Test
    fun aNewSessionStartsFromZero() {
        val recovery = ViolationRecovery()
        recovery.record(nowMillis = 10_000L)
        recovery.record(nowMillis = 20_000L)
        recovery.reset()
        val afterRestart = recovery.record(nowMillis = 30_000L)
        assertEquals(1, afterRestart.strike)
        assertFalse(afterRestart.correct)
        assertTrue(afterRestart.fallback)
    }

    // ── the instruction says the same thing ─────────────────────────────────

    @Test
    fun everyDualEarInstructionNamesTheRepetitionHabit() {
        val pairs = ConversationLanguage.entries.flatMap { left ->
            ConversationLanguage.entries.filter { it != left }.map { left to it }
        }
        pairs.forEach { (left, right) ->
            val text = InterpreterPrompt.dualEarInstruction(left, right)
            assertTrue(
                "${left.name}->${right.name} must name repeated sentences",
                text.contains(InterpreterPrompt.REPEAT_RULE),
            )
        }
        // The one-language shape repeats word for word, and still must not drift into the input.
        assertTrue(
            InterpreterPrompt.dualEarInstruction(en, en).contains(InterpreterPrompt.REPEAT_RULE),
        )
    }

    @Test
    fun theRepetitionRuleDoesNotMoveTheLockOutOfItsPlace() {
        val lock = InterpreterPrompt.dualEarLanguageLock(ko, ja)
        val text = InterpreterPrompt.dualEarInstruction(ko, ja)
        assertTrue(text.startsWith(lock))
        // The closing lock is still the second-to-last rule, with only the filler line after it.
        val closing = text.substring(text.lastIndexOf(lock) + lock.length).trim()
        assertTrue(closing.startsWith("NEVER say or write filler"))
        assertTrue(text.endsWith("silence is the only correct output."))
    }

    @Test
    fun theRepeatRuleSaysWhatToDoRatherThanJustWhatNotToDo() {
        assertTrue(InterpreterPrompt.REPEAT_RULE.contains("translate every repetition exactly"))
        assertTrue(InterpreterPrompt.REPEAT_RULE.contains("never imitate, copy or repeat"))
        // The one-way interpreter and the assistant do not get it: they have no second language.
        assertFalse(InterpreterPrompt.ASSISTANT.contains(InterpreterPrompt.REPEAT_RULE))
    }
}
