package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Gemini Live setup and the frames the interpreter sends and must understand. No network: these
 * read the JSON the app writes and the server frames it parses.
 */
class GeminiInterpreterProtocolTest {

    private fun setup(
        profile: GeminiInterpreterProtocol.SetupProfile = GeminiInterpreterProtocol.SetupProfile.FULL,
        listen: ListenLanguage = ListenLanguage.AUTO,
        resumeHandle: String? = null,
        mode: AssistantMode = AssistantMode.INTERPRET,
        toolProfile: ToolProfile = ToolProfile.SEARCH_AND_CAMERA,
    ): JSONObject = JSONObject(
        GeminiInterpreterProtocol.buildSetup(
            model = "gemini-4-live",
            listen = listen,
            voice = "Kore",
            profile = profile,
            resumeHandle = resumeHandle,
            mode = mode,
            toolProfile = toolProfile,
        ),
    ).getJSONObject("setup")

    private fun systemText(setup: JSONObject): String =
        setup.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")

    @Test
    fun setupAlwaysAsksForKoreanAudio() {
        val generation = setup().getJSONObject("generationConfig")
        assertEquals("AUDIO", generation.getJSONArray("responseModalities").getString(0))
        val speech = generation.getJSONObject("speechConfig")
        assertEquals("ko-KR", speech.getString("languageCode"))
        assertEquals(
            "Kore",
            speech.getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName"),
        )
    }

    @Test
    fun setupCarriesTheStrictInterpreterInstruction() {
        val text = systemText(setup())
        assertTrue(text.startsWith(InterpreterPrompt.STRICT))
        assertTrue(text.contains("Mandarin Chinese"))
    }

    @Test
    fun aFixedLanguageIsNamedInTheInstruction() {
        val text = systemText(setup(listen = ListenLanguage.JAPANESE))
        assertTrue(text.contains("The speaker speaks Japanese"))
        assertTrue(text.contains("Translate Japanese into Korean"))
    }

    @Test
    fun theModelIsSentWithTheModelsPrefix() {
        assertEquals("models/gemini-4-live", setup().getString("model"))
    }

    @Test
    fun theFullSetupTunesTheVoiceDetectionForContinuousSpeech() {
        val setup = setup()
        val realtime = setup.getJSONObject("realtimeInputConfig")
        val detection = realtime.getJSONObject("automaticActivityDetection")
        assertEquals(false, detection.getBoolean("disabled"))
        assertEquals("START_SENSITIVITY_HIGH", detection.getString("startOfSpeechSensitivity"))
        assertEquals("END_SENSITIVITY_LOW", detection.getString("endOfSpeechSensitivity"))
        assertEquals("START_OF_ACTIVITY_INTERRUPTS", realtime.getString("activityHandling"))
        // Subtitles need both sides transcribed.
        assertNotNull(setup.optJSONObject("inputAudioTranscription"))
        assertNotNull(setup.optJSONObject("outputAudioTranscription"))
        // An hour-long conversation must not run out of context.
        assertNotNull(setup.optJSONObject("contextWindowCompression"))
    }

    @Test
    fun theMinimalSetupKeepsTheSubtitlesAndDropsOnlyTheTuning() {
        val setup = setup(GeminiInterpreterProtocol.SetupProfile.MINIMAL)
        assertNull(setup.optJSONObject("realtimeInputConfig"))
        assertNull(setup.optJSONObject("contextWindowCompression"))
        assertNotNull(setup.optJSONObject("inputAudioTranscription"))
        assertNotNull(setup.optJSONObject("outputAudioTranscription"))
        assertTrue(systemText(setup).startsWith(InterpreterPrompt.STRICT))
    }

    @Test
    fun aResumptionHandleIsPassedBackOnTheNextSocket() {
        val resumption = setup(resumeHandle = "handle-123").getJSONObject("sessionResumption")
        assertEquals("handle-123", resumption.getString("handle"))
    }

    @Test
    fun noToolsAreDeclared() {
        // A tool would let the model act instead of translate; the interpreter has none.
        assertNull(setup().optJSONArray("tools"))
    }

    @Test
    fun theAssistantDeclaresGoogleSearchGrounding() {
        val tools = setup(mode = AssistantMode.ASSISTANT).optJSONArray("tools")
        assertNotNull(tools)
        // Live API shape: {"googleSearch": {}} is what enables real-time grounding, and 1.0.5 adds
        // take_photo beside it, so the assistant can also look through the phone camera.
        assertEquals(2, tools!!.length())
        assertNotNull(tools.getJSONObject(0).optJSONObject("googleSearch"))
        val declarations = tools.getJSONObject(1).getJSONArray("functionDeclarations")
        assertEquals(1, declarations.length())
        assertEquals("take_photo", declarations.getJSONObject(0).getString("name"))
    }

    @Test
    fun theInterpreterKeepsSearchOffEvenWithAFixedLanguage() {
        ListenLanguage.entries.forEach { language ->
            assertNull(setup(listen = language).optJSONArray("tools"))
        }
    }

    @Test
    fun audioGoesAsSixteenKilohertzPcm() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val frame = JSONObject(GeminiInterpreterProtocol.buildAudio(pcm)).getJSONObject("realtimeInput")
            .getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", frame.getString("mimeType"))
        assertArrayEquals(pcm, Base64.getDecoder().decode(frame.getString("data")))
    }

    @Test
    fun theConnectRequestAsksForThePersonalKey() {
        val request = GeminiInterpreterProtocol.buildConnectRequest("AIza-test")
        assertEquals("generativelanguage.googleapis.com", request.url.host)
        assertEquals("AIza-test", request.url.queryParameter("key"))
        assertTrue(request.url.isHttps)
    }

    @Test
    fun theAssistantCanBeOpenedWithoutTheSearchToolWhenTheKeyRefusesIt() {
        // The fallback keeps the assistant usable (and keeps the camera) instead of failing setup.
        val tools = setup(mode = AssistantMode.ASSISTANT, toolProfile = ToolProfile.CAMERA_ONLY)
            .optJSONArray("tools")
        assertNotNull(tools)
        assertEquals(1, tools!!.length())
        assertNull(tools.getJSONObject(0).optJSONObject("googleSearch"))
        assertNotNull(tools.getJSONObject(0).optJSONArray("functionDeclarations"))
    }

    @Test
    fun aKeyThatRefusesEveryToolStillGetsASession() {
        assertNull(setup(mode = AssistantMode.ASSISTANT, toolProfile = ToolProfile.NONE).optJSONArray("tools"))
    }

    @Test
    fun setupCompleteIsRecognised() {
        val events = GeminiInterpreterProtocol.parseServerMessage("""{"setupComplete":{}}""")
        assertEquals(listOf<InterpreterEvent>(InterpreterEvent.SetupComplete), events)
    }

    @Test
    fun transcriptionFragmentsArriveAsOriginalAndTranslation() {
        val raw = """
            {"serverContent":{"inputTranscription":{"text":"こんにちは"},"outputTranscription":{"text":"안녕하세요"}}}
        """.trimIndent()
        val events = GeminiInterpreterProtocol.parseServerMessage(raw)!!
        assertEquals(InterpreterEvent.OriginalDelta("こんにちは"), events[0])
        assertEquals(InterpreterEvent.TranslationDelta("안녕하세요"), events[1])
    }

    @Test
    fun modelAudioIsDecodedAndTurnCompleteIsANewLine() {
        val pcm = byteArrayOf(9, 8, 7, 6)
        val encoded = Base64.getEncoder().encodeToString(pcm)
        val raw = """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"data":"$encoded"}}]},"turnComplete":true}}"""
        val events = GeminiInterpreterProtocol.parseServerMessage(raw)!!
        assertArrayEquals(pcm, (events[0] as InterpreterEvent.Audio).pcm)
        assertEquals(InterpreterEvent.TurnComplete, events[1])
    }

    @Test
    fun aPricedTurnReportsItsAudioAndTextTokens() {
        val raw = """{"usageMetadata":{"promptTokenCount":400,"responseTokenCount":300,
            "promptTokensDetails":[{"modality":"AUDIO","tokenCount":380},{"modality":"TEXT","tokenCount":20}],
            "responseTokensDetails":[{"modality":"AUDIO","tokenCount":300}]},
            "serverContent":{"turnComplete":true}}"""
        val events = GeminiInterpreterProtocol.parseServerMessage(raw)!!
        val usage = (events[0] as InterpreterEvent.Usage).usage
        assertEquals(380L, usage.inputAudioTokens)
        assertEquals(20L, usage.inputTextTokens)
        assertEquals(300L, usage.outputAudioTokens)
        assertEquals(0L, usage.outputTextTokens)
        assertEquals(InterpreterEvent.TurnComplete, events[1])
    }

    @Test
    fun usageWithoutAModalitySplitCountsEverythingAsAudio() {
        val usage = GeminiInterpreterProtocol.parseUsageMetadata(
            JSONObject("""{"promptTokenCount":120,"candidatesTokenCount":80}"""),
        )!!
        assertEquals(120L, usage.inputAudioTokens)
        assertEquals(80L, usage.outputAudioTokens)
        assertEquals(0L, usage.inputTextTokens)
    }

    @Test
    fun cachedPromptTokensAreTakenOutOfTheTextSide() {
        val usage = GeminiInterpreterProtocol.parseUsageMetadata(
            JSONObject(
                """{"promptTokenCount":1000,"cachedContentTokenCount":400,
                    "promptTokensDetails":[{"modality":"TEXT","tokenCount":1000}]}""",
            ),
        )!!
        assertEquals(600L, usage.inputTextTokens)
        assertEquals(400L, usage.cachedInputTokens)
    }

    @Test
    fun aFrameWithoutTokenCountsHasNoUsageEvent() {
        val events = GeminiInterpreterProtocol.parseServerMessage("""{"usageMetadata":{}}""")!!
        assertTrue(events.none { it is InterpreterEvent.Usage })
    }

    @Test
    fun aServerErrorIsTheOnlyEventOfItsFrame() {
        val events = GeminiInterpreterProtocol.parseServerMessage(
            """{"error":{"code":1007,"message":"invalid argument"}}""",
        )!!
        assertEquals(1, events.size)
        val error = events[0] as InterpreterEvent.Error
        assertEquals("invalid argument", error.message)
    }

    @Test
    fun goAwayAndResumptionAreReadSoALongSessionSurvives() {
        val goAway = GeminiInterpreterProtocol.parseServerMessage("""{"goAway":{"timeLeft":"30s"}}""")!!
        assertEquals(InterpreterEvent.GoAway("30s"), goAway[0])
        val resumption = GeminiInterpreterProtocol.parseServerMessage(
            """{"sessionResumptionUpdate":{"newHandle":"abc","resumable":true}}""",
        )!!
        assertEquals(InterpreterEvent.Resumption("abc"), resumption[0])
    }

    @Test
    fun aFrameThatIsNotJsonIsIgnoredInsteadOfThrowing() {
        assertNull(GeminiInterpreterProtocol.parseServerMessage("not json"))
    }

    // ── 1.0.2: the AI 비서 mode and the typed question ─────────────────────────

    @Test
    fun theAssistantModeSendsTheAssistantInstructionInsteadOfTheInterpreterRule() {
        val text = systemText(setup(mode = AssistantMode.ASSISTANT))
        assertEquals(InterpreterPrompt.assistant(cameraTool = true), text)
        assertTrue(!text.startsWith(InterpreterPrompt.STRICT))
    }

    @Test
    fun theAssistantKeepsTheKoreanVoiceAndBothTranscriptions() {
        val setup = setup(mode = AssistantMode.ASSISTANT)
        assertEquals(
            "ko-KR",
            setup.getJSONObject("generationConfig")
                .getJSONObject("speechConfig")
                .getString("languageCode"),
        )
        assertNotNull(setup.optJSONObject("inputAudioTranscription"))
        assertNotNull(setup.optJSONObject("outputAudioTranscription"))
    }

    @Test
    fun aTypedQuestionGoesAsRealtimeText() {
        val frame = JSONObject(GeminiInterpreterProtocol.buildText("오늘 날씨 어때?"))
        assertEquals("오늘 날씨 어때?", frame.getJSONObject("realtimeInput").getString("text"))
    }

    // ── 1.0.4: 👥 동시대화통역 ───────────────────────────────────────────────

    private fun dualSetup(
        left: ConversationLanguage = ConversationLanguage.KOREAN,
        right: ConversationLanguage = ConversationLanguage.ENGLISH,
    ): JSONObject = JSONObject(
        GeminiInterpreterProtocol.buildSetup(
            model = "gemini-4-live",
            listen = ListenLanguage.AUTO,
            voice = "Kore",
            mode = AssistantMode.DUAL_EAR,
            left = left,
            right = right,
        ),
    ).getJSONObject("setup")

    @Test
    fun theDualEarSetupCarriesTheTwoWayInstruction() {
        val text = systemText(dualSetup())
        assertEquals(
            InterpreterPrompt.dualEarInstruction(ConversationLanguage.KOREAN, ConversationLanguage.ENGLISH),
            text,
        )
        assertTrue(text.contains("LEFT earbud (L) speaks Korean"))
        assertTrue(text.contains("RIGHT earbud (R) speaks English"))
    }

    @Test
    fun theDualEarSetupDoesNotPinKoreanAsTheOnlyOutputLanguage() {
        // The two translations alternate between the two languages, so a single `ko-KR` would read
        // the English half of the conversation with a Korean voice.
        val speech = dualSetup().getJSONObject("generationConfig").getJSONObject("speechConfig")
        assertEquals(false, speech.has("languageCode"))
        // The voice itself is still the one chosen in the settings.
        assertEquals(
            "Kore",
            speech.getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName"),
        )
    }

    @Test
    fun theDualEarSetupKeepsBothSubtitlesAndNoTools() {
        val setup = dualSetup()
        assertNotNull(setup.optJSONObject("inputAudioTranscription"))
        assertNotNull(setup.optJSONObject("outputAudioTranscription"))
        assertNull(setup.optJSONArray("tools"))
    }

    @Test
    fun theOtherModesStillAskForKoreanAudioWhateverTheEarbudLanguagesAre() {
        val setup = JSONObject(
            GeminiInterpreterProtocol.buildSetup(
                model = "gemini-4-live",
                listen = ListenLanguage.AUTO,
                voice = "Kore",
                mode = AssistantMode.INTERPRET,
                left = ConversationLanguage.JAPANESE,
                right = ConversationLanguage.CHINESE,
            ),
        ).getJSONObject("setup")
        assertEquals(
            "ko-KR",
            setup.getJSONObject("generationConfig")
                .getJSONObject("speechConfig")
                .getString("languageCode"),
        )
        assertTrue(systemText(setup).startsWith(InterpreterPrompt.STRICT))
    }
}
