package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What must never reach the subtitle list: the model's "I am listening" filler and the user's own
 * Korean coming back through the microphone. What must still reach it: a real translation.
 */
class CaptionFilterTest {

    @Test
    fun theFillerTheUserSawIsRecognised() {
        assertTrue(CaptionFilter.isFiller("대기 중입니다"))
        assertTrue(CaptionFilter.isFiller("대기 중입니다."))
        assertTrue(CaptionFilter.isFiller("기다리는 중"))
        assertTrue(CaptionFilter.isFiller("기다리는 중…"))
        assertTrue(CaptionFilter.isFiller("(기다리는 중)"))
        assertTrue(CaptionFilter.isFiller("듣고 있어요"))
        assertTrue(CaptionFilter.isFiller("대기 중입니다. 듣고 있어요."))
        assertTrue(CaptionFilter.isFiller("Listening..."))
        assertTrue(CaptionFilter.isFiller("   "))
        assertTrue(CaptionFilter.isFiller("…"))
    }

    @Test
    fun aRealTranslationIsNotFiller() {
        assertFalse(CaptionFilter.isFiller("도쿄역은 어디에 있나요?"))
        assertFalse(CaptionFilter.isFiller("기다려 주세요"))  // "please wait" is something the partner says
        assertFalse(CaptionFilter.isFiller("말씀해 주셔서 감사합니다"))
        assertFalse(CaptionFilter.isFiller("내일 세 시에 만나요"))
    }

    @Test
    fun koreanInputIsDetectedAsTheAppsOwnPlayback() {
        assertTrue(CaptionFilter.isMostlyKorean("대기 중입니다"))
        assertTrue(CaptionFilter.isMostlyKorean("안녕하세요, 만나서 반갑습니다"))
        assertFalse(CaptionFilter.isMostlyKorean("東京はどこですか"))
        assertFalse(CaptionFilter.isMostlyKorean("Where is the station?"))
        assertFalse(CaptionFilter.isMostlyKorean(""))
    }

    @Test
    fun fillerTurnsAreDropped() {
        assertTrue(CaptionFilter.shouldDrop("대기 중입니다", "대기 중입니다"))
        assertTrue(CaptionFilter.shouldDrop("", "기다리는 중"))
        assertTrue(CaptionFilter.shouldDrop("기다리는 중", ""))
        assertTrue(CaptionFilter.shouldDrop("", ""))
    }

    @Test
    fun theUsersOwnKoreanRepeatedBackIsDropped() {
        // The loop as it appeared: the model heard the app's Korean and "translated" it to itself.
        assertTrue(CaptionFilter.shouldDrop("오늘 날씨가 좋네요", "오늘 날씨가 좋네요"))
        assertTrue(CaptionFilter.shouldDrop("오늘 날씨가 좋네요", ""))
    }

    @Test
    fun aRealTranslationKeepsItsCaption() {
        assertFalse(CaptionFilter.shouldDrop("東京はどこですか", "도쿄는 어디에 있나요?"))
        assertFalse(CaptionFilter.shouldDrop("Where is the station?", "역이 어디에 있나요?"))
        assertFalse(CaptionFilter.shouldDrop("", "안녕하세요"))
    }

    // ── 1.0.2: the AI 비서 mode keeps the Korean conversation ─────────────────

    @Test
    fun theAssistantKeepsMyKoreanQuestionAndItsKoreanAnswer() {
        // In the assistant Korean IS the conversation; the interpreter's Korean-echo rule must not
        // hide it.
        assertFalse(
            CaptionFilter.shouldDrop(
                "오늘 날씨 어때?",
                "오늘은 맑고 최고 7도라고 합니다.",
                AssistantMode.ASSISTANT,
            ),
        )
        assertFalse(CaptionFilter.shouldDrop("오늘 날씨 어때?", "", AssistantMode.ASSISTANT))
        assertFalse(CaptionFilter.shouldDrop("", "안녕하세요! 무엇을 도와드릴까요?", AssistantMode.ASSISTANT))
    }

    @Test
    fun theAssistantNeverHidesAFragmentOfWhatIOrItSaid() {
        assertFalse(CaptionFilter.hideOriginal("오늘 날씨 어때?", AssistantMode.ASSISTANT))
        assertFalse(CaptionFilter.hideTranslation("듣고 있어요", AssistantMode.ASSISTANT))
        // The interpreter still drops its own Korean playback and its filler.
        assertTrue(CaptionFilter.hideOriginal("오늘 날씨가 좋네요", AssistantMode.INTERPRET))
        assertTrue(CaptionFilter.hideTranslation("대기 중입니다", AssistantMode.INTERPRET))
        assertFalse(CaptionFilter.hideOriginal("東京はどこですか", AssistantMode.INTERPRET))
    }

    @Test
    fun anEmptyTurnIsDroppedInBothModes() {
        assertTrue(CaptionFilter.shouldDrop("", "", AssistantMode.ASSISTANT))
        assertTrue(CaptionFilter.shouldDrop("  ", "  ", AssistantMode.INTERPRET))
    }

    // ── 1.0.4: 👥 동시대화통역 keeps both people's lines ───────────────────

    @Test
    fun theDualEarModeKeepsAKoreanSentenceAndItsOtherLanguageTranslation() {
        // One of the two people is the Korean speaker here, so neither side is "the app's echo".
        assertFalse(
            CaptionFilter.shouldDrop(
                "오늘 날씨가 좋네요",
                "The weather is nice today.",
                AssistantMode.DUAL_EAR,
            ),
        )
        assertFalse(
            CaptionFilter.shouldDrop("今日はいい天気ですね", "오늘 날씨가 좋네요", AssistantMode.DUAL_EAR),
        )
    }

    @Test
    fun theDualEarModeStillHidesTheListeningFiller() {
        assertTrue(CaptionFilter.hideTranslation("대기 중입니다", AssistantMode.DUAL_EAR))
        assertFalse(CaptionFilter.hideTranslation("Hello", AssistantMode.DUAL_EAR))
        // A Korean utterance is not hidden as the app's own playback in this mode.
        assertFalse(CaptionFilter.hideOriginal("오늘 날씨가 좋네요", AssistantMode.DUAL_EAR))
    }

    @Test
    fun theDualEarModeKeepsAKoreanSentenceWithNoTranslation() {
        // 반대편 언어로 번역되기 전에는 자막이 비어 있을 뿐, 원문을 숨기지 않는다.
        assertFalse(CaptionFilter.shouldDrop("오늘 날씨가 좋네요", "", AssistantMode.DUAL_EAR))
    }
}
