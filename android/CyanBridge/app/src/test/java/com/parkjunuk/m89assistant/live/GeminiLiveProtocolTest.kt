package com.parkjunuk.m89assistant.live

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks the Gemini Live wire format 1.0.6 depends on: the camera tool declaration, the incoming
 * `toolCall` / `toolCallCancellation` messages, and the multimodal `toolResponse` that carries the
 * glasses photo. No network: these read the JSON the app sends and the frames it must understand.
 */
class GeminiLiveProtocolTest {

    private fun setup(profile: GeminiLiveProtocol.SetupProfile): JSONObject =
        JSONObject(
            GeminiLiveProtocol.buildSetup(
                model = "models/gemini-4-live",
                language = "ko-KR",
                voice = "Kore",
                systemPrompt = "짧게 답한다.",
                profile = profile,
            ),
        ).getJSONObject("setup")

    private fun functionDeclaration(setup: JSONObject): JSONObject {
        val tools = setup.getJSONArray("tools")
        for (index in 0 until tools.length()) {
            val declarations = tools.getJSONObject(index).optJSONArray("functionDeclarations")
            if (declarations != null && declarations.length() > 0) return declarations.getJSONObject(0)
        }
        throw AssertionError("setup has no function declaration")
    }

    @Test
    fun fullSetupDeclaresTheCameraToolBeforeTheSessionStarts() {
        val setup = setup(GeminiLiveProtocol.SetupProfile.FULL)
        val declaration = functionDeclaration(setup)
        assertEquals("take_photo", declaration.getString("name"))
        // BLOCKING is what makes the model wait for the picture instead of talking first.
        assertEquals("BLOCKING", declaration.getString("behavior"))
        // v1beta schemas use the uppercase type name.
        assertEquals("OBJECT", declaration.getJSONObject("parameters").getString("type"))
        assertTrue(declaration.getString("description").contains("BEFORE you answer"))
        // No arguments: one gesture, one photo.
        assertEquals(0, declaration.getJSONObject("parameters").getJSONObject("properties").length())
    }

    @Test
    fun fullSetupKeepsLiveSearchNextToTheCameraTool() {
        val tools = setup(GeminiLiveProtocol.SetupProfile.FULL).getJSONArray("tools")
        assertEquals(2, tools.length())
        assertNotNull(tools.getJSONObject(0).optJSONObject("googleSearch"))
    }

    @Test
    fun theMinimalFallbackStillHasTheCameraTool() {
        val setup = setup(GeminiLiveProtocol.SetupProfile.MINIMAL)
        assertEquals("take_photo", functionDeclaration(setup).getString("name"))
        // The optional extras stay out of the fallback.
        assertFalse(setup.has("realtimeInputConfig"))
        assertFalse(setup.has("contextWindowCompression"))
        val tools = setup.getJSONArray("tools")
        assertEquals(1, tools.length())
        assertFalse(tools.getJSONObject(0).has("googleSearch"))
    }

    @Test
    fun theBareFallbackIsTheOnlyOneWithoutTools() {
        assertFalse(setup(GeminiLiveProtocol.SetupProfile.BARE).has("tools"))
    }

    @Test
    fun theCameraRuleDoesNotDependOnTheUsersOwnPrompt() {
        val instruction = setup(GeminiLiveProtocol.SetupProfile.FULL)
            .getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertTrue(instruction.contains("take_photo"))
        assertTrue(instruction.contains("Never call take_photo for weather"))
        // A session without the tool must not be told to call it.
        val bareInstruction = setup(GeminiLiveProtocol.SetupProfile.BARE)
            .getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertFalse(bareInstruction.contains("call take_photo"))
    }

    @Test
    fun parsesTheToolCallTheServerSends() {
        val events = GeminiLiveProtocol.parseServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"call-1","name":"take_photo","args":{}}]}}""",
        )
        val call = (events?.single() as LiveServerEvent.ToolCall).calls.single()
        assertEquals("call-1", call.id)
        assertEquals("take_photo", call.name)
        assertNotNull(call.args)
    }

    @Test
    fun parsesACancelledToolCallSoNoResponseIsSent() {
        val events = GeminiLiveProtocol.parseServerMessage(
            """{"toolCallCancellation":{"ids":["call-1","call-2"]}}""",
        )
        assertEquals(
            listOf("call-1", "call-2"),
            (events?.single() as LiveServerEvent.ToolCallCancellation).ids,
        )
    }

    @Test
    fun aToolCallBeforeAnyServerContentIsStillRead() {
        // `toolCall` is a top-level message, not part of `serverContent`: the old parser stopped at
        // the missing serverContent and the model was left waiting for its photo.
        val events = GeminiLiveProtocol.parseServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"c","name":"take_photo"}]}}""",
        )
        assertEquals(1, events?.size)
    }

    @Test
    fun theToolResponseMatchesTheCallAndCarriesThePhoto() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0, 1, 2, 3)
        val response = JSONObject(
            GeminiLiveProtocol.buildToolResponse(
                callId = "call-1",
                name = "take_photo",
                payload = JSONObject().put("status", "ok"),
                image = jpeg,
            ),
        ).getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("call-1", response.getString("id"))
        assertEquals("take_photo", response.getString("name"))
        assertEquals("ok", response.getJSONObject("response").getString("status"))
        val inline = response.getJSONArray("parts").getJSONObject(0).getJSONObject("inlineData")
        assertEquals("image/jpeg", inline.getString("mimeType"))
        // The schema puts media in `parts`, never inside the `response` JSON object.
        assertFalse(response.getJSONObject("response").has("parts"))
        assertArrayEquals(
            jpeg,
            java.util.Base64.getDecoder().decode(inline.getString("data")),
        )
    }

    @Test
    fun aFailedCaptureIsReportedWithoutAPhoto() {
        val response = JSONObject(
            GeminiLiveProtocol.buildToolResponse(
                callId = "call-2",
                name = "take_photo",
                payload = JSONObject().put("status", "error"),
                image = null,
            ),
        ).getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertFalse(response.has("parts"))
        assertEquals("error", response.getJSONObject("response").getString("status"))
    }

    @Test
    fun aPhotoQuestionIsOneOrderedTurnWithTheImageFirst() {
        val content = JSONObject(
            GeminiLiveProtocol.buildClientImageTurn("image/jpeg", byteArrayOf(1, 2), "이거 뭐야"),
        ).getJSONObject("clientContent")
        assertTrue(content.getBoolean("turnComplete"))
        val parts = content.getJSONArray("turns").getJSONObject(0)
            .also { assertEquals("user", it.getString("role")) }
            .getJSONArray("parts")
        assertEquals("image/jpeg", parts.getJSONObject(0).getJSONObject("inlineData").getString("mimeType"))
        assertEquals("이거 뭐야", parts.getJSONObject(1).getString("text"))
    }

    @Test
    fun aLookAtThisQuestionAlwaysTakesANewPhotoEvenWithAnEarlierOne() {
        val instruction = setup(GeminiLiveProtocol.SetupProfile.FULL)
            .getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        // 1.0.7-m89: "이게 뭐야" used to be answered from the 📸 photo the session was primed
        // with. The rule now asks for a fresh capture, with the user's own words as the trigger.
        assertTrue(instruction.contains("always needs a NEW photo"))
        assertTrue(instruction.contains("이거 뭐야"))
        assertTrue(instruction.contains("even if an earlier photo is already in this conversation"))
        assertTrue(instruction.contains("아까 그 사진"))
        // And the tool description carries the same rule, not only the system instruction.
        val description = functionDeclaration(setup(GeminiLiveProtocol.SetupProfile.FULL))
            .getString("description")
        assertTrue(description.contains("always needs a NEW photo"))
        assertTrue(description.contains("earlier photo"))
    }

    @Test
    fun theFullSetupAnswersQuicklyNowThatTalkTakesNoPhoto() {
        val detection = setup(GeminiLiveProtocol.SetupProfile.FULL)
            .getJSONObject("realtimeInputConfig")
            .getJSONObject("automaticActivityDetection")
        assertEquals(500, detection.getInt("silenceDurationMs"))
        assertFalse(detection.getBoolean("disabled"))
    }
}
