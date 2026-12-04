package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import com.parkjunuk.eartranslator.prefs.SituationPreset
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The OpenAI Realtime (GA `/v1/realtime`) session the interpreter opens. */
class OpenAiInterpreterProtocolTest {

    private fun session(
        listen: ListenLanguage = ListenLanguage.AUTO,
        shape: OpenAiInterpreterProtocol.SessionShape = OpenAiInterpreterProtocol.SessionShape.FULL,
        mode: AssistantMode = AssistantMode.INTERPRET,
        toolProfile: ToolProfile = ToolProfile.SEARCH_AND_CAMERA,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): JSONObject = JSONObject(
        OpenAiInterpreterProtocol.buildSessionUpdate(
            listen = listen,
            voice = "marin",
            transcribeModel = "gpt-4o-mini-transcribe",
            shape = shape,
            mode = mode,
            toolProfile = toolProfile,
            situation = situation,
        ),
    ).getJSONObject("session")

    @Test
    fun connectGoesToTheGaInterfaceWithoutTheRetiredBetaHeader() {
        val request = OpenAiInterpreterProtocol.buildConnectRequest("sk-test", "gpt-realtime")
        assertEquals("api.openai.com", request.url.host)
        assertEquals("/v1/realtime", request.url.encodedPath)
        assertEquals("gpt-realtime", request.url.queryParameter("model"))
        assertEquals("Bearer sk-test", request.header("Authorization"))
        // Sending `OpenAI-Beta: realtime=v1` selects the retired Beta API.
        assertNull(request.header("OpenAI-Beta"))
    }

    @Test
    fun aBetaEraModelNameFallsBackToTheGaModel() {
        assertEquals("gpt-realtime", OpenAiInterpreterProtocol.normalizeModel("gpt-4o-realtime-preview"))
        assertEquals(
            listOf("gpt-realtime", "gpt-realtime-mini"),
            OpenAiInterpreterProtocol.modelChain("gpt-4o-realtime-preview"),
        )
    }

    @Test
    fun theSessionIsTheGaShape() {
        val session = session()
        assertEquals("realtime", session.getString("type"))
        assertEquals("audio", session.getJSONArray("output_modalities").getString(0))
        val audio = session.getJSONObject("audio")
        assertEquals("audio/pcm", audio.getJSONObject("input").getJSONObject("format").getString("type"))
        assertEquals(24_000, audio.getJSONObject("input").getJSONObject("format").getInt("rate"))
        assertEquals("marin", audio.getJSONObject("output").getString("voice"))
        // The Beta-era flat fields must not be sent.
        assertNull(session.optString("modalities").takeIf { it.isNotBlank() })
        assertNull(session.optString("voice").takeIf { it.isNotBlank() })
    }

    @Test
    fun theInstructionIsTheStrictInterpreterRule() {
        val instructions = session().getString("instructions")
        assertTrue(instructions.startsWith(InterpreterPrompt.STRICT))
        assertTrue(instructions.contains("into Korean"))
    }

    @Test
    fun aFixedLanguageAlsoReachesTheTranscriber() {
        val transcription = session(listen = ListenLanguage.JAPANESE)
            .getJSONObject("audio")
            .getJSONObject("input")
            .getJSONObject("transcription")
        assertEquals("ja", transcription.getString("language"))
        assertEquals("gpt-4o-mini-transcribe", transcription.getString("model"))
    }

    @Test
    fun automaticModeLetsTheTranscriberDetectTheLanguage() {
        val transcription = session(listen = ListenLanguage.AUTO)
            .getJSONObject("audio")
            .getJSONObject("input")
            .getJSONObject("transcription")
        assertFalse(transcription.has("language"))
    }

    @Test
    fun theServerAnswersAsSoonAsTheSpeakerStops() {
        val detection = session()
            .getJSONObject("audio")
            .getJSONObject("input")
            .getJSONObject("turn_detection")
        assertEquals("server_vad", detection.getString("type"))
        assertTrue(detection.getBoolean("create_response"))
        assertEquals(350, detection.getInt("silence_duration_ms"))
    }

    @Test
    fun serverVadIsTunedSoRoomNoiseIsNotATurn() {
        // 1.0.12: 0.5 let a clink or a breath count as speech, and a turn is a request to translate.
        val detection = session()
            .getJSONObject("audio")
            .getJSONObject("input")
            .getJSONObject("turn_detection")
        assertEquals(0.6, detection.getDouble("threshold"), 0.0001)
        assertEquals(0.6, OpenAiInterpreterProtocol.VAD_THRESHOLD, 0.0001)
        // The first syllable that arrives a moment before the detector fires is still kept.
        assertEquals(250, detection.getInt("prefix_padding_ms"))
        // And the reply still follows the speaker as quickly as before.
        assertEquals(350, detection.getInt("silence_duration_ms"))
    }

    @Test
    fun theChosenSituationReachesTheSessionInstruction() {
        val instructions = session(situation = SituationPreset.RESTAURANT).getString("instructions")
        assertTrue(instructions.contains(SituationPreset.RESTAURANT.hint))
        assertTrue(instructions.startsWith(InterpreterPrompt.STRICT))
        // The general choice adds nothing, so the session of an untouched app is unchanged.
        assertEquals(
            InterpreterPrompt.systemInstruction(ListenLanguage.AUTO),
            session().getString("instructions"),
        )
    }

    @Test
    fun theMinimalShapeKeepsTranslatingWithoutTheTuningFields() {
        val session = session(shape = OpenAiInterpreterProtocol.SessionShape.MINIMAL)
        val input = session.getJSONObject("audio").getJSONObject("input")
        assertNull(input.optJSONObject("transcription"))
        assertTrue(input.getJSONObject("turn_detection").getBoolean("create_response"))
        assertTrue(session.getString("instructions").startsWith(InterpreterPrompt.STRICT))
    }

    @Test
    fun microphoneAudioGoesAsTwentyFourKilohertzPcm() {
        val pcm = byteArrayOf(5, 6, 7, 8)
        val frame = JSONObject(OpenAiInterpreterProtocol.buildAudioAppend(pcm))
        assertEquals("input_audio_buffer.append", frame.getString("type"))
        assertArrayEquals(pcm, Base64.getDecoder().decode(frame.getString("audio")))
    }

    @Test
    fun transcriptFragmentsAndAudioAreDecoded() {
        val pcm = byteArrayOf(1, 1, 2, 2)
        val encoded = Base64.getEncoder().encodeToString(pcm)
        val original = OpenAiInterpreterProtocol.parseServerMessage(
            """{"type":"conversation.item.input_audio_transcription.delta","delta":"Hello"}""",
        )!!
        assertEquals(OpenAiInterpreterEvent.OriginalDelta("Hello"), original[0])
        val translated = OpenAiInterpreterProtocol.parseServerMessage(
            """{"type":"response.output_audio_transcript.delta","delta":"안녕하세요"}""",
        )!!
        assertEquals(OpenAiInterpreterEvent.TranslationDelta("안녕하세요"), translated[0])
        val audio = OpenAiInterpreterProtocol.parseServerMessage(
            """{"type":"response.output_audio.delta","delta":"$encoded"}""",
        )!!
        assertArrayEquals(pcm, (audio[0] as OpenAiInterpreterEvent.Audio).pcm)
    }

    @Test
    fun aFinishedResponseEndsTheSubtitlePair() {
        val events = OpenAiInterpreterProtocol.parseServerMessage("""{"type":"response.done"}""")!!
        assertEquals(OpenAiInterpreterEvent.ResponseDone, events[0])
    }

    @Test
    fun aServerErrorIsReportedWithItsMessage() {
        val events = OpenAiInterpreterProtocol.parseServerMessage(
            """{"type":"error","error":{"message":"model not found","code":"model_not_found"}}""",
        )!!
        val error = events[0] as OpenAiInterpreterEvent.ServerError
        assertEquals("model not found", error.message)
        assertEquals("model_not_found", error.code)
    }

    @Test
    fun aFrameThatIsNotJsonIsIgnoredInsteadOfThrowing() {
        assertNull(OpenAiInterpreterProtocol.parseServerMessage("not json"))
    }

    // ── 1.0.2: the AI 비서 mode and the typed question ─────────────────────────

    @Test
    fun theAssistantModeSendsTheAssistantInstruction() {
        val instructions = session(mode = AssistantMode.ASSISTANT).getString("instructions")
        assertEquals(InterpreterPrompt.assistant(cameraTool = true), instructions)
    }

    @Test
    fun aTypedQuestionIsAUserTextMessageFollowedByAResponse() {
        val frames = OpenAiInterpreterProtocol.buildTextMessages("오늘 날씨 어때?").map { JSONObject(it) }
        assertEquals(2, frames.size)
        assertEquals("conversation.item.create", frames[0].getString("type"))
        val item = frames[0].getJSONObject("item")
        assertEquals("message", item.getString("type"))
        assertEquals("user", item.getString("role"))
        val content = item.getJSONArray("content").getJSONObject(0)
        assertEquals("input_text", content.getString("type"))
        assertEquals("오늘 날씨 어때?", content.getString("text"))
        assertEquals("response.create", frames[1].getString("type"))
    }

    // ── 1.0.3: the assistant searches the live web ────────────────────────────

    @Test
    fun theAssistantRegistersTheWebSearchFunction() {
        val tools = session(mode = AssistantMode.ASSISTANT).getJSONArray("tools")
        // 1.0.5 registers take_photo beside web_search.
        assertEquals(2, tools.length())
        val tool = tools.getJSONObject(0)
        assertEquals("function", tool.getString("type"))
        assertEquals("web_search", tool.getString("name"))
        assertEquals("query", tool.getJSONObject("parameters").getJSONArray("required").getString(0))
        val camera = tools.getJSONObject(1)
        assertEquals("function", camera.getString("type"))
        assertEquals("take_photo", camera.getString("name"))
        assertEquals(0, camera.getJSONObject("parameters").getJSONArray("required").length())
    }

    @Test
    fun theInterpreterRegistersNoTool() {
        // The strict interpreter must not be able to search instead of translating.
        assertNull(session(mode = AssistantMode.INTERPRET).optJSONArray("tools"))
        assertNull(session(mode = AssistantMode.INTERPRET).optString("tool_choice").takeIf { it.isNotBlank() })
    }

    @Test
    fun theAssistantCanBeOpenedWithoutTheSearchToolWhenTheAccountRefusesIt() {
        val tools = session(mode = AssistantMode.ASSISTANT, toolProfile = ToolProfile.CAMERA_ONLY)
            .getJSONArray("tools")
        assertEquals(1, tools.length())
        assertEquals("take_photo", tools.getJSONObject(0).getString("name"))
        assertNull(
            session(mode = AssistantMode.ASSISTANT, toolProfile = ToolProfile.NONE).optJSONArray("tools"),
        )
    }

    @Test
    fun theSessionHelperTakesTheDualEarLanguagesToo() {
        val dual = JSONObject(
            OpenAiInterpreterProtocol.buildSessionUpdate(
                listen = ListenLanguage.JAPANESE,
                voice = "marin",
                transcribeModel = "gpt-4o-mini-transcribe",
                mode = AssistantMode.DUAL_EAR,
                left = ConversationLanguage.KOREAN,
                right = ConversationLanguage.JAPANESE,
            ),
        ).getJSONObject("session")
        assertEquals(
            InterpreterPrompt.dualEarInstruction(ConversationLanguage.KOREAN, ConversationLanguage.JAPANESE),
            dual.getString("instructions"),
        )
        // Two people speak here, so the transcriber is not told one fixed language.
        val transcription = dual.getJSONObject("audio")
            .getJSONObject("input")
            .getJSONObject("transcription")
        assertFalse(transcription.has("language"))
        // The turn detection the dual-ear mode lives on stays in place.
        assertEquals(
            "server_vad",
            dual.getJSONObject("audio").getJSONObject("input")
                .getJSONObject("turn_detection").getString("type"),
        )
        assertNull(dual.optJSONArray("tools"))
    }

    @Test
    fun aFinishedFunctionCallIsRecognisedWithItsArguments() {
        val events = OpenAiInterpreterProtocol.parseServerMessage(
            """{"type":"response.function_call_arguments.done","name":"web_search","call_id":"call_1","arguments":"{\"query\":\"서울 날씨\"}"}""",
        )!!
        val call = events[0] as OpenAiInterpreterEvent.FunctionCall
        assertEquals("web_search", call.name)
        assertEquals("call_1", call.callId)
        assertEquals("서울 날씨", WebSearchTool.extractQuery(call.arguments))
    }

    @Test
    fun aFunctionResultGoesBackAsAnOutputItemThenAResponse() {
        val frames = OpenAiInterpreterProtocol.buildFunctionCallOutput("call_1", "맑음, 7도")
            .map { JSONObject(it) }
        assertEquals(2, frames.size)
        assertEquals("conversation.item.create", frames[0].getString("type"))
        val item = frames[0].getJSONObject("item")
        assertEquals("function_call_output", item.getString("type"))
        assertEquals("call_1", item.getString("call_id"))
        assertEquals("맑음, 7도", item.getString("output"))
        assertEquals("response.create", frames[1].getString("type"))
    }
}
