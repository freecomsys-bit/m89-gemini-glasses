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
        assertEquals("server_vad", input.getJSONObject("turn_detection").getString("type"))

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
    fun errorEventCarriesMessageParamAndCode() {
        val events = OpenAiRealtimeProtocol.parseServerMessage(
            """{"type":"error","error":{"message":"The model `x` does not exist","param":"model","code":"model_not_found"}}""",
        )
        val error = events?.single() as OpenAiEvent.ServerError
        assertEquals("The model `x` does not exist", error.message)
        assertEquals("model", error.param)
        assertEquals("model_not_found", error.code)
    }
}
