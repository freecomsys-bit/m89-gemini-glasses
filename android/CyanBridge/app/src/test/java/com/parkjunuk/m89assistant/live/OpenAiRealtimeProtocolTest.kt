package com.parkjunuk.m89assistant.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks the wire format of the GA Realtime interface. These tests do not touch the network: they
 * assert the JSON the app sends and what it makes of the frames the server sends back.
 */
class OpenAiRealtimeProtocolTest {

    private fun session(json: String): JSONObject = JSONObject(json).getJSONObject("session")

    @Test
    fun connectRequestUsesGaUrlAndSendsNoBetaHeader() {
        val request = OpenAiRealtimeProtocol.buildConnectRequest("  sk-test  ", "gpt-realtime")
        assertEquals("https://api.openai.com/v1/realtime?model=gpt-realtime", request.url.toString())
        assertEquals("Bearer sk-test", request.header("Authorization"))
        // The Beta header is what made the server answer "The Realtime Beta API is no longer supported".
        assertNull(request.header("OpenAI-Beta"))
    }

    @Test
    fun connectRequestMigratesABetaPreviewModelName() {
        val request = OpenAiRealtimeProtocol.buildConnectRequest("sk-test", "gpt-4o-realtime-preview")
        assertEquals("https://api.openai.com/v1/realtime?model=gpt-realtime", request.url.toString())
    }

    @Test
    fun fullSessionUpdateIsGaShaped() {
        val event = JSONObject(
            OpenAiRealtimeProtocol.buildSessionUpdate(
                instructions = "짧게 답한다.",
                voice = "marin",
                transcribeModel = "gpt-4o-mini-transcribe",
            ),
        )
        assertEquals("session.update", event.getString("type"))

        val session = event.getJSONObject("session")
        assertEquals("realtime", session.getString("type"))
        assertEquals("짧게 답한다.", session.getString("instructions"))
        assertEquals("audio", session.getJSONArray("output_modalities").getString(0))

        val audio = session.getJSONObject("audio")
        val input = audio.getJSONObject("input")
        assertEquals("audio/pcm", input.getJSONObject("format").getString("type"))
        assertEquals(24000, input.getJSONObject("format").getInt("rate"))
        assertEquals("gpt-4o-mini-transcribe", input.getJSONObject("transcription").getString("model"))
        val turnDetection = input.getJSONObject("turn_detection")
        assertEquals("server_vad", turnDetection.getString("type"))
        // The app answers at speech_stopped, after the glasses photo is in: the server must not
        // answer 500 ms after the user stops talking, which is what said "전송되는 사진이 없다".
        assertFalse(turnDetection.getBoolean("create_response"))
        assertTrue(turnDetection.getBoolean("interrupt_response"))
        assertEquals(700, turnDetection.getInt("silence_duration_ms"))

        val output = audio.getJSONObject("output")
        assertEquals("audio/pcm", output.getJSONObject("format").getString("type"))
        assertEquals(24000, output.getJSONObject("format").getInt("rate"))
        assertEquals("marin", output.getString("voice"))

        // Preview-era flat fields must not be present: the GA server rejects the whole session.
        assertFalse(session.has("modalities"))
        assertFalse(session.has("voice"))
        assertFalse(session.has("input_audio_format"))
        assertFalse(session.has("output_audio_format"))
        assertFalse(session.has("input_audio_transcription"))
        assertFalse(session.has("turn_detection"))
    }

    @Test
    fun minimalSessionUpdateKeepsOnlyTheRequiredFields() {
        val session = session(
            OpenAiRealtimeProtocol.buildSessionUpdate(
                instructions = "hi",
                voice = "not-a-voice",
                transcribeModel = "",
                shape = OpenAiRealtimeProtocol.SessionShape.MINIMAL,
            ),
        )
        assertEquals("realtime", session.getString("type"))
        val input = session.getJSONObject("audio").getJSONObject("input")
        assertFalse(input.has("transcription"))
        assertEquals("server_vad", input.getJSONObject("turn_detection").getString("type"))
        // Even the fallback must leave the answering to the app.
        assertFalse(input.getJSONObject("turn_detection").getBoolean("create_response"))
        // An unknown voice is replaced rather than sent and rejected.
        assertEquals("alloy", session.getJSONObject("audio").getJSONObject("output").getString("voice"))
    }

    @Test
    fun previewModelNamesBecomeTheGaModel() {
        assertEquals("gpt-realtime", OpenAiRealtimeProtocol.normalizeModel("gpt-4o-realtime-preview"))
        assertEquals("gpt-realtime", OpenAiRealtimeProtocol.normalizeModel(" gpt-4o-mini-realtime-preview-2024-12-17 "))
        assertEquals("gpt-realtime", OpenAiRealtimeProtocol.normalizeModel(""))
        assertEquals("gpt-realtime-2.1", OpenAiRealtimeProtocol.normalizeModel("gpt-realtime-2.1"))
    }

    @Test
    fun modelChainPutsTheChoiceFirstAndDropsDuplicates() {
        assertEquals(listOf("gpt-realtime", "gpt-realtime-mini"), OpenAiRealtimeProtocol.modelChain("gpt-realtime"))
        assertEquals(listOf("gpt-realtime-mini", "gpt-realtime"), OpenAiRealtimeProtocol.modelChain("gpt-realtime-mini"))
        assertEquals(listOf("gpt-realtime-2.1", "gpt-realtime", "gpt-realtime-mini"), OpenAiRealtimeProtocol.modelChain("gpt-realtime-2.1"))
    }

    @Test
    fun parsesGaServerEvents() {
        assertEquals(
            listOf(OpenAiEvent.SessionUpdated),
            OpenAiRealtimeProtocol.parseServerMessage("""{"type":"session.updated"}"""),
        )
        assertEquals(
            listOf(OpenAiEvent.SessionCreated),
            OpenAiRealtimeProtocol.parseServerMessage("""{"type":"session.created"}"""),
        )
        assertEquals(
            listOf(OpenAiEvent.OutputDelta("안녕")),
            OpenAiRealtimeProtocol.parseServerMessage(
                """{"type":"response.output_audio_transcript.delta","delta":"안녕"}""",
            ),
        )
        assertEquals(
            listOf(OpenAiEvent.OutputDone("안녕하세요")),
            OpenAiRealtimeProtocol.parseServerMessage(
                """{"type":"response.output_audio_transcript.done","transcript":"안녕하세요"}""",
            ),
        )
        assertEquals(
            listOf(OpenAiEvent.InputDone("뭐야 이거")),
            OpenAiRealtimeProtocol.parseServerMessage(
                """{"type":"conversation.item.input_audio_transcription.completed","transcript":"뭐야 이거"}""",
            ),
        )
        assertEquals(
            listOf(OpenAiEvent.ResponseDone),
            OpenAiRealtimeProtocol.parseServerMessage("""{"type":"response.done"}"""),
        )
    }

    @Test
    fun stillUnderstandsTheOlderPreviewEventNames() {
        assertEquals(
            listOf(OpenAiEvent.OutputDelta("옛")),
            OpenAiRealtimeProtocol.parseServerMessage(
                """{"type":"response.audio_transcript.delta","delta":"옛"}""",
            ),
        )
    }

    @Test
    fun imageTurnCarriesTheGaImageContentPart() {
        val item = JSONObject(OpenAiRealtimeProtocol.buildImageTurn(byteArrayOf(1, 2, 3, 4), "이거 뭐야"))
            .getJSONObject("item")
        assertEquals("message", item.getString("type"))
        assertEquals("user", item.getString("role"))
        val content = item.getJSONArray("content")
        val image = content.getJSONObject(0)
        // The GA reference: a user message part is `input_image` with a data URI in `image_url` and
        // an optional `detail` of auto/low/high (auto = high).
        assertEquals("input_image", image.getString("type"))
        assertTrue(image.getString("image_url").startsWith("data:image/jpeg;base64,"))
        assertEquals("high", image.getString("detail"))
        assertEquals("input_text", content.getJSONObject(1).getString("type"))
        assertEquals("이거 뭐야", content.getJSONObject(1).getString("text"))
    }

    @Test
    fun parsesTheTurnEndAndResponseStartEvents() {
        assertEquals(
            listOf(OpenAiEvent.SpeechStarted),
            OpenAiRealtimeProtocol.parseServerMessage("""{"type":"input_audio_buffer.speech_started"}"""),
        )
        assertEquals(
            listOf(OpenAiEvent.SpeechStopped),
            OpenAiRealtimeProtocol.parseServerMessage("""{"type":"input_audio_buffer.speech_stopped"}"""),
        )
        assertEquals(
            listOf(OpenAiEvent.ResponseCreated),
            OpenAiRealtimeProtocol.parseServerMessage("""{"type":"response.created"}"""),
        )
    }

    @Test
    fun errorEventCarriesMessageParamAndCode() {
        val events = OpenAiRealtimeProtocol.parseServerMessage(
            """{"type":"error","error":{"message":"The model `x` does not exist","param":"model","code":"model_not_found"}}""",
        )
        val error = events?.single() as OpenAiEvent.ServerError
        assertEquals("The model `x` does not exist", error.message)
        assertEquals("model", error.param)
        assertEquals("model_not_found", error.code)
    }

    @Test
    fun theSessionDeclaresTheCameraToolInTheGaFlattenedShape() {
        val session = session(
            OpenAiRealtimeProtocol.buildSessionUpdate(
                instructions = "hi",
                voice = "marin",
                transcribeModel = "gpt-4o-mini-transcribe",
            ),
        )
        assertEquals("auto", session.getString("tool_choice"))
        val tool = session.getJSONArray("tools").getJSONObject(0)
        assertEquals("function", tool.getString("type"))
        assertEquals("take_photo", tool.getString("name"))
        // GA puts name/description/parameters on the tool itself, not under a nested `function`.
        assertFalse(tool.has("function"))
        assertEquals("object", tool.getJSONObject("parameters").getString("type"))
        assertTrue(tool.getString("description").contains("BEFORE answering"))
        // 1.0.7-m89: a look-at-this question takes a new photo even after an earlier one.
        assertTrue(tool.getString("description").contains("always needs a NEW photo"))
        assertTrue(tool.getString("description").contains("earlier photo"))
    }

    @Test
    fun aSessionCanBeSentWithoutTools() {
        val session = session(
            OpenAiRealtimeProtocol.buildSessionUpdate(
                instructions = "hi",
                voice = "marin",
                transcribeModel = "",
                tools = false,
            ),
        )
        assertFalse(session.has("tools"))
    }

    @Test
    fun fastModeLetsTheServerAnswerAtSpeechStopped() {
        val turnDetection = session(
            OpenAiRealtimeProtocol.buildSessionUpdate(
                instructions = "hi",
                voice = "marin",
                transcribeModel = "",
                createResponse = true,
            ),
        ).getJSONObject("audio").getJSONObject("input").getJSONObject("turn_detection")
        // Ordinary talk takes no photo now, so the conversation is answered at the natural pace.
        assertTrue(turnDetection.getBoolean("create_response"))
        assertEquals(500, turnDetection.getInt("silence_duration_ms"))
    }

    @Test
    fun theFunctionCallEventIsRead() {
        val events = OpenAiRealtimeProtocol.parseServerMessage(
            """{"type":"response.function_call_arguments.done","call_id":"call-9","name":"take_photo","arguments":"{}"}""",
        )
        val call = events?.single() as OpenAiEvent.FunctionCall
        assertEquals("call-9", call.callId)
        assertEquals("take_photo", call.name)
        assertEquals("{}", call.arguments)
    }

    @Test
    fun theFunctionCallOutputMatchesTheCall() {
        val item = JSONObject(
            OpenAiRealtimeProtocol.buildFunctionCallOutput("call-9", "{\"status\":\"ok\"}"),
        ).getJSONObject("item")
        assertEquals("function_call_output", item.getString("type"))
        assertEquals("call-9", item.getString("call_id"))
        // `output` is free text: a photo cannot go here, so the app sends it as an input_image item.
        assertEquals("{\"status\":\"ok\"}", item.getString("output"))
    }
}
