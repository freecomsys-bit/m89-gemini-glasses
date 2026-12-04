package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.OneTouchMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.5's 🔍 정밀 사진 분석 path and the three one-touch modes behind it. The prompt reaches a
 * vision model and decides how carefully it reads a menu, so it is pinned here.
 */
class VisionAnalyzerTest {

    private val jpeg = byteArrayOf(11, 22, 33, 44)

    @Test
    fun theThreeModesAreTheChipsTheBriefAsksFor() {
        assertEquals(listOf("💬 일반", "🇯🇵 일본어", "📖 메뉴·가격"), OneTouchMode.entries.map { it.chip })
    }

    @Test
    fun eachModeAsksItsOwnPhotoQuestionAndItsOwnAnalysis() {
        assertEquals(OneTouchMode.entries.size, OneTouchMode.entries.map { it.imagePrompt() }.distinct().size)
        assertEquals(OneTouchMode.entries.size, OneTouchMode.entries.map { it.analysisPrompt() }.distinct().size)
        assertTrue(OneTouchMode.JAPANESE.imagePrompt().contains("일본어"))
        assertTrue(OneTouchMode.MENU.imagePrompt().contains("가격"))
    }

    @Test
    fun theAnalysisPromptAsksForEveryCharacterAndPriceAndNoGuessing() {
        OneTouchMode.entries.forEach { mode ->
            val prompt = mode.analysisPrompt()
            assertTrue("$mode must read the text", prompt.contains("글자"))
            assertTrue("$mode must not guess", prompt.contains("추측하지 말고"))
            assertTrue("$mode must answer in Korean", prompt.contains("한국어"))
        }
        assertTrue(OneTouchMode.MENU.analysisPrompt().contains("모든 항목과 가격"))
        assertTrue(OneTouchMode.JAPANESE.analysisPrompt().contains("원문과 한국어 번역"))
    }

    @Test
    fun theGeminiRequestCarriesTheImageAndThePrompt() {
        val body = VisionAnalyzer.buildGeminiBody(jpeg, "이 사진을 읽어 줘.")
        val parts = body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertEquals("이 사진을 읽어 줘.", parts.getJSONObject(0).getString("text"))
        val inline = parts.getJSONObject(1).getJSONObject("inlineData")
        assertEquals("image/jpeg", inline.getString("mimeType"))
        assertEquals(jpeg.toList(), java.util.Base64.getDecoder().decode(inline.getString("data")).toList())
        // Search grounding is on for the first attempt and dropped for the retry.
        assertEquals(1, body.getJSONArray("tools").length())
        assertEquals(false, VisionAnalyzer.buildGeminiBody(jpeg, "x", useSearch = false).has("tools"))
    }

    @Test
    fun theGeminiRequestAsksForTheThinkingSettingTheModelTakes() {
        // A 400 is retried with the grounding or the thinking block left out, one at a time, so
        // each switch has to be able to produce a body of its own.
        val full = VisionAnalyzer.buildGeminiBody(jpeg, "x")
        val thinking = full.getJSONObject("generationConfig").getJSONObject("thinkingConfig")
        assertEquals("LOW", thinking.getString("thinkingLevel"))
        // Deprecated sampling parameter: ignored on Gemini 3 today, an error later.
        assertEquals(false, full.getJSONObject("generationConfig").has("temperature"))

        val noThinking = VisionAnalyzer.buildGeminiBody(jpeg, "x", useThinking = false)
        assertEquals(false, noThinking.getJSONObject("generationConfig").has("thinkingConfig"))
        assertEquals(1, noThinking.getJSONArray("tools").length())

        val neither = VisionAnalyzer.buildGeminiBody(jpeg, "x", useSearch = false, useThinking = false)
        assertEquals(false, neither.has("tools"))
        assertEquals(1_200, neither.getJSONObject("generationConfig").getInt("maxOutputTokens"))

        // The 2.5 last resort still takes the retired budget form.
        val old = VisionAnalyzer.buildGeminiBody(jpeg, "x", model = "gemini-2.5-flash-lite")
        assertEquals(
            0,
            old.getJSONObject("generationConfig")
                .getJSONObject("thinkingConfig")
                .getInt("thinkingBudget"),
        )
    }

    @Test
    fun theGeminiAnswerIsReadFromEveryCandidatePart() {
        val raw = """
            {"candidates":[{"content":{"parts":[{"text":"메뉴판이다."},{"text":"우동 8,000원"}]}}]}
        """.trimIndent()
        assertEquals("메뉴판이다.\n우동 8,000원", VisionAnalyzer.parseGeminiText(raw))
        assertEquals("", VisionAnalyzer.parseGeminiText("{}"))
    }

    @Test
    fun theOpenAiRequestUsesTheVisionMessageShape() {
        val body = VisionAnalyzer.buildOpenAiBody("gpt-4o-mini", jpeg, "가격을 읽어 줘.")
        assertEquals("gpt-4o-mini", body.getString("model"))
        val content = body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals("text", content.getJSONObject(0).getString("type"))
        val image = content.getJSONObject(1)
        assertEquals("image_url", image.getString("type"))
        assertTrue(
            image.getJSONObject("image_url").getString("url").startsWith("data:image/jpeg;base64,"),
        )
        assertEquals("high", image.getJSONObject("image_url").getString("detail"))
    }

    @Test
    fun theOpenAiAnswerIsReadFromTheChoiceContent() {
        val raw = """{"choices":[{"message":{"content":"우동 8,000원"}}]}"""
        assertEquals("우동 8,000원", VisionAnalyzer.parseOpenAiText(raw))
        assertEquals("", VisionAnalyzer.parseOpenAiText("not json"))
    }

    @Test
    fun theModelChainAsksForTheCurrentGoogleModels() {
        assertEquals("gemini-3.8-flash", VisionAnalyzer.GEMINI_MODELS.first())
        assertEquals(
            listOf(
                "gemini-3.8-flash",
                "gemini-3.5-flash-lite",
                "gemini-3.6-flash",
                "gemini-3-flash-preview",
                "gemini-2.5-flash-lite",
            ),
            VisionAnalyzer.GEMINI_MODELS,
        )
        // 2.5 Flash and 2.5 Pro are retired: a photo must not wait for their 404.
        assertTrue(VisionAnalyzer.GEMINI_MODELS.none { it == "gemini-2.5-flash" || it == "gemini-2.5-pro" })
        assertEquals(listOf("gpt-4o-mini", "gpt-4o"), VisionAnalyzer.OPENAI_MODELS)
    }

    @Test
    fun thePhotoIsScaledTo1024PixelsAndNeverUpscaled() {
        assertEquals(2, SmartPhoneCamera.sampleSize(4000, 3000, 1024))
        assertEquals(1, SmartPhoneCamera.sampleSize(1024, 768, 1024))
        assertEquals(1, SmartPhoneCamera.sampleSize(0, 0, 1024))
        assertEquals(1024, SmartPhoneCamera.MAX_DIMENSION)
    }

    @Test
    fun aToolMessageWithoutAnIdIsIgnored() {
        val raw = """{"toolCall":{"functionCalls":[{"name":"take_photo"}]}}"""
        val events = GeminiInterpreterProtocol.parseServerMessage(raw)
        assertEquals(0, events?.filterIsInstance<InterpreterEvent.ToolCall>()?.size ?: 0)
    }

    @Test
    fun aMissingPhotoAnswerSaysSoInsteadOfDroppingTheCall() {
        val response = JSONObject(
            GeminiInterpreterProtocol.buildToolResponse(
                callId = "call-2",
                name = "take_photo",
                payload = JSONObject().put("status", "error").put("message", "사진을 찍지 못했다"),
            ),
        ).getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
        assertEquals("error", response.getJSONObject("response").getString("status"))
    }
}
