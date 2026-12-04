package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import com.parkjunuk.eartranslator.prefs.PartnerLanguage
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
            "speaker - or is not meaningful speech in Japanese, English, Mandarin Chinese or " +
            "Filipino, do not translate, do not reply and stay completely silent: no text, no audio. " +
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
        assertTrue(InterpreterPrompt.languageRule(ListenLanguage.FILIPINO).contains("Filipino"))
        assertTrue(InterpreterPrompt.languageRule(ListenLanguage.FILIPINO).contains("Tagalog"))
    }

    @Test
    fun automaticModeLetsTheModelIdentifyTheLanguageAndStillTranslateIntoKorean() {
        val rule = InterpreterPrompt.languageRule(ListenLanguage.AUTO)
        assertTrue(rule.contains("Japanese"))
        assertTrue(rule.contains("English"))
        assertTrue(rule.contains("Mandarin Chinese"))
        assertTrue(rule.contains("Filipino"))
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
    fun theFiveChipsAreTheOnesTheBriefAsksFor() {
        assertEquals(
            listOf("자동(일/영/중/필)", "일본어", "영어", "중국어", "필리핀어"),
            ListenLanguage.entries.map { it.chip },
        )
        // AUTO is the only chip without one fixed partner language.
        assertEquals(null, ListenLanguage.AUTO.partner)
        assertEquals(4, ListenLanguage.entries.count { it.partner != null })
    }

    @Test
    fun filipinoIsAFullPartnerLanguageWithItsOwnSpeechTags() {
        val filipino = PartnerLanguage.FILIPINO
        assertEquals("필리핀어", filipino.label)
        assertEquals("Filipino (Tagalog)", filipino.spoken)
        // Android engines spell it fil-PH, older ones tl-PH, and the English voice is the last
        // resort so the partner still hears the sentence out loud.
        assertEquals(listOf("fil-PH", "tl-PH", "en-US"), filipino.ttsTags)
        assertEquals("tl", filipino.apiCode)
        assertEquals(ListenLanguage.FILIPINO, ListenLanguage.entries.first { it.partner == filipino })
    }

    @Test
    fun thePttChipsAreEnglishJapaneseChineseFilipino() {
        assertEquals(
            listOf(
                PartnerLanguage.ENGLISH,
                PartnerLanguage.JAPANESE,
                PartnerLanguage.CHINESE,
                PartnerLanguage.FILIPINO,
            ),
            PartnerLanguage.PTT_CHIPS,
        )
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
    fun theAssistantIsToldToSearchInsteadOfDenyingRealTimeAccess() {
        // The exact complaint 1.0.3 fixes: "실시간 데이터베이스 접근 권한이 없어 알려줄 수 없다".
        val assistant = InterpreterPrompt.ASSISTANT
        assertTrue(assistant.contains("search tool"))
        assertTrue(assistant.contains("weather"))
        assertTrue(assistant.contains("news"))
        assertTrue(assistant.contains("exchange rates"))
        assertTrue(assistant.contains("stock prices"))
        assertTrue(assistant.contains("Never say you cannot access real-time data"))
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

    // ── 1.0.4: the 👥 동시대화통역 instruction ──────────────────────────────

    @Test
    fun theDualEarInstructionNamesEachEarAndItsLanguage() {
        val text = InterpreterPrompt.dualEarInstruction(
            ConversationLanguage.KOREAN,
            ConversationLanguage.JAPANESE,
        )
        assertTrue(text.contains("LEFT earbud (L) speaks Korean"))
        assertTrue(text.contains("RIGHT earbud (R) speaks Japanese"))
    }

    @Test
    fun eachDirectionIsTranslatedIntoTheOtherLanguageOnly() {
        val text = InterpreterPrompt.dualEarInstruction(
            ConversationLanguage.KOREAN,
            ConversationLanguage.JAPANESE,
        )
        // Korean in → Japanese out, played into the RIGHT ear.
        assertTrue(
            text.contains(
                "While Korean is spoken, translate it immediately and ONLY into Japanese: " +
                    "that translation is played into the RIGHT ear.",
            ),
        )
        // Japanese in → Korean out, played into the LEFT ear.
        assertTrue(
            text.contains(
                "While Japanese is spoken, translate it immediately and ONLY into Korean: " +
                    "that translation is played into the LEFT ear.",
            ),
        )
        assertTrue(text.contains("Never translate into any other language"))
    }

    @Test
    fun theDualEarModeNeverAnswersAndNeverFillsTheSilence() {
        val text = InterpreterPrompt.dualEarInstruction(
            ConversationLanguage.KOREAN,
            ConversationLanguage.ENGLISH,
        )
        assertTrue(text.contains("NEVER answer questions"))
        assertTrue(text.contains("NEVER converse"))
        assertTrue(text.contains("output ONLY the translation"))
        assertTrue(text.contains("대기 중입니다"))
        assertTrue(text.contains("기다리는 중"))
        assertTrue(text.endsWith("silence is the only correct output."))
    }

    @Test
    fun theDualEarModeDoesNotAskForADirectionTagThatCouldBeReadOutLoud() {
        val text = InterpreterPrompt.dualEarInstruction(
            ConversationLanguage.KOREAN,
            ConversationLanguage.ENGLISH,
        )
        // The tag exists only as a thing the model is told NOT to say: the app reads the script.
        assertTrue(text.contains("never speak or write a tag such as [TO_L] or [TO_R]"))
        assertTrue(text.contains("the app decides the ear from the language of your text"))
    }

    @Test
    fun theDualEarModeKeepsTheModelFromTranslatingItsOwnVoice() {
        val text = InterpreterPrompt.dualEarInstruction(
            ConversationLanguage.KOREAN,
            ConversationLanguage.ENGLISH,
        )
        assertTrue(text.contains("Never translate your own voice coming back from the earbuds"))
    }

    @Test
    fun theDualEarInstructionIsNotTheKoreanEchoRule() {
        // Korean is a language one of the two people may speak here, so the interpreter's
        // "Korean is always my own echo, stay silent" sentence must not be in this instruction.
        val text = InterpreterPrompt.dualEarInstruction(
            ConversationLanguage.KOREAN,
            ConversationLanguage.ENGLISH,
        )
        assertEquals(false, text.startsWith(InterpreterPrompt.STRICT))
        assertEquals(false, text.contains("If what you hear is Korean"))
    }

    @Test
    fun theDualEarInstructionFollowsTheTwoChosenLanguages() {
        val koreanEnglish = InterpreterPrompt.systemInstruction(
            AssistantMode.DUAL_EAR,
            ListenLanguage.AUTO,
            ConversationLanguage.KOREAN,
            ConversationLanguage.ENGLISH,
        )
        val filipinoChinese = InterpreterPrompt.systemInstruction(
            AssistantMode.DUAL_EAR,
            ListenLanguage.AUTO,
            ConversationLanguage.FILIPINO,
            ConversationLanguage.CHINESE,
        )
        assertEquals(
            InterpreterPrompt.dualEarInstruction(ConversationLanguage.KOREAN, ConversationLanguage.ENGLISH),
            koreanEnglish,
        )
        assertTrue(filipinoChinese.contains("LEFT earbud (L) speaks Filipino (Tagalog)"))
        assertTrue(filipinoChinese.contains("RIGHT earbud (R) speaks Mandarin Chinese"))
        assertTrue(filipinoChinese.contains("ONLY into Filipino"))
    }

    @Test
    fun theTwoOtherModesIgnoreTheEarbudLanguages() {
        assertEquals(
            InterpreterPrompt.systemInstruction(ListenLanguage.AUTO),
            InterpreterPrompt.systemInstruction(
                AssistantMode.INTERPRET,
                ListenLanguage.AUTO,
                ConversationLanguage.JAPANESE,
                ConversationLanguage.CHINESE,
            ),
        )
        assertEquals(
            InterpreterPrompt.ASSISTANT,
            InterpreterPrompt.systemInstruction(
                AssistantMode.ASSISTANT,
                ListenLanguage.AUTO,
                ConversationLanguage.JAPANESE,
                ConversationLanguage.CHINESE,
            ),
        )
    }

    @Test
    fun theSameLanguageOnBothSidesStillGetsAnInstructionThatMakesSense() {
        val text = InterpreterPrompt.dualEarInstruction(
            ConversationLanguage.ENGLISH,
            ConversationLanguage.ENGLISH,
        )
        assertTrue(text.contains("Both people in this conversation speak English"))
        assertTrue(text.contains("NEVER answer questions"))
    }
}
