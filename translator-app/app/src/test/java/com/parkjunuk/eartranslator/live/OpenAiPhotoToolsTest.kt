package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.5's phone-camera path on OpenAI Realtime: the `take_photo` function, the photo arriving as
 * its own `input_image` item, and the frames that answer one tool call. No network.
 */
class OpenAiPhotoToolsTest {

    private fun session(
        mode: AssistantMode = AssistantMode.ASSISTANT,
        toolProfile: ToolProfile = ToolProfile.SEARCH_AND_CAMERA,
    ): JSONObject = JSONObject(
        OpenAiInterpreterProtocol.buildSessionUpdate(
            listen = com.parkjunuk.eartranslator.prefs.ListenLanguage.AUTO,
            voice = "marin",
            transcribeModel = "gpt-4o-mini-transcribe",
            mode = mode,
            toolProfile = toolProfile,
        ),
    ).getJSONObject("session")

    @Test
    fun theAssistantRegistersTheTakePhotoFunction() {
        val tools = session().getJSONArray("tools")
        val camera = (0 until tools.length())
            .map { tools.getJSONObject(it) }
            .first { it.getString("name") == "take_photo" }
        assertEquals("function", camera.getString("type"))
        assertEquals(0, camera.getJSONObject("parameters").getJSONArray("required").length())
        assertTrue(camera.getString("description").contains("NEW photo"))
    }

    @Test
    fun aCameraOnlySessionKeepsTheCameraWithoutSearch() {
        val tools = session(toolProfile = ToolProfile.CAMERA_ONLY).getJSONArray("tools")
        assertEquals(1, tools.length())
        assertEquals("take_photo", tools.getJSONObject(0).getString("name"))
    }

    @Test
    fun theAssistantInstructionCarriesTheCameraRule() {
        assertTrue(session().getString("instructions").contains("call take_photo ONCE"))
        assertTrue(
            session(toolProfile = ToolProfile.NONE).getString("instructions")
                .contains("no camera tool"),
        )
    }

    @Test
    fun aToolCallForTakePhotoIsRecognised() {
        val raw = """
            {"type":"response.function_call_arguments.done","name":"take_photo",
             "call_id":"call-9","arguments":"{}"}
        """.trimIndent()
        val events = OpenAiInterpreterProtocol.parseServerMessage(raw)
        val call = events?.filterIsInstance<OpenAiInterpreterEvent.FunctionCall>()?.firstOrNull()
        assertNotNull(call)
        assertEquals("take_photo", call!!.name)
        assertEquals("call-9", call.callId)
    }

    @Test
    fun thePhotoQuestionIsAnInputImageThenAnInputText() {
        val jpeg = byteArrayOf(3, 2, 1)
        val frame = JSONObject(
            OpenAiInterpreterProtocol.buildImageTurn(jpeg, "이 메뉴판을 한국어로 읽어 줘."),
        )
        assertEquals("conversation.item.create", frame.getString("type"))
        val item = frame.getJSONObject("item")
        assertEquals("message", item.getString("type"))
        assertEquals("user", item.getString("role"))
        val content = item.getJSONArray("content")
        val image = content.getJSONObject(0)
        assertEquals("input_image", image.getString("type"))
        assertEquals("high", image.getString("detail"))
        assertTrue(image.getString("image_url").startsWith("data:image/jpeg;base64,"))
        assertEquals(
            jpeg.toList(),
            Base64.getDecoder().decode(image.getString("image_url").substringAfter(",")).toList(),
        )
        assertEquals("input_text", content.getJSONObject(1).getString("type"))
    }

    @Test
    fun theToolAnswerIsItsOwnItemSoThePhotoCanFollowIt() {
        val item = JSONObject(
            OpenAiInterpreterProtocol.buildFunctionCallOutputItem("call-9", "{\"status\":\"ok\"}"),
        )
        assertEquals("conversation.item.create", item.getString("type"))
        val payload = item.getJSONObject("item")
        assertEquals("function_call_output", payload.getString("type"))
        assertEquals("call-9", payload.getString("call_id"))
        assertEquals("{\"status\":\"ok\"}", payload.getString("output"))
    }

    @Test
    fun theAnswerIsAskedForAfterThePhotoIsIn() {
        val frame = JSONObject(OpenAiInterpreterProtocol.buildResponseCreate())
        assertEquals("response.create", frame.getString("type"))
        assertEquals(
            "audio",
            frame.getJSONObject("response").getJSONArray("output_modalities").getString(0),
        )
    }
}
