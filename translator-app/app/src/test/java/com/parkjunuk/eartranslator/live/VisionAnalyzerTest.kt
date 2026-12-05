package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.OneTouchMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 🔍 정밀 사진 분석 path and the six one-touch modes behind it. The prompt reaches a vision model
 * and decides how carefully it reads a menu, and the answer is shown on a card and spoken aloud,
 * so both are pinned here.
 */
class VisionAnalyzerTest {

    private val jpeg = byteArrayOf(11, 22, 33, 44)

    @Test
    fun theSixModesAreTheChipsTheBriefAsksFor() {
        assertEquals(
            listOf("💬 일반", "📖 메뉴·가격", "🇺🇸 영어", "🇯🇵 일본어", "🇨🇳 중국어", "🇵🇭 필리핀어"),
            OneTouchMode.entries.map { it.chip },
        )
        assertEquals(6, OneTouchMode.entries.size)
    }

    @Test
    fun eachModeAsksItsOwnPhotoQuestionAndItsOwnAnalysis() {
        assertEquals(OneTouchMode.entries.size, OneTouchMode.entries.map { it.imagePrompt() }.distinct().size)
        assertEquals(OneTouchMode.entries.size, OneTouchMode.entries.map { it.analysisPrompt() }.distinct().size)
        assertTrue(OneTouchMode.JAPANESE.imagePrompt().contains("일본어"))
        assertTrue(OneTouchMode.MENU.imagePrompt().contains("가격"))
    }

    @Test
    fun everyLanguageModeNamesItsOwnLanguageAndTranslatesIntoKorean() {
        val expected = mapOf(
            OneTouchMode.ENGLISH to "영어",
            OneTouchMode.JAPANESE to "일본어",
            OneTouchMode.CHINESE to "중국어",
            OneTouchMode.FILIPINO to "필리핀어",
        )
        expected.forEach { (mode, language) ->
            assertTrue("${mode.chip} asks for $language", mode.imagePrompt().contains(language))
            assertTrue("${mode.chip} answers in Korean", mode.imagePrompt().contains("한국어로 번역"))
            assertTrue("${mode.chip} keeps the original text", mode.analysisPrompt().contains("원문과 한국어 번역"))
            assertTrue("${mode.chip} names $language", mode.analysisPrompt().contains(language))
        }
        // The two question styles have no language of their own to name.
        assertTrue(OneTouchMode.GENERAL.analysisPrompt().contains("한국어"))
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
    fun everyAnalysisPromptAsksForPlainTextWithoutMarkdown() {
        OneTouchMode.entries.forEach { mode ->
            assertTrue("$mode must forbid markdown", mode.analysisPrompt().contains("마크다운 기호는 쓰지 않는다"))
        }
    }

    @Test
    fun theMarkdownOfAnAnswerNeverReachesTheCard() {
        // Exactly the shape of the 1.0.7 screenshot: a bullet whose first word was bold.
        val raw = """
            * **요약:** 우동집 메뉴판입니다.
            * **메뉴**
              * 가케우동 - 500원
            ### 참고
            `가케` 는 기본 우동입니다.
        """.trimIndent()
        val clean = VisionAnalyzer.cleanMarkdown(raw)
        assertEquals(
            listOf(
                "• 요약: 우동집 메뉴판입니다.",
                "• 메뉴",
                "  • 가케우동 - 500원",
                "참고",
                "가케 는 기본 우동입니다.",
            ),
            clean.lines(),
        )
        assertFalse(clean.contains("*"))
        assertFalse(clean.contains("#"))
        assertFalse(clean.contains("`"))
    }

    @Test
    fun anOrdinaryAnswerIsLeftAsItIs() {
        val plain = "메뉴판입니다.\n가케우동 500엔\n가장 무난한 것은 가케우동입니다."
        assertEquals(plain, VisionAnalyzer.cleanMarkdown(plain))
        assertEquals("", VisionAnalyzer.cleanMarkdown("   "))
        assertEquals("", VisionAnalyzer.cleanMarkdown(""))
    }

    @Test
    fun aRunOfBlankLinesBecomesOneBreak() {
        assertEquals("요약\n\n정리", VisionAnalyzer.cleanMarkdown("요약\n\n\n\n정리"))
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
    fun thePhotoIsScaledTo1920PixelsAndNeverUpscaled() {
        assertEquals(2, SmartPhoneCamera.sampleSize(4000, 3000, 1920))
        assertEquals(1, SmartPhoneCamera.sampleSize(1920, 1440, 1920))
        assertEquals(1, SmartPhoneCamera.sampleSize(0, 0, 1920))
        // 1.0.14: 1024 px made a 약병's small print a grey smear.
        assertEquals(1920, SmartPhoneCamera.MAX_DIMENSION)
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
