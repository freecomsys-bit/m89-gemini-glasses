package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The instruction is the app's whole behaviour in one string: if the model is not told to
 * translate and only translate, it answers the other person instead of interpreting them.
 * 1.0.1 also pins the silence rule, which is what stops the model from translating its own Korean
 * playback and from filling the gap with "대기 중입니다" / "기다리는 중".
 */
class InterpreterPromptTest {

    /** The exact sentence the brief pins down. Any rewording here changes the app's behaviour. */
    private val expected =
        "You are a strict simultaneous interpreter. Translate everything you hear into natural " +
            "Korean immediately and concisely. NEVER answer questions, NEVER converse, NEVER add " +
            "greetings or explanations. Output ONLY the Korean translation. " +
            "If what you hear is Korean - including your own voice coming back from the phone " +
            "speaker - or is not meaningful speech in Japanese, English or Mandarin Chinese, do " +
            "not translate, do not reply and stay completely silent: no text, no audio. " +
            "NEVER say or write filler such as \"대기 중입니다\", \"기다리는 중\", \"listening\" or " +
            "\"I am waiting\". When there is nothing to translate, silence is the only correct output."

    @Test
    fun strictPromptIsWordForWordTheBriefsSentence() {
        assertEquals(expected, InterpreterPrompt.STRICT)
    }

    @Test
    fun everyModeStartsWithTheStrictRule() {
        ListenLanguage.entries.forEach { language ->
            val instruction = InterpreterPrompt.systemInstruction(language)
            assertTrue("${language.name} must open with the strict rule", instruction.startsWith(expected))
        }
    }

    @Test
    fun koreanInputIsNeverTranslatedOrAnswered() {
        ListenLanguage.entries.forEach { language ->
            val instruction = InterpreterPrompt.systemInstruction(language)
            assertTrue(
                "${language.name} must name Korean as input to ignore",
                instruction.contains("If what you hear is Korean"),
            )
            assertTrue(
                "${language.name} must demand silence for it",
                instruction.contains("stay completely silent"),
            )
            assertTrue(
                "${language.name} must end with the silence rule",
                instruction.endsWith(InterpreterPrompt.SILENCE_RULE),
            )
            // 1.0.0's rule ("output it unchanged") is exactly what echoed Korean back out.
            assertFalse(
                "${language.name} must not echo Korean unchanged",
                instruction.contains("unchanged"),
            )
        }
    }

    @Test
    fun theListeningFillersAreNamedSoTheModelNeverSaysThem() {
        val instruction = InterpreterPrompt.STRICT
        assertTrue(instruction.contains("대기 중입니다"))
        assertTrue(instruction.contains("기다리는 중"))
        assertTrue(instruction.contains("silence is the only correct output"))
    }

    @Test
    fun eachFixedLanguageSaysWhichLanguageTheSpeakerUses() {
        assertTrue(InterpreterPrompt.languageRule(ListenLanguage.JAPANESE).contains("Japanese"))
        assertTrue(InterpreterPrompt.languageRule(ListenLanguage.ENGLISH).contains("English"))
        assertTrue(InterpreterPrompt.languageRule(ListenLanguage.CHINESE).contains("Mandarin Chinese"))
    }

    @Test
    fun automaticModeLetsTheModelIdentifyTheLanguageAndStillTranslateIntoKorean() {
        val rule = InterpreterPrompt.languageRule(ListenLanguage.AUTO)
        assertTrue(rule.contains("Japanese"))
        assertTrue(rule.contains("English"))
        assertTrue(rule.contains("Mandarin Chinese"))
        assertTrue(rule.contains("into Korean"))
        // Nothing about answering: the automatic choice must not invite conversation either.
        assertTrue(!rule.contains("answer", ignoreCase = true))
    }

    @Test
    fun theInstructionAlwaysNamesKoreanAsTheOutput() {
        ListenLanguage.entries.forEach { language ->
            assertTrue(
                "${language.name} must output Korean",
                InterpreterPrompt.systemInstruction(language).contains("Korean"),
            )
        }
    }

    @Test
    fun theShortInstructionKeepsBothTheStrictRuleAndTheSilenceRule() {
        ListenLanguage.entries.forEach { language ->
            val short = InterpreterPrompt.shortInstruction(language)
            assertTrue(short.startsWith(expected))
            assertTrue(short.endsWith(InterpreterPrompt.SILENCE_RULE))
        }
    }

    @Test
    fun theFourChipsAreTheOnesTheBriefAsksFor() {
        assertEquals(
            listOf("자동(일/영/중)", "일본어", "영어", "중국어"),
            ListenLanguage.entries.map { it.chip },
        )
        // AUTO is the only chip without one fixed partner language.
        assertEquals(null, ListenLanguage.AUTO.partner)
        assertEquals(3, ListenLanguage.entries.count { it.partner != null })
    }

    // ── 1.0.2: the AI 비서 instruction ────────────────────────────────────────

    @Test
    fun theAssistantInstructionIsTheSentenceTheBriefAsksFor() {
        assertTrue(
            InterpreterPrompt.ASSISTANT.startsWith(
                "You are a helpful, smart Korean voice AI assistant.",
            ),
        )
        assertTrue(InterpreterPrompt.ASSISTANT.contains("Answer the user's questions"))
        assertTrue(InterpreterPrompt.ASSISTANT.contains("in Korean"))
    }

    @Test
    fun theAssistantAnswersInsteadOfTranslatingAndStillNeverFillsSilence() {
        assertTrue(InterpreterPrompt.ASSISTANT.contains("never translate"))
        // An assistant that announces itself is exactly the noise 1.0.1 removed.
        assertTrue(InterpreterPrompt.ASSISTANT.contains("Never announce that you are listening"))
        assertTrue(InterpreterPrompt.ASSISTANT.contains("stay silent"))
    }

    @Test
    fun theAssistantModeDoesNotAskForSilenceOnKorean() {
        // The interpreter's whole rule must not leak into the assistant: there, Korean is the
        // conversation, not the app's own echo.
        assertFalse(InterpreterPrompt.ASSISTANT.contains("If what you hear is Korean"))
        assertFalse(InterpreterPrompt.ASSISTANT.contains("Korean input is never translated"))
        assertFalse(InterpreterPrompt.ASSISTANT.contains("strict simultaneous interpreter"))
    }

    @Test
    fun theAssistantInstructionIsTheSameWhateverThePartnerLanguage() {
        ListenLanguage.entries.forEach { language ->
            assertEquals(
                InterpreterPrompt.ASSISTANT,
                InterpreterPrompt.systemInstruction(AssistantMode.ASSISTANT, language),
            )
        }
    }

    @Test
    fun theInterpreterModeKeepsTheStrictInstructionUnchanged() {
        ListenLanguage.entries.forEach { language ->
            assertEquals(
                InterpreterPrompt.systemInstruction(language),
                InterpreterPrompt.systemInstruction(AssistantMode.INTERPRET, language),
            )
        }
    }
}
