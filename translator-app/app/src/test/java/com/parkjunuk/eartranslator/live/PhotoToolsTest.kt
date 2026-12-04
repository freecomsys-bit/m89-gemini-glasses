package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.5's phone-camera path on Gemini Live: the `take_photo` declaration, the tool call the server
 * sends, the photo answer the app writes back, the 📸 image turn, and the fallback order a key that
 * refuses a tool walks. No network: only the JSON the app reads and writes.
 */
class PhotoToolsTest {

    private fun setup(
        mode: AssistantMode = AssistantMode.ASSISTANT,
        toolProfile: ToolProfile = ToolProfile.SEARCH_AND_CAMERA,
    ): JSONObject = JSONObject(
        GeminiInterpreterProtocol.buildSetup(
            model = "gemini-4-live",
            listen = com.parkjunuk.eartranslator.prefs.ListenLanguage.AUTO,
            voice = "Kore",
            mode = mode,
            toolProfile = toolProfile,
        ),
    ).getJSONObject("setup")

    private fun instruction(setup: JSONObject): String =
        setup.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")

    @Test
    fun theCameraToolIsDeclaredBlockingAndWithoutArguments() {
        val declaration = GeminiInterpreterProtocol.takePhotoDeclaration()
        assertEquals("take_photo", declaration.getString("name"))
        assertEquals("BLOCKING", declaration.getString("behavior"))
        assertEquals(0, declaration.getJSONObject("parameters").getJSONObject("properties").length())
        // The rule `M89 비서` 1.0.7 added: a look-at-this question needs a NEW photo.
        assertTrue(declaration.getString("description").contains("NEW photo"))
    }

    @Test
    fun theAssistantSetupCarriesBothTools() {
        val tools = setup().getJSONArray("tools")
        assertEquals(2, tools.length())
        assertNotNull(tools.getJSONObject(0).optJSONObject("googleSearch"))
        val declarations = tools.getJSONObject(1).getJSONArray("functionDeclarations")
        assertEquals("take_photo", declarations.getJSONObject(0).getString("name"))
    }

    @Test
    fun aCameraOnlySetupDropsSearchButKeepsTheCamera() {
        val tools = setup(toolProfile = ToolProfile.CAMERA_ONLY).getJSONArray("tools")
        assertEquals(1, tools.length())
        assertNull(tools.getJSONObject(0).optJSONObject("googleSearch"))
        assertEquals(
            "take_photo",
            tools.getJSONObject(0).getJSONArray("functionDeclarations").getJSONObject(0).getString("name"),
        )
    }

    @Test
    fun theInstructionFollowsTheToolThatIsActuallyThere() {
        assertTrue(instruction(setup()).contains("call take_photo ONCE"))
        assertTrue(instruction(setup(toolProfile = ToolProfile.NONE)).contains("no camera tool"))
    }

    @Test
    fun theInterpreterNeverDeclaresTheCamera() {
        // Only the AI 비서 looks through the camera: a tool would let the interpreter act.
        assertNull(setup(mode = AssistantMode.INTERPRET).optJSONArray("tools"))
        assertNull(setup(mode = AssistantMode.DUAL_EAR).optJSONArray("tools"))
    }

    @Test
    fun theFallbackLadderDropsSearchBeforeTheCameraAndTheLastStepIsNoToolAtAll() {
        val assistant = GeminiInterpreterSession.attemptLadder(AssistantMode.ASSISTANT)
        assertEquals(ToolProfile.SEARCH_AND_CAMERA, assistant.first().second)
        // The camera must survive longer than the search: it is what 1.0.5 adds.
        assertTrue(
            assistant.indexOfFirst { it.second == ToolProfile.CAMERA_ONLY } <
                assistant.indexOfFirst { it.second == ToolProfile.SEARCH_ONLY },
        )
        assertEquals(ToolProfile.NONE, assistant.last().second)
        val interpreter = GeminiInterpreterSession.attemptLadder(AssistantMode.INTERPRET)
        assertTrue(interpreter.all { it.second == ToolProfile.NONE })
    }

    @Test
    fun aToolCallFrameIsDecodedWithItsIdAndName() {
        val raw = """
            {"toolCall":{"functionCalls":[{"id":"call-1","name":"take_photo","args":{}}]}}
        """.trimIndent()
        val events = GeminiInterpreterProtocol.parseServerMessage(raw)
        val call = events?.filterIsInstance<InterpreterEvent.ToolCall>()?.firstOrNull()
        assertNotNull(call)
        assertEquals(1, call!!.calls.size)
        assertEquals("call-1", call.calls[0].id)
        assertEquals("take_photo", call.calls[0].name)
    }

    @Test
    fun aToolCallCancellationIsDecoded() {
        val raw = """{"toolCallCancellation":{"ids":["call-1"]}}"""
        val events = GeminiInterpreterProtocol.parseServerMessage(raw)
        val cancellation = events?.filterIsInstance<InterpreterEvent.ToolCallCancellation>()?.firstOrNull()
        assertNotNull(cancellation)
        assertEquals(listOf("call-1"), cancellation!!.ids)
    }

    @Test
    fun theToolAnswerCarriesThePhotoAsInlineData() {
        val jpeg = byteArrayOf(9, 8, 7)
        val frame = JSONObject(
            GeminiInterpreterProtocol.buildToolResponse(
                callId = "call-1",
                name = "take_photo",
                payload = JSONObject().put("status", "ok"),
                image = jpeg,
            ),
        )
        val response = frame.getJSONObject("toolResponse")
            .getJSONArray("functionResponses")
            .getJSONObject(0)
        assertEquals("call-1", response.getString("id"))
        assertEquals("take_photo", response.getString("name"))
        val inline = response.getJSONArray("parts").getJSONObject(0).getJSONObject("inlineData")
        assertEquals("image/jpeg", inline.getString("mimeType"))
        assertArrayEquals(jpeg, Base64.getDecoder().decode(inline.getString("data")))
    }

    @Test
    fun aFailedPhotoAnswersInWordsOnly() {
        val response = JSONObject(
            GeminiInterpreterProtocol.buildToolResponse(
                callId = "call-1",
                name = "take_photo",
                payload = JSONObject().put("status", "error"),
            ),
        ).getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertNull(response.optJSONArray("parts"))
        assertEquals("error", response.getJSONObject("response").getString("status"))
    }

    @Test
    fun thePhotoQuestionIsOneCompletedTurnWithThePictureFirst() {
        val jpeg = byteArrayOf(1, 2, 3)
        val frame = JSONObject(
            GeminiInterpreterProtocol.buildClientImageTurn(
                mimeType = GeminiInterpreterProtocol.IMAGE_MIME_TYPE,
                bytes = jpeg,
                text = "이 사진의 메뉴와 가격을 한국어로 정리해 줘.",
            ),
        )
        val content = frame.getJSONObject("clientContent")
        assertEquals(true, content.getBoolean("turnComplete"))
        val turn = content.getJSONArray("turns").getJSONObject(0)
        assertEquals("user", turn.getString("role"))
        val parts = turn.getJSONArray("parts")
        assertNotNull(parts.getJSONObject(0).optJSONObject("inlineData"))
        assertEquals(
            "이 사진의 메뉴와 가격을 한국어로 정리해 줘.",
            parts.getJSONObject(1).getString("text"),
        )
    }

    @Test
    fun theVideoFallbackSendsTheSameJpegAsARealtimeBlob() {
        val jpeg = byteArrayOf(4, 5)
        val frame = JSONObject(
            GeminiInterpreterProtocol.buildRealtimeBlob(
                "video",
                GeminiInterpreterProtocol.IMAGE_MIME_TYPE,
                jpeg,
            ),
        ).getJSONObject("realtimeInput").getJSONObject("video")
        assertEquals("image/jpeg", frame.getString("mimeType"))
        assertArrayEquals(jpeg, Base64.getDecoder().decode(frame.getString("data")))
    }
}
