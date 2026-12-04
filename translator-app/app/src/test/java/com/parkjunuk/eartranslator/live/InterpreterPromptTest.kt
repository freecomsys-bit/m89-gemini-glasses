package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.ListenLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The instruction is the app's whole behaviour in one string: if the model is not told to
 * translate and only translate, it answers the other person instead of interpreting them.
 */
class InterpreterPromptTest {

    /** The exact sentence the brief pins down. Any rewording here changes the app's behaviour. */
    private val expected =
        "You are a strict simultaneous interpreter. Translate everything you hear into natural " +
            "Korean immediately and concisely. NEVER answer questions, NEVER converse, NEVER add " +
            "greetings or explanations. Output ONLY the Korean translation."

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
    fun theFourChipsAreTheOnesTheBriefAsksFor() {
        assertEquals(
            listOf("자동(일/영/중)", "일본어", "영어", "중국어"),
            ListenLanguage.entries.map { it.chip },
        )
        // AUTO is the only chip without one fixed partner language.
        assertEquals(null, ListenLanguage.AUTO.partner)
        assertEquals(3, ListenLanguage.entries.count { it.partner != null })
    }
}
