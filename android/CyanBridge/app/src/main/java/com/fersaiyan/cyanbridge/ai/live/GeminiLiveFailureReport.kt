package com.fersaiyan.cyanbridge.ai.live

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Why a Live session could not start, in words the user can read and copy.
 *
 * A key-only session used to fail silently: the service stopped, the notification and the in-app
 * stop banner disappeared, and nothing said what Google had answered. Every terminal start failure
 * now produces one of these — the headline is spoken and shown, the detail carries the close code,
 * the server's own error JSON and the setup that was sent, so the next patch starts from facts.
 */
data class GeminiLiveFailureReport(
    val headline: String,
    val detail: String,
) {
    /** Clipboard text: the headline first, then every fact that was collected. */
    val copyText: String get() = if (detail.isBlank()) headline else "$headline\n\n$detail"

    /** One-line form for the notification title / status text. */
    val short: String get() = headline.lineSequence().first().take(160)

    companion object {
        /** Longest detail kept for the dialog and the clipboard. */
        const val MAX_DETAIL_CHARS = 6_000

        /** What the failure screen shows when it was opened without one (older notification). */
        val UNKNOWN = GeminiLiveFailureReport(
            headline = "Gemini Live를 시작하지 못했습니다.",
            detail = "오류 내용이 남아 있지 않습니다. Live를 다시 실행해 주세요.",
        )
    }
}

/** Builds [GeminiLiveFailureReport]s from a failed Live start. Pure: no I/O, no clock beyond [nowText]. */
internal object GeminiLiveFailureReports {
    /** The last report of this process, for the failure screen opened from the notification. */
    @Volatile
    var last: GeminiLiveFailureReport? = null

    fun setupRejected(
        model: String,
        profile: GeminiLiveProtocol.SetupProfile,
        attempts: Int,
        closeCode: Int?,
        closeReason: String?,
        serverError: String?,
        httpCode: Int?,
        httpBody: String?,
        setupJson: String?,
    ): GeminiLiveFailureReport {
        val why = when (closeCode) {
            1007, 1008 -> "Google이 보낸 setup(세션 설정)을 거부했습니다"
            1003 -> "Google이 지원하지 않는 메시지 형식이라고 응답했습니다"
            else -> "Google이 Live 세션을 시작하지 않았습니다"
        }
        val headline = "$why (코드 ${closeCode ?: "없음"}). 세부 내용을 복사해 보내 주세요."
        return GeminiLiveFailureReport(headline, failureDetail(
            model = model,
            profile = profile,
            attempts = attempts,
            closeCode = closeCode,
            closeReason = closeReason,
            serverError = serverError,
            httpCode = httpCode,
            httpBody = httpBody,
            setupJson = setupJson,
        ))
    }

    fun setupTimeout(
        model: String,
        profile: GeminiLiveProtocol.SetupProfile,
        attempts: Int,
        setupJson: String?,
        timeoutMs: Long,
        handshakeStage: Boolean,
    ): GeminiLiveFailureReport {
        val seconds = timeoutMs / 1_000
        val headline = if (handshakeStage) {
            "Google과의 WebSocket 연결(핸드셰이크)이 ${seconds}초 안에 열리지 않았습니다. 세부 내용을 복사해 보내 주세요."
        } else {
            "Google이 ${seconds}초 안에 Live 준비 완료(setupComplete)를 보내지 않았습니다. 세부 내용을 복사해 보내 주세요."
        }
        return GeminiLiveFailureReport(headline, failureDetail(
            model = model,
            profile = profile,
            attempts = attempts,
            closeCode = null,
            closeReason = if (handshakeStage) "WebSocket 핸드셰이크 없음 (${seconds}초 경과)" else "setupComplete 없음 (${seconds}초 경과)",
            serverError = null,
            httpCode = null,
            httpBody = null,
            setupJson = setupJson,
            hint = if (handshakeStage) {
                "힌트: VPN, 사설 DNS, 안경과의 Wi-Fi Direct 연결 중 하나가 WebSocket 연결을 막을 수 있습니다. Wi-Fi를 끄고 LTE로 한 번 시도해 보세요."
            } else {
                "힌트: 연결은 열렸으나 Google이 setupComplete를 보내지 않았습니다. 보낸 setup의 필드가 이 모델과 맞는지 확인해 주세요."
            },
        ))
    }

    fun handshakeFailed(
        model: String,
        httpCode: Int?,
        httpBody: String?,
        message: String?,
        setupJson: String?,
    ): GeminiLiveFailureReport {
        val cause = when (httpCode) {
            400 -> "API 키나 모델 이름이 올바르지 않습니다"
            401, 403 -> "이 API 키로는 Live를 쓸 수 없습니다"
            404 -> "모델을 찾을 수 없습니다"
            429 -> "요청 한도를 넘었습니다"
            else -> "Google과 WebSocket 연결이 실패했습니다"
        }
        val code = httpCode?.let { "HTTP $it" } ?: (message ?: "연결 오류")
        val headline = "$cause ($code). 세부 내용을 복사해 보내 주세요."
        return GeminiLiveFailureReport(headline, failureDetail(
            model = model,
            profile = GeminiLiveProtocol.SetupProfile.FULL,
            attempts = 1,
            closeCode = null,
            closeReason = message,
            serverError = null,
            httpCode = httpCode,
            httpBody = httpBody,
            setupJson = setupJson,
        ))
    }

    private fun failureDetail(
        model: String,
        profile: GeminiLiveProtocol.SetupProfile,
        attempts: Int,
        closeCode: Int?,
        closeReason: String?,
        serverError: String?,
        httpCode: Int?,
        httpBody: String?,
        setupJson: String?,
        hint: String? = null,
    ): String = buildString {
        appendLine("시각: ${nowText()}")
        appendLine("모델: $model")
        appendLine("setup 종류: ${if (profile == GeminiLiveProtocol.SetupProfile.FULL) "전체" else "최소"} (시도 $attempts 회)")
        appendLine("엔드포인트: generativelanguage.googleapis.com / BidiGenerateContent")
        appendLine("HTTP: ${httpCode ?: "없음 (WebSocket 연결됨)"}")
        appendLine("종료 코드: ${closeCode ?: "없음"}")
        if (!closeReason.isNullOrBlank()) appendLine("종료 사유: ${redact(closeReason)}")
        if (!serverError.isNullOrBlank()) {
            appendLine("서버 error: ${redact(serverError)}")
        }
        if (!httpBody.isNullOrBlank()) {
            appendLine("HTTP 응답 본문: ${redact(httpBody)}")
        }
        if (!setupJson.isNullOrBlank()) {
            appendLine("보낸 setup: ${redact(setupJson)}")
        }
        if (!hint.isNullOrBlank()) appendLine(hint)
    }.trimEnd().take(GeminiLiveFailureReport.MAX_DETAIL_CHARS)

    /**
     * Keeps credentials out of a report that is shown, copied and pasted into messages: the
     * WebSocket URL authenticates with `?key=` and constrained tokens travel as `access_token`.
     */
    fun redact(text: String): String = text
        .replace(Regex("key=[A-Za-z0-9_\\-]+"), "key=***")
        .replace(Regex("access_token=[^&\\s\"]+"), "access_token=***")

    private fun nowText(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date())
}
