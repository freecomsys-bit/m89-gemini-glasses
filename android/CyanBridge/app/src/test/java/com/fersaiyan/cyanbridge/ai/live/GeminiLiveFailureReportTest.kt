package com.fersaiyan.cyanbridge.ai.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GeminiLiveFailureReportTest {
    @Test
    fun `a rejected setup report names the close code and keeps the server error`() {
        val report = GeminiLiveFailureReports.setupRejected(
            model = "models/gemini-4-live",
            profile = GeminiLiveProtocol.SetupProfile.FULL,
            attempts = 2,
            closeCode = 1007,
            closeReason = "Invalid JSON payload received",
            serverError = """{"code":1007,"message":"Unknown name \"speechConfig\" at 'setup'"}""",
            httpCode = null,
            httpBody = null,
            setupJson = """{"setup":{"model":"models/gemini-4-live"}}""",
        )

        assertTrue("code is in the headline: ${report.headline}", report.headline.contains("1007"))
        assertTrue(report.detail.contains("종료 코드: 1007"))
        assertTrue(report.detail.contains("speechConfig"))
        assertTrue(report.detail.contains("보낸 setup"))
        assertTrue(report.detail.contains("모델: models/gemini-4-live"))
    }

    @Test
    fun `handshake and setup timeouts read differently`() {
        val handshake = GeminiLiveFailureReports.setupTimeout(
            model = "models/gemini-4-live",
            profile = GeminiLiveProtocol.SetupProfile.FULL,
            attempts = 1,
            setupJson = null,
            timeoutMs = 20_000L,
            handshakeStage = true,
        )
        val setup = GeminiLiveFailureReports.setupTimeout(
            model = "models/gemini-4-live",
            profile = GeminiLiveProtocol.SetupProfile.FULL,
            attempts = 1,
            setupJson = null,
            timeoutMs = 25_000L,
            handshakeStage = false,
        )

        assertTrue(handshake.headline.contains("핸드셰이크"))
        assertTrue(handshake.headline.contains("20초"))
        assertTrue(setup.headline.contains("setupComplete"))
        assertTrue(setup.headline.contains("25초"))
    }

    @Test
    fun `an http refusal is reported with its status`() {
        val report = GeminiLiveFailureReports.handshakeFailed(
            model = "models/gemini-4-live",
            httpCode = 403,
            httpBody = """{"error":{"code":403,"message":"PERMISSION_DENIED"}}""",
            message = "Forbidden",
            setupJson = null,
        )

        assertTrue(report.headline.contains("HTTP 403"))
        assertTrue(report.detail.contains("PERMISSION_DENIED"))
    }

    @Test
    fun `copy text keeps the headline first and redacts credentials`() {
        val report = GeminiLiveFailureReports.handshakeFailed(
            model = "models/gemini-4-live",
            httpCode = 400,
            httpBody = "wss://example/ws?key=AIzaSECRET value&access_token=ya29.TOKEN",
            message = "key=AIzaSECRET",
            setupJson = null,
        )

        assertTrue(report.copyText.startsWith(report.headline))
        assertFalse(report.copyText.contains("AIzaSECRET"))
        assertFalse(report.copyText.contains("ya29.TOKEN"))
        assertTrue(report.copyText.contains("key=***"))
    }

    @Test
    fun `redaction leaves ordinary text alone`() {
        assertEquals(
            """{"model":"models/gemini-4-live"}""",
            GeminiLiveFailureReports.redact("""{"model":"models/gemini-4-live"}"""),
        )
    }
}
