package com.parkjunuk.eartranslator.lens

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules that keep a Gemini answer attached to the right box. If any of these break, one sign's
 * Korean lands on another sign — worse than no translation, so the frame is refused instead.
 */
class LensCloudFormatTest {

    @Test
    fun theRequestCarriesEveryBoxWithItsIndex() {
        val body = LensCloudFormat.geminiBody(
            texts = listOf("出口", "入口"),
            sourceLabel = "일본어",
            maxTokens = 600,
        )
        val parts = body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        val prompt = parts.getJSONObject(0).getString("text")
        assertTrue(prompt.contains("2개"))
        assertTrue(prompt.contains("일본어"))
        assertTrue(prompt.contains("""[{"i":0,"text":"出口"},{"i":1,"text":"入口"}]"""))
        assertEquals(600, body.getJSONObject("generationConfig").getInt("maxOutputTokens"))
    }

    @Test
    fun thePromptAsksForTheSameCountInTheSameOrder() {
        val prompt = LensCloudFormat.geminiPrompt(3, null)
        assertTrue(prompt.contains("3개"))
        assertTrue(prompt.contains("같은 개수"))
        assertTrue(prompt.contains("i 순서"))
    }

    @Test
    fun anAnswerOfExactlyTheRightLengthIsAccepted() {
        val answer = """```json
            ["출구", "입구"]
        ```"""
        assertEquals(listOf("출구", "입구"), LensCloudFormat.parseGeminiAnswer(answer, 2))
    }

    @Test
    fun anAnswerInObjectsWithTextFieldsIsAccepted() {
        assertEquals(
            listOf("출구", "입구"),
            LensCloudFormat.parseGeminiAnswer("""[{"i":0,"text":"출구"},{"i":1,"text":"입구"}]""", 2),
        )
    }

    @Test
    fun aShortLongOrBrokenAnswerIsRefused() {
        assertNull(LensCloudFormat.parseGeminiAnswer("""["출구"]""", 2))
        assertNull(LensCloudFormat.parseGeminiAnswer("""["출구","입구","안내"]""", 2))
        assertNull(LensCloudFormat.parseGeminiAnswer("번역하기 어렵습니다", 2))
        assertNull(LensCloudFormat.parseGeminiAnswer("", 2))
    }

    @Test
    fun theRestEnvelopeIsReadForItsText() {
        val raw = JSONObject()
            .put(
                "candidates",
                org.json.JSONArray().put(
                    JSONObject().put(
                        "content",
                        JSONObject().put(
                            "parts",
                            org.json.JSONArray().put(JSONObject().put("text", """["출구","입구"]""")),
                        ),
                    ),
                ),
            )
            .toString()
        assertEquals("""["출구","입구"]""", LensCloudFormat.geminiText(raw))
        assertEquals("", LensCloudFormat.geminiText("{}"))
    }

    @Test
    fun theGoogleFormRepeatsQOncePerBoxAndNamesTheSourceOnlyWhenKnown() {
        val form = LensCloudFormat.googleForm(listOf("出口", "入口"), "ja")
        // q twice, then target, format and source: five name/value pairs.
        assertEquals(5, form.size)
        assertEquals("q", form.name(0))
        assertEquals("出口", form.value(0))
        assertEquals("q", form.name(1))
        assertEquals("入口", form.value(1))

        val auto = LensCloudFormat.googleForm(listOf("出口"), null)
        // q, target, format — and no source, so Google detects the language itself.
        assertEquals(3, auto.size)
        assertTrue((0 until auto.size).none { auto.name(it) == "source" })
        val targetIndex = (0 until auto.size).first { auto.name(it) == "target" }
        assertEquals("ko", auto.value(targetIndex))
    }

    @Test
    fun theGoogleAnswerIsUnescapedAndMustMatchTheCount() {
        val raw = JSONObject()
            .put(
                "data",
                JSONObject().put(
                    "translations",
                    org.json.JSONArray()
                        .put(JSONObject().put("translatedText", "&#39;출구&#39; &amp; 안내"))
                        .put(JSONObject().put("translatedText", "입구")),
                ),
            )
            .toString()
        assertEquals(listOf("'출구' & 안내", "입구"), LensCloudFormat.parseGoogleAnswer(raw, 2))
        assertNull(LensCloudFormat.parseGoogleAnswer(raw, 3))
        assertEquals("a < b & c", LensCloudFormat.htmlUnescape("a &lt; b &amp; c"))
    }

    @Test
    fun aFrameIsAssembledOnlyWhenEveryMissingBoxWasAnswered() {
        val cached = listOf("출구", null, "라멘")
        val plan = LensBatch.plan(listOf("出口", "入口", "ラーメン"), cached)
        assertEquals(listOf(1), plan.missing)
        assertEquals(listOf("入口"), plan.texts)

        val merged = LensBatch.assemble(cached, plan.missing, listOf("입구"))
        assertNotNull(merged)
        assertEquals(listOf("출구", "입구", "라멘"), merged)

        assertNull(LensBatch.assemble(cached, plan.missing, emptyList()))
        assertNull(LensBatch.assemble(cached, plan.missing, listOf("입구", "여분")))
    }

    @Test
    fun anEmptyAnswerLeavesTheFrameUntranslated() {
        assertTrue(!LensBatch.hasTranslation(listOf(null, "", null)))
        assertTrue(LensBatch.hasTranslation(listOf(null, "입구")))
    }

    @Test
    fun theThrottleLetsOneRequestThroughPerInterval() {
        var now = 1_000L
        val throttle = LensThrottle(1_000L) { now }
        assertTrue(throttle.tryAcquire())
        now += 300
        assertTrue(!throttle.tryAcquire())
        assertEquals(700L, throttle.waitMs())
        now += 700
        assertTrue(throttle.tryAcquire())
    }

    @Test
    fun aDownloadFailureSaysWhatToDoAndKeepsTheCode() {
        assertEquals(
            "네트워크가 끊겼거나 내려받기가 차단되었습니다",
            LensModelFailure.summary(17, "network unavailable"),
        )
        assertEquals("저장 공간이 부족합니다", LensModelFailure.summary(101, null))
        assertTrue(LensModelFailure.detail(17, "network unavailable").contains("코드 17"))
        val failed = LensModelState.failed(
            summary = LensModelFailure.summary(17, "network unavailable"),
            detail = LensModelFailure.detail(17, "network unavailable"),
        )
        assertTrue(failed.failed)
        assertTrue(failed.canRetry)
        assertTrue(failed.message.contains("네트워크"))
    }

    @Test
    fun geminiIsTheDefaultEngineAndGoogleIsNotSelectableYet() {
        assertEquals(LensEngineKind.GEMINI, LensEngineKind.fromName(null))
        assertEquals(LensEngineKind.GEMINI, LensEngineKind.DEFAULT)
        assertTrue(!LensEngineKind.GOOGLE.selectable)
        assertTrue(LensEngineKind.FAST.selectable)
        assertEquals(LensEngineKind.FAST, LensEngineKind.fromName("FAST"))
    }
}
