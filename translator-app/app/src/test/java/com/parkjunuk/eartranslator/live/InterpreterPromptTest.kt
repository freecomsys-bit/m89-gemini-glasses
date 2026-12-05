package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import com.parkjunuk.eartranslator.prefs.PartnerLanguage
import com.parkjunuk.eartranslator.prefs.SituationPreset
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
            InterpreterPrompt.NOISE_RULE + " " +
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

    // ── 1.0.12: noise is not a word, and the situation is a word choice ───────

    @Test
    fun theNoiseRuleIsTheSentenceTheBriefPinsDown() {
        val rule = InterpreterPrompt.NOISE_RULE
        assertTrue(rule.startsWith("If the audio is background noise, breathing, coughing, short filler sounds"))
        assertTrue(rule.contains("DO NOT guess or invent words"))
        assertTrue(rule.contains("stay completely silent (no text, no audio)"))
        assertTrue(rule.contains("Never hallucinate phrases."))
        // The exact wording the brief gave, so a rewording is caught here.
        assertEquals(
            "If the audio is background noise, breathing, coughing, short filler sounds, or " +
                "unclear/unintelligible fragments, DO NOT guess or invent words — stay completely " +
                "silent (no text, no audio). Never hallucinate phrases.",
            rule,
        )
    }

    @Test
    fun everyInterpreterInstructionCarriesTheNoiseRule() {
        // The invented sentence came from audio that was never words, so the rule must reach the
        // live session in all three interpreter shapes: one-way, dual-ear, and the short form.
        ListenLanguage.entries.forEach { language ->
            assertTrue(InterpreterPrompt.systemInstruction(language).contains(InterpreterPrompt.NOISE_RULE))
            assertTrue(InterpreterPrompt.shortInstruction(language).contains(InterpreterPrompt.NOISE_RULE))
        }
        assertTrue(
            InterpreterPrompt.dualEarInstruction(
                ConversationLanguage.KOREAN,
                ConversationLanguage.JAPANESE,
            ).contains(InterpreterPrompt.NOISE_RULE),
        )
    }

    @Test
    fun theAssistantModeKeepsItsOwnInstructionWithoutTheInterpreterNoiseRule() {
        // The assistant answers me; a rule about translating silence does not belong there.
        assertFalse(InterpreterPrompt.ASSISTANT.contains(InterpreterPrompt.NOISE_RULE))
    }

    @Test
    fun theGeneralSituationAddsNothingAtAll() {
        // An upgraded app must behave exactly as 1.0.11 did until a chip is tapped.
        ListenLanguage.entries.forEach { language ->
            assertEquals("", InterpreterPrompt.contextHint(SituationPreset.GENERAL))
            assertEquals(
                InterpreterPrompt.systemInstruction(language),
                InterpreterPrompt.systemInstruction(language, SituationPreset.GENERAL),
            )
        }
    }

    @Test
    fun eachSituationAddsItsOwnSentenceWithoutBreakingTheClosingRule() {
        listOf(
            SituationPreset.TRAVEL,
            SituationPreset.RESTAURANT,
            SituationPreset.SHOPPING,
        ).forEach { situation ->
            val instruction = InterpreterPrompt.systemInstruction(ListenLanguage.JAPANESE, situation)
            assertTrue("${situation.name} must add its context", instruction.contains(situation.hint))
            // The model reads the silence rule last, whatever the context is.
            assertTrue("${situation.name} must keep the closing rule", instruction.endsWith(InterpreterPrompt.SILENCE_RULE))
            // And it must still be the strict interpreter, not a chat about the venue.
            assertTrue(instruction.startsWith(InterpreterPrompt.STRICT))
            // The context never licenses guessing.
            assertTrue(instruction.contains("never"))
        }
        assertTrue(InterpreterPrompt.contextHint(SituationPreset.RESTAURANT).contains("restaurant or cafe"))
        assertTrue(InterpreterPrompt.contextHint(SituationPreset.TRAVEL).contains("airport"))
        assertTrue(InterpreterPrompt.contextHint(SituationPreset.SHOPPING).contains("duty free"))
    }

    @Test
    fun theDualEarModeAlsoTakesTheSituation() {
        val withContext = InterpreterPrompt.dualEarInstruction(
            ConversationLanguage.KOREAN,
            ConversationLanguage.ENGLISH,
            SituationPreset.RESTAURANT,
        )
        assertTrue(withContext.contains(SituationPreset.RESTAURANT.hint))
        assertTrue(withContext.endsWith("silence is the only correct output."))
        val sameLanguage = InterpreterPrompt.dualEarInstruction(
            ConversationLanguage.ENGLISH,
            ConversationLanguage.ENGLISH,
            SituationPreset.SHOPPING,
        )
        assertTrue(sameLanguage.contains(SituationPreset.SHOPPING.hint))
    }

    @Test
    fun theModeOverloadPassesTheSituationToTheModeThatUsesIt() {
        assertEquals(
            InterpreterPrompt.dualEarInstruction(
                ConversationLanguage.KOREAN,
                ConversationLanguage.ENGLISH,
                SituationPreset.TRAVEL,
            ),
            InterpreterPrompt.systemInstruction(
                mode = AssistantMode.DUAL_EAR,
                listen = ListenLanguage.AUTO,
                left = ConversationLanguage.KOREAN,
                right = ConversationLanguage.ENGLISH,
                situation = SituationPreset.TRAVEL,
            ),
        )
        assertEquals(
            InterpreterPrompt.systemInstruction(ListenLanguage.AUTO, SituationPreset.SHOPPING),
            InterpreterPrompt.systemInstruction(
                mode = AssistantMode.INTERPRET,
                listen = ListenLanguage.AUTO,
                situation = SituationPreset.SHOPPING,
            ),
        )
    }

    @Test
    fun theSituationChipsAreTheFourTheBriefAsksFor() {
        assertEquals(
            listOf("일반", "여행·공항", "식당·카페", "쇼핑·면세"),
            SituationPreset.entries.map { it.label },
        )
        assertEquals(
            listOf("💬 일반", "✈️ 여행", "🍽️ 식당", "🛍️ 쇼핑"),
            SituationPreset.entries.map { it.chip },
        )
        assertEquals("일반", SituationPreset.GENERAL.short)
        assertEquals(SituationPreset.GENERAL, SituationPreset.entries.first())
        // The short names keep four chips on one row.
        assertTrue(SituationPreset.entries.all { it.short.length <= 3 })
    }

    @Test
    fun everySituationButGeneralExplainsItselfInBothLanguages() {
        SituationPreset.entries.forEach { situation ->
            if (situation == SituationPreset.GENERAL) {
                assertEquals("", situation.hint)
                assertEquals("", situation.koHint)
            } else {
                assertTrue("${situation.name} needs an English hint", situation.hint.startsWith("Context: "))
                assertTrue("${situation.name} needs a Korean hint", situation.koHint.startsWith("상황: "))
                // Both warn against inventing what was not heard: the whole point of the upgrade.
                assertTrue(situation.hint.contains("never"))
                assertTrue(situation.koHint.contains("들리지 않은"))
            }
        }
    }

    // ── 1.0.16: the language lock that opens and closes 동시대화통역 ──────────

    /** Every ordered pair of two different languages: 5 × 4 = 20 directions. */
    private val everyLanguagePair: List<Pair<ConversationLanguage, ConversationLanguage>> =
        ConversationLanguage.entries.flatMap { left ->
            ConversationLanguage.entries.filter { it != left }.map { left to it }
        }

    @Test
    fun theLockForbidsTheLanguageJustHeardAndAllowsOnlyItsOpposite() {
        // The failure the user reported: the model answers or repeats in the language it heard.
        // The lock must name both directions of every pair, so no pair is left without a rule.
        assertEquals(20, everyLanguagePair.size)
        everyLanguagePair.forEach { (left, right) ->
            val lock = InterpreterPrompt.dualEarLanguageLock(left, right)
            val pair = "${left.name}->${right.name}"
            assertTrue(pair, lock.startsWith("LANGUAGE LOCK"))
            // Input left → right only, and the reverse.
            assertTrue(
                "$pair must translate ${left.spoken} into ${right.spoken} only",
                lock.contains("${left.spoken} input → ${right.spoken} output ONLY"),
            )
            assertTrue(
                "$pair must translate ${right.spoken} into ${left.spoken} only",
                lock.contains("${right.spoken} input → ${left.spoken} output ONLY"),
            )
            // Speaking or answering in the language that was just heard is banned outright.
            assertTrue(
                "$pair must forbid ${left.spoken} output after ${left.spoken} input",
                lock.contains("while ${left.spoken} is spoken, any ${left.spoken} output is forbidden"),
            )
            assertTrue(
                "$pair must forbid ${right.spoken} output after ${right.spoken} input",
                lock.contains("while ${right.spoken} is spoken, any ${right.spoken} output is forbidden"),
            )
        }
    }

    @Test
    fun theLockPinsTheFourPairsTheBriefNames() {
        // Korean against each partner language, in both speaker orders.
        listOf(
            ConversationLanguage.JAPANESE,
            ConversationLanguage.ENGLISH,
            ConversationLanguage.CHINESE,
            ConversationLanguage.FILIPINO,
        ).forEach { partner ->
            val koreanFirst = InterpreterPrompt.dualEarLanguageLock(ConversationLanguage.KOREAN, partner)
            assertTrue(koreanFirst.contains("Korean input → ${partner.spoken} output ONLY"))
            assertTrue(koreanFirst.contains("${partner.spoken} input → Korean output ONLY"))
            val koreanSecond = InterpreterPrompt.dualEarLanguageLock(partner, ConversationLanguage.KOREAN)
            assertTrue(koreanSecond.contains("${partner.spoken} input → Korean output ONLY"))
            assertTrue(koreanSecond.contains("Korean input → ${partner.spoken} output ONLY"))
        }
    }

    @Test
    fun theLockStopsAssistantLikeAnswersAndThePreviousTurnsLanguage() {
        val lock = InterpreterPrompt.dualEarLanguageLock(
            ConversationLanguage.KOREAN,
            ConversationLanguage.JAPANESE,
        )
        // A question, a greeting or a request is still only translated.
        assertTrue(lock.contains("question, a greeting or a request"))
        assertTrue(lock.contains("never answer it like an AI assistant"))
        // The next turn's output language depends on the sentence just heard, not the last one.
        assertTrue(lock.contains("never follow the language of the previous turn"))
        assertTrue(lock.contains("output only the translation of the sentence you just heard, in the opposite language"))
    }

    @Test
    fun everyLanguagePairGetsTheLockAtTheVeryFrontOfTheInstruction() {
        everyLanguagePair.forEach { (left, right) ->
            val lock = InterpreterPrompt.dualEarLanguageLock(left, right)
            val text = InterpreterPrompt.dualEarInstruction(left, right)
            assertTrue(
                "${left.name}->${right.name} must open with the lock",
                text.startsWith(lock),
            )
            // The lock leads; the role sentence follows it rather than being replaced.
            assertTrue(
                "${left.name}->${right.name} must still state the role",
                text.contains("You are a strict two-way simultaneous interpreter"),
            )
        }
    }

    @Test
    fun everyLanguagePairRepeatsTheLockAtTheEndJustBeforeTheNoFillerRule() {
        everyLanguagePair.forEach { (left, right) ->
            val lock = InterpreterPrompt.dualEarLanguageLock(left, right)
            val text = InterpreterPrompt.dualEarInstruction(left, right)
            val last = text.lastIndexOf(lock)
            assertTrue(
                "${left.name}->${right.name} must repeat the lock at the end",
                last > 0,
            )
            val closing = text.substring(last + lock.length).trim()
            assertTrue(
                "${left.name}->${right.name} must keep the filler rule after the lock",
                closing.startsWith("NEVER say or write filler"),
            )
            assertTrue(
                "${left.name}->${right.name} must end with the silence rule",
                text.endsWith("silence is the only correct output."),
            )
        }
    }

    @Test
    fun theSituationAndTheModeOverloadKeepTheLockAtBothEnds() {
        val left = ConversationLanguage.KOREAN
        val right = ConversationLanguage.ENGLISH
        val lock = InterpreterPrompt.dualEarLanguageLock(left, right)
        SituationPreset.entries.forEach { situation ->
            val text = InterpreterPrompt.dualEarInstruction(left, right, situation)
            assertTrue("${situation.name} must still open with the lock", text.startsWith(lock))
            val last = text.lastIndexOf(lock)
            assertTrue("${situation.name} must still close with the lock", last > 0)
            // Exactly twice: once at the front, once as the closing rule. The situation hint
            // sits between them and never displaces either.
            assertEquals("${situation.name} must carry the lock exactly twice", last, text.indexOf(lock, 1))
            if (situation.hint.isNotEmpty()) {
                val hintAt = text.indexOf(situation.hint)
                assertTrue("${situation.name} hint must sit before the closing lock", hintAt in 1 until last)
            }
        }
        val throughMode = InterpreterPrompt.systemInstruction(
            AssistantMode.DUAL_EAR,
            ListenLanguage.AUTO,
            left,
            right,
        )
        assertTrue(throughMode.startsWith(lock))
    }

    @Test
    fun theSameLanguageModeAndTheOtherModesGetNoLock() {
        // The lock is about translating into the other person's language; with one language on both
        // sides there is nothing to lock, and the one-way modes have their own rule.
        assertFalse(
            InterpreterPrompt.dualEarInstruction(
                ConversationLanguage.ENGLISH,
                ConversationLanguage.ENGLISH,
            ).contains("LANGUAGE LOCK"),
        )
        ListenLanguage.entries.forEach { language ->
            assertFalse(InterpreterPrompt.systemInstruction(language).contains("LANGUAGE LOCK"))
            assertFalse(InterpreterPrompt.shortInstruction(language).contains("LANGUAGE LOCK"))
        }
        assertFalse(InterpreterPrompt.ASSISTANT.contains("LANGUAGE LOCK"))
    }
}
