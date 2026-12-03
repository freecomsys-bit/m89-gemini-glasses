package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * The "키 확인" button's real test: opens the same `BidiGenerateContent` WebSocket the Live session
 * opens, sends the same setup the session sends, and reports whether Google answered
 * `setupComplete` before closing — or exactly what it answered instead.
 *
 * The old check was a plain `GET /v1beta/models/{model}`: it said "키 확인 완료" for a key that
 * could never start a Live session, because it never touched the setup or the WebSocket.
 */
internal object DirectGeminiLiveProbe {
    data class Result(
        val ok: Boolean,
        /** Korean one-paragraph outcome for the settings card. */
        val message: String,
        /** Evidence to show and copy (close code, server JSON, setup sent); null on success without a fallback. */
        val report: GeminiLiveFailureReport? = null,
    )

    private const val HANDSHAKE_TIMEOUT_MS = 15_000L
    private const val SETUP_TIMEOUT_MS = 15_000L

    /**
     * @param apiKey the key as typed in the field (not yet saved)
     * @param modelId a bare model id (`gemini-4-live`) or `models/…`
     */
    fun run(
        context: Context,
        apiKey: String,
        modelId: String,
        voiceName: String,
        languageCode: String,
        systemPrompt: String,
        systemRoute: Boolean = false,
    ): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(ok = false, message = "먼저 API 키를 입력하세요.")
        val model = "models/" + modelId.trim().removePrefix("models/").ifBlank { "gemini-4-live" }
        val config = LiveTokenConfig(
            token = "",
            model = model,
            websocketUrl = DirectGeminiLiveTokenProvider.ENDPOINT + "?key=" + java.net.URLEncoder.encode(key, "UTF-8"),
            expiresAtMs = Long.MAX_VALUE,
            reservationId = "direct",
            languageCode = languageCode,
            voiceName = voiceName,
            systemPromptOverride = systemPrompt,
        )
        val request = GeminiLiveProtocol.buildConnectRequest(config, visionReportId = "probe") { languageCode }
        val http = OkHttpClient.Builder()
            .apply {
                if (!systemRoute) {
                    socketFactory(com.fersaiyan.cyanbridge.network.InternetRoute.socketFactory(context))
                    dns(BoundedDns(com.fersaiyan.cyanbridge.network.InternetRoute.dns(context)))
                }
            }
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
        return try {
            probe(http, request, config, languageCode, systemPrompt, systemRoute)
        } finally {
            // Drop the connection state; the dispatcher's threads idle out on their own.
            runCatching { http.connectionPool.evictAll() }
        }
    }

    private fun probe(
        http: OkHttpClient,
        request: Request,
        config: LiveTokenConfig,
        languageCode: String,
        systemPrompt: String,
        systemRoute: Boolean,
    ): Result {
        val routeLabel = if (systemRoute) "기본 경로" else "인터넷 경로(안경 Wi-Fi Direct 우회)"
        val full = attempt(http, request, setupJson(config, languageCode, systemPrompt, GeminiLiveProtocol.SetupProfile.FULL), SETUP_TIMEOUT_MS)
        when (full) {
            is Signal.SetupComplete -> return Result(
                ok = true,
                message = "Live 준비 완료: Google이 세션 설정(setup)을 수락했습니다. (${config.model}, 전체 설정, ${full.elapsedMs}ms, $routeLabel)",
            )
            is Signal.Failed -> return Result(
                ok = false,
                message = handshakeMessage(full),
                report = GeminiLiveFailureReports.handshakeFailed(
                    model = config.model,
                    httpCode = full.httpCode,
                    httpBody = full.body,
                    message = full.message,
                    setupJson = null,
                ),
            )
            is Signal.Timeout -> return Result(
                ok = false,
                message = "WebSocket 연결이 ${HANDSHAKE_TIMEOUT_MS / 1000}초 안에 열리지 않았습니다. ($routeLabel)",
                report = GeminiLiveFailureReports.setupTimeout(
                    model = config.model,
                    profile = GeminiLiveProtocol.SetupProfile.FULL,
                    attempts = 1,
                    setupJson = null,
                    timeoutMs = HANDSHAKE_TIMEOUT_MS,
                    handshakeStage = true,
                ),
            )
            is Signal.ServerError, is Signal.Closed -> Unit
        }
        // Google refused the full setup: retry the minimal one, exactly as the Live session does.
        val rejection = full
        val minimal = attempt(http, request, setupJson(config, languageCode, systemPrompt, GeminiLiveProtocol.SetupProfile.MINIMAL), SETUP_TIMEOUT_MS)
        return when (minimal) {
            is Signal.SetupComplete -> Result(
                ok = true,
                message = "Live는 시작되지만 전체 설정은 거부되었습니다. 최소 설정으로만 연결됩니다 " +
                    "(${config.model}, 최소 설정, ${minimal.elapsedMs}ms). 아래 세부 내용을 복사해 보내 주세요.",
                report = GeminiLiveFailureReports.setupRejected(
                    model = config.model,
                    profile = GeminiLiveProtocol.SetupProfile.FULL,
                    attempts = 1,
                    closeCode = rejection.closeCode(),
                    closeReason = rejection.closeReason(),
                    serverError = rejection.errorText(),
                    httpCode = null,
                    httpBody = null,
                    setupJson = null,
                ),
            )
            else -> Result(
                ok = false,
                message = "Google이 Live 세션 설정을 거부했습니다. 아래 세부 내용을 복사해 보내 주세요.",
                report = GeminiLiveFailureReports.setupRejected(
                    model = config.model,
                    profile = GeminiLiveProtocol.SetupProfile.MINIMAL,
                    attempts = 2,
                    closeCode = minimal.closeCode() ?: rejection.closeCode(),
                    closeReason = minimal.closeReason() ?: rejection.closeReason(),
                    serverError = minimal.errorText() ?: rejection.errorText(),
                    httpCode = null,
                    httpBody = null,
                    setupJson = null,
                ),
            )
        }
    }

    private fun setupJson(
        config: LiveTokenConfig,
        languageCode: String,
        systemPrompt: String,
        profile: GeminiLiveProtocol.SetupProfile,
    ): String = GeminiLiveProtocol.buildSetup(
        config = config,
        sessionResumptionHandle = null,
        language = languageCode,
        imagePrompt = "",
        systemPrompt = systemPrompt,
        tools = listOf(GeminiLiveTools.END_SESSION),
        profile = profile,
    ) { systemPrompt }.json

    private fun handshakeMessage(failure: Signal.Failed): String = when (failure.httpCode) {
        400 -> "키 또는 모델이 올바르지 않습니다 (HTTP 400)."
        401, 403 -> "이 키로는 Live를 쓸 수 없습니다 (HTTP ${failure.httpCode})."
        404 -> "모델을 찾을 수 없습니다 (HTTP 404)."
        429 -> "요청 한도를 넘었습니다 (HTTP 429)."
        else -> "연결 실패: ${failure.message ?: "알 수 없는 오류"}"
    }

    /** One socket attempt: the setup is sent on open and the first decisive answer is returned. */
    private fun attempt(
        http: OkHttpClient,
        request: Request,
        setupJson: String,
        timeoutMs: Long,
    ): Signal {
        val signals = LinkedBlockingQueue<Signal>()
        val startedAt = System.currentTimeMillis()
        var opened = false
        val webSocket = http.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened = true
                    runCatching { webSocket.send(setupJson) }
                        .onFailure { signals.offer(Signal.Failed(it.message, null, null)) }
                }

                override fun onMessage(webSocket: WebSocket, text: String) = handleFrame(text, signals, startedAt)

                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) =
                    handleFrame(bytes.utf8(), signals, startedAt)

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    signals.offer(Signal.Closed(code, reason, System.currentTimeMillis() - startedAt, opened))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val body = if (response != null && response.code in 400..599) {
                        runCatching { response.body?.string().orEmpty() }.getOrNull()
                    } else null
                    signals.offer(Signal.Failed(t.message, response?.code, body))
                }
            },
        )
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val signal = signals.poll(remaining, TimeUnit.MILLISECONDS) ?: break
            if (signal is Signal.ServerError || signal is Signal.SetupComplete || signal is Signal.Failed) {
                runCatching { webSocket.close(1000, "probe") }
                runCatching { webSocket.cancel() }
                return signal
            }
            if (signal is Signal.Closed) {
                runCatching { webSocket.cancel() }
                return signal
            }
        }
        runCatching { webSocket.cancel() }
        // Distinguishes "never opened" from "opened but no answer" for the report.
        return if (opened) Signal.Closed(-1, "setupComplete 없음", timeoutMs, true) else Signal.Timeout
    }

    private fun handleFrame(raw: String, signals: LinkedBlockingQueue<Signal>, startedAt: Long) {
        val events = GeminiLiveProtocol.parseServerMessage(raw) ?: return
        for (event in events) {
            when (event) {
                GeminiLiveServerEvent.SetupComplete ->
                    signals.offer(Signal.SetupComplete(System.currentTimeMillis() - startedAt))
                is GeminiLiveServerEvent.Error -> signals.offer(Signal.ServerError(event.raw.ifBlank { event.message }))
                else -> Unit
            }
        }
    }

    private sealed interface Signal {
        data class SetupComplete(val elapsedMs: Long) : Signal
        data class ServerError(val raw: String) : Signal
        data class Closed(val code: Int, val reason: String, val elapsedMs: Long, val opened: Boolean) : Signal
        data class Failed(val message: String?, val httpCode: Int?, val body: String?) : Signal
        object Timeout : Signal
    }

    private fun Signal?.closeCode(): Int? = when (this) {
        is Signal.Closed -> code.takeIf { it > 0 }
        else -> null
    }

    private fun Signal?.closeReason(): String? = when (this) {
        is Signal.Closed -> reason.ifBlank { if (opened) "setupComplete 없음" else "소켓 닫힘" }
        is Signal.Failed -> message
        is Signal.ServerError -> raw
        else -> null
    }

    private fun Signal?.errorText(): String? = when (this) {
        is Signal.ServerError -> raw
        is Signal.Failed -> body?.takeIf { it.isNotBlank() }
        else -> null
    }

    /** Kept for callers that want the raw JSON of a setup frame. */
    fun setupPreview(setupJson: String): String = runCatching { JSONObject(setupJson).toString(2) }.getOrDefault(setupJson)
}
