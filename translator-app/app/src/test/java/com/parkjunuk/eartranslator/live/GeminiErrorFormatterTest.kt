package com.parkjunuk.eartranslator.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.11: one clear Korean sentence when Gemini has no capacity left.
 *
 * The wording is checked here so the translator, the photo analyzer, the live interpreter and the
 * 키 확인 probe cannot drift apart again — every one of them answers with
 * [GeminiErrorFormatter.QUOTA_EXHAUSTED] or [GeminiErrorFormatter.RATE_LIMITED].
 */
class GeminiErrorFormatterTest {

    private fun kind(code: Int, detail: String?) = GeminiErrorFormatter.kindOf(code, detail)

    @Test
    fun aBare429IsAnExhaustedAllowance() {
        assertEquals(GeminiErrorFormatter.Kind.EXHAUSTED, kind(429, null))
        assertEquals(GeminiErrorFormatter.QUOTA_EXHAUSTED, GeminiErrorFormatter.quotaMessage(429))
    }

    @Test
    fun theDailyQuotaMessageFromGoogleIsAnExhaustedAllowance() {
        val body = """
            {"error":{"code":429,"message":"You exceeded your current quota, please check your plan
            and billing details. Quota exceeded for quota metric 'Generate Content API requests per
            day' and limit 'GenerateContentRequestsPerDayPerProjectPerModel-FreeTier' of 250 per day.",
            "status":"RESOURCE_EXHAUSTED"}}
        """.trimIndent()
        assertEquals(GeminiErrorFormatter.Kind.EXHAUSTED, kind(429, body))
    }

    @Test
    fun thePerMinuteQuotaMessageIsARateLimitNotAnExhaustedAllowance() {
        val body = """
            {"error":{"code":429,"message":"Quota exceeded for quota metric 'Generate Content API
            requests per minute' and limit 'GenerateContentRequestsPerMinutePerProjectPerUserPerModel
            -FreeTier' of 15 per minute.","status":"RESOURCE_EXHAUSTED"}}
        """.trimIndent()
        assertEquals(GeminiErrorFormatter.Kind.PER_MINUTE, kind(429, body))
        assertEquals(GeminiErrorFormatter.RATE_LIMITED, GeminiErrorFormatter.message(GeminiErrorFormatter.Kind.PER_MINUTE))
    }

    @Test
    fun everyPerMinuteSpellingGoogleUsesIsRecognised() {
        val details = listOf(
            "requests per minute exceeded",
            "GenerateRequestsPerMinutePerProject",
            "per_minute quota",
            "RPM exceeded",
            "TPM exceeded",
        )
        for (detail in details) {
            assertEquals(detail, GeminiErrorFormatter.Kind.PER_MINUTE, kind(429, detail))
        }
    }

    @Test
    fun thePerDaySpellingFallsBackToTheExhaustedSentence() {
        for (detail in listOf("per day", "PerDay", "RPD", "daily quota", "requests per day")) {
            assertEquals(detail, GeminiErrorFormatter.Kind.EXHAUSTED, kind(429, detail))
        }
    }

    @Test
    fun theLiveSocketCodesCountWhenTheWordsSayQuota() {
        // Google closes an out-of-quota Live socket with 1011 and describes it in the reason.
        assertEquals(
            GeminiErrorFormatter.Kind.EXHAUSTED,
            kind(1011, "{\"error\":{\"code\":429,\"status\":\"RESOURCE_EXHAUSTED\"}}"),
        )
        assertEquals(
            GeminiErrorFormatter.Kind.EXHAUSTED,
            kind(1008, "RESOURCE_EXHAUSTED: quota exceeded"),
        )
        assertEquals(
            GeminiErrorFormatter.Kind.PER_MINUTE,
            kind(1011, "rate limit exceeded, requests per minute"),
        )
    }

    @Test
    fun aBareLiveCloseIsNotReportedAsAQuotaProblem() {
        // 1011/1008 alone can be a server hiccup or a refused setup: those keep reconnecting.
        assertEquals(GeminiErrorFormatter.Kind.NONE, kind(1011, ""))
        assertEquals(GeminiErrorFormatter.Kind.NONE, kind(1011, "Received RST_STREAM with code 2"))
        assertEquals(GeminiErrorFormatter.Kind.NONE, kind(1008, "policy violation"))
        assertEquals(GeminiErrorFormatter.Kind.NONE, kind(1008, null))
        assertNull(GeminiErrorFormatter.quotaMessage(1011))
    }

    @Test
    fun aBadRequestIsNotAQuotaProblem() {
        // A prompt that is too long or a refused thinking block must keep its own message.
        assertEquals(
            GeminiErrorFormatter.Kind.NONE,
            kind(400, "Request payload size exceeds the limit: 20MB."),
        )
        assertEquals(GeminiErrorFormatter.Kind.NONE, kind(404, "models/gemini-2.5-flash is not found"))
        assertEquals(GeminiErrorFormatter.Kind.NONE, kind(401, "API key not valid"))
        assertEquals(GeminiErrorFormatter.Kind.NONE, kind(503, "The model is overloaded. Please try again later."))
        assertNull(GeminiErrorFormatter.quotaMessage(400, "요청이 거부되었습니다"))
    }

    @Test
    fun aQuotaWordOnAnotherStatusIsStillReported() {
        // Google sometimes refuses a quota with 403 instead of 429.
        assertEquals(
            GeminiErrorFormatter.Kind.EXHAUSTED,
            kind(403, "{\"error\":{\"code\":403,\"message\":\"Quota exceeded for quota metric\"}}"),
        )
        assertEquals(
            GeminiErrorFormatter.QUOTA_EXHAUSTED,
            GeminiErrorFormatter.quotaMessage(403, "Quota exceeded for quota metric"),
        )
    }

    @Test
    fun theSentencesCarryAllThreeFacts() {
        val message = GeminiErrorFormatter.QUOTA_EXHAUSTED
        // 용량을 다 썼다
        assertTrue(message, message.contains("모두 썼거나 무료 용량이 소진되었습니다"))
        // 오후 5시(태평양 자정)에 초기화
        assertTrue(message, message.contains("오후 5시"))
        assertTrue(message, message.contains("태평양 자정"))
        assertTrue(message, message.contains("초기화"))
        // 유료 키 또는 OpenAI 전환
        assertTrue(message, message.contains("유료 키"))
        assertTrue(message, message.contains("OpenAI"))
        // Two lines so the card can show it without one long run-on sentence.
        assertEquals(2, message.lines().size)
    }

    @Test
    fun theRateLimitSentenceSaysHowLongToWait() {
        val message = GeminiErrorFormatter.RATE_LIMITED
        assertTrue(message, message.contains("너무 빠릅니다"))
        assertTrue(message, message.contains("10~30초"))
        assertFalse(message, message.contains("오후 5시"))
    }

    @Test
    fun theNoMessageCaseAsksForNothing() {
        assertNull(GeminiErrorFormatter.message(GeminiErrorFormatter.Kind.NONE))
        assertNull(GeminiErrorFormatter.quotaMessage(200, "ok"))
    }

    @Test
    fun theErrorFrameCodeIsReadSoTheKindIsDecidedByIt() {
        val frame = """{"error":{"code":429,"message":"Resource has been exhausted","status":"RESOURCE_EXHAUSTED"}}"""
        assertEquals(429, GeminiErrorFormatter.codeIn(frame))
        assertEquals(0, GeminiErrorFormatter.codeIn("not json"))
        assertEquals(0, GeminiErrorFormatter.codeIn(null))
        // The Live frame carries the code, so a bare "quota" message with 429 is exhausted.
        assertEquals(
            GeminiErrorFormatter.Kind.EXHAUSTED,
            GeminiErrorFormatter.kindOf(GeminiErrorFormatter.codeIn(frame), ""),
        )
    }
}
