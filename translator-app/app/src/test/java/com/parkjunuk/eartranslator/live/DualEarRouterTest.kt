package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.LanguageScript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The 👥 동시대화통역 ear decision.
 *
 * The model is never asked to tag its output (`[TO_L]` / `[TO_R]`), because a live speech model can
 * read a tag out loud; the app reads the script of the translation instead. These tests pin that
 * reading: which script a sentence is in, and which ear that script belongs to for a given pair of
 * languages.
 */
class DualEarRouterTest {

    // ── what script is this text? ────────────────────────────────────────────

    @Test
    fun eachLanguageIsReadInItsOwnScript() {
        assertEquals(LanguageScript.HANGUL, LanguageScripts.dominant("안녕하세요, 반갑습니다"))
        assertEquals(LanguageScript.KANA, LanguageScripts.dominant("こんにちは、よろしくお願いします"))
        assertEquals(LanguageScript.HAN, LanguageScripts.dominant("你好，很高兴认识你"))
        assertEquals(LanguageScript.LATIN, LanguageScripts.dominant("Nice to meet you"))
        assertEquals(LanguageScript.LATIN, LanguageScripts.dominant("Kumusta ka, kaibigan"))
    }

    @Test
    fun japaneseWithKanjiIsStillJapaneseBecauseOfItsKana() {
        // 「今日はいい天気ですね」 is mostly ideographs; the kana is what identifies it.
        assertEquals(LanguageScript.KANA, LanguageScripts.dominant("今日はいい天気ですね"))
    }

    @Test
    fun aNumberOrAPunctuationMarkDoesNotOutvoteTheSentence() {
        assertEquals(LanguageScript.HANGUL, LanguageScripts.dominant("3시에 만나요"))
        assertEquals(LanguageScript.LATIN, LanguageScripts.dominant("OK 3"))
    }

    @Test
    fun aTextWithoutAnyLetterHasNoScript() {
        assertNull(LanguageScripts.dominant(""))
        assertNull(LanguageScripts.dominant("123 456 … ---"))
        assertEquals(0, LanguageScripts.counts("123").values.sum())
    }

    // ── which ear does that script belong to? ────────────────────────────────

    @Test
    fun koreanAndEnglishGoToTheirOwnEars() {
        val router = DualEarRouter(ConversationLanguage.KOREAN, ConversationLanguage.ENGLISH)
        assertEquals(EarChannel.LEFT, router.translationChannel("안녕하세요"))
        assertEquals(EarChannel.RIGHT, router.translationChannel("Hello, how are you?"))
    }

    @Test
    fun koreanAndJapaneseGoToTheirOwnEars() {
        val router = DualEarRouter(ConversationLanguage.KOREAN, ConversationLanguage.JAPANESE)
        assertEquals(EarChannel.LEFT, router.translationChannel("네, 알겠습니다"))
        assertEquals(EarChannel.RIGHT, router.translationChannel("はい、わかりました"))
    }

    @Test
    fun koreanAndChineseGoToTheirOwnEars() {
        val router = DualEarRouter(ConversationLanguage.KOREAN, ConversationLanguage.CHINESE)
        assertEquals(EarChannel.LEFT, router.translationChannel("감사합니다"))
        assertEquals(EarChannel.RIGHT, router.translationChannel("谢谢"))
    }

    @Test
    fun theSidesAreNotFixedToKoreanOnTheLeft() {
        // L = Japanese, R = Korean: the same two languages, the opposite ears.
        val router = DualEarRouter(ConversationLanguage.JAPANESE, ConversationLanguage.KOREAN)
        assertEquals(EarChannel.LEFT, router.translationChannel("こんにちは"))
        assertEquals(EarChannel.RIGHT, router.translationChannel("안녕하세요"))
    }

    @Test
    fun aJapaneseSentenceWithNoKanaStillReachesTheJapaneseEar() {
        // 「東京駅」 alone reads as Chinese ideographs; with no Chinese in the pair it must still be
        // the Japanese side, or the R ear would hear nothing at all.
        val router = DualEarRouter(ConversationLanguage.KOREAN, ConversationLanguage.JAPANESE)
        assertEquals(EarChannel.RIGHT, router.translationChannel("東京駅"))
    }

    @Test
    fun withChineseInThePairIdeographsAreChinese() {
        val router = DualEarRouter(ConversationLanguage.JAPANESE, ConversationLanguage.CHINESE)
        assertEquals(EarChannel.RIGHT, router.translationChannel("東京駅"))
        assertEquals(EarChannel.LEFT, router.translationChannel("こんにちは"))
    }

    @Test
    fun englishAndFilipinoShareAScriptSoTheTextCannotDecideAlone() {
        val router = DualEarRouter(ConversationLanguage.ENGLISH, ConversationLanguage.FILIPINO)
        // Nobody has spoken yet: both ears is the honest answer, not a guess at one of them.
        assertEquals(EarChannel.BOTH, router.translationChannel("Hello, how are you?"))
    }

    @Test
    fun theEarOfThePersonWhoJustSpokeIsTheFallbackForAnUndecidableLine() {
        val router = DualEarRouter(ConversationLanguage.KOREAN, ConversationLanguage.ENGLISH)
        // Nobody has spoken yet: both ears is the honest answer, not a guess at one of them.
        assertEquals(EarChannel.BOTH, router.fallbackChannel())
        // The Korean speaker talked, so a line nobody can read goes to the other person.
        router.noteSpeaker("오늘 날씨가 좋네요")
        assertEquals(EarChannel.LEFT, router.speakerChannel("오늘 날씨가 좋네요"))
        assertEquals(EarChannel.RIGHT, router.fallbackChannel())
        assertEquals(EarChannel.RIGHT, router.translationChannel("…"))
        assertEquals(EarChannel.RIGHT, router.fallbackChannel())
        // A new session starts with nobody having spoken.
        router.reset()
        assertEquals(EarChannel.BOTH, router.fallbackChannel())
    }

    @Test
    fun englishAndFilipinoStayUndecidedAndUseTheTurnInstead() {
        val router = DualEarRouter(ConversationLanguage.ENGLISH, ConversationLanguage.FILIPINO)
        // Both are written in Latin letters, so the text alone cannot say which ear it is.
        assertEquals(EarChannel.BOTH, router.translationChannel("Hello, how are you?"))
        // Neither can the speaker be told apart, so the turn says nothing either.
        assertNull(router.speakerChannel("Mabuhay"))
    }

    @Test
    fun theSpeakerIsReadFromTheirOwnWords() {
        val router = DualEarRouter(ConversationLanguage.KOREAN, ConversationLanguage.JAPANESE)
        assertEquals(EarChannel.LEFT, router.speakerChannel("오늘 날씨가 좋네요"))
        assertEquals(EarChannel.RIGHT, router.speakerChannel("今日はいい天気ですね"))
        assertNull(router.speakerChannel("12345"))
    }

    @Test
    fun aBlankOrUnknownTranslationFallsBackInsteadOfGuessingAnEar() {
        val router = DualEarRouter(ConversationLanguage.KOREAN, ConversationLanguage.ENGLISH)
        assertEquals(EarChannel.BOTH, router.translationChannel(""))
        assertEquals(EarChannel.BOTH, router.translationChannel("…"))
    }

    @Test
    fun theSameLanguageOnBothSidesPlaysInBothEars() {
        val router = DualEarRouter(ConversationLanguage.KOREAN, ConversationLanguage.KOREAN)
        assertEquals(EarChannel.BOTH, router.channelOf(ConversationLanguage.KOREAN))
        assertEquals(EarChannel.BOTH, router.translationChannel("안녕하세요"))
        assertNull(router.speakerChannel("안녕하세요"))
    }

    // ── the menu and the five chips ──────────────────────────────────────────

    @Test
    fun theFiveAllLanguagesAndTheTwoDefaultSidesAreTheBriefs() {
        assertEquals(
            listOf("한국어", "영어", "일본어", "중국어", "필리핀어"),
            ConversationLanguage.entries.map { it.label },
        )
        // The defaults parked in EarPrefs: L = Korean, R = English.
        assertEquals(ConversationLanguage.KOREAN, ConversationLanguage.valueOf("KOREAN"))
        assertEquals(ConversationLanguage.ENGLISH, ConversationLanguage.valueOf("ENGLISH"))
        assertEquals(LanguageScript.LATIN, ConversationLanguage.FILIPINO.script)
        assertEquals(listOf("fil-PH", "tl-PH", "en-US"), ConversationLanguage.FILIPINO.ttsTags)
    }

    @Test
    fun theModeMenuHasThreeTabsWithTheDualEarOneInTheMiddle() {
        assertEquals(
            listOf(
                AssistantMode.INTERPRET,
                AssistantMode.DUAL_EAR,
                AssistantMode.ASSISTANT,
            ),
            AssistantMode.entries.toList(),
        )
        assertEquals("동시대화통역", AssistantMode.DUAL_EAR.label)
        assertEquals("👥", AssistantMode.DUAL_EAR.emoji)
    }
}
