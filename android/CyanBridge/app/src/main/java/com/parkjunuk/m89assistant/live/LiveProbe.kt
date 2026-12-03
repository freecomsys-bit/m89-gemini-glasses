package com.parkjunuk.m89assistant.live

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * The "키 확인" button's real test: opens the same `BidiGenerateContent` socket and sends the same
 * setup the session sends, then reports whether Google answered `setupComplete`. Ported from the
 * verified `DirectGeminiLiveProbe`, minus the relay/route reporting.
 */
object LiveProbe {
    data class Result(val ok: Boolean, val message: String)

    private const val SETUP_TIMEOUT_MS = 15_000L

    fun run(
        apiKey: String,
        modelId: String,
        voiceName: String,
        languageCode: String,
        systemPrompt: String,
    ): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, "먼저 API 키를 입력하세요.")
        val model = "models/" + modelId.trim().removePrefix("models/").ifBlank { "gemini-4-live" }
        val http = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
        val request = runCatching { GeminiLiveProtocol.buildConnectRequest(key) }
            .getOrElse { error ->
                return Result(false, "연결 요청을 만들지 못했습니다: ${error.message ?: error::class.java.simpleName}")
            }
        try {
            val full = attempt(
                http,
                request,
                GeminiLiveProtocol.buildSetup(
                    model = model,
                    language = languageCode,
                    voice = voiceName,
                    systemPrompt = systemPrompt,
                    profile = GeminiLiveProtocol.SetupProfile.FULL,
                ),
            )
            when (full) {
                is Signal.SetupComplete -> return Result(
                    true,
                    "Live 준비 완료: Google이 세션 설정을 수락했습니다. ($model, 전체 설정, ${full.elapsedMs}ms)",
                )
                is Signal.Failed -> return Result(false, handshakeMessage(full))
                Signal.Timeout -> return Result(
                    false,
                    "WebSocket 연결이 ${SETUP_TIMEOUT_MS / 1000}초 안에 열리지 않았습니다.",
                )
                is Signal.ServerError, is Signal.Closed -> Unit
            }
            val rejection = full
            val minimal = attempt(
                http,
                request,
                GeminiLiveProtocol.buildSetup(
                    model = model,
                    language = languageCode,
                    voice = voiceName,
                    systemPrompt = systemPrompt,
                    profile = GeminiLiveProtocol.SetupProfile.MINIMAL,
                ),
            )
            return when (minimal) {
                is Signal.SetupComplete -> Result(
                    true,
                    "Live는 시작되지만 전체 설정은 거부되었습니다. 최소 설정으로 연결됩니다 " +
                        "($model, 최소 설정, ${minimal.elapsedMs}ms).",
                )
                else -> Result(
                    false,
                    "Google이 Live 세션 설정을 거부했습니다: " +
                        (minimal.errorText() ?: rejection.errorText() ?: "원인 미상"),
                )
            }
        } finally {
            runCatching { http.connectionPool.evictAll() }
        }
    }

    private fun handshakeMessage(failure: Signal.Failed): String = when (failure.httpCode) {
        400 -> "키 또는 모델이 올바르지 않습니다 (HTTP 400)."
        401, 403 -> "이 키로는 Live를 쓸 수 없습니다 (HTTP ${failure.httpCode})."
        404 -> "모델을 찾을 수 없습니다 (HTTP 404)."
        429 -> "요청 한도를 넘었습니다 (HTTP 429)."
        else -> "연결 실패: ${failure.message ?: "알 수 없는 오류"}"
    }

    private fun attempt(http: OkHttpClient, request: Request, setupJson: String): Signal {
        val signals = LinkedBlockingQueue<Signal>()
        val startedAt = System.currentTimeMillis()
        var opened = false
        val webSocket = http.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened = true
                    runCatching { webSocket.send(setupJson) }
                        .onFailure { signals.offer(Signal.Failed(it.message, null)) }
                }

                override fun onMessage(webSocket: WebSocket, text: String) = handleFrame(text, signals, startedAt)

                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) =
                    handleFrame(bytes.utf8(), signals, startedAt)

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    signals.offer(Signal.Closed(code, reason))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    signals.offer(Signal.Failed(t.message, response?.code))
                }
            },
        )
        val deadline = System.currentTimeMillis() + SETUP_TIMEOUT_MS
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val signal = signals.poll(remaining, TimeUnit.MILLISECONDS) ?: break
            if (signal is Signal.ServerError || signal is Signal.SetupComplete || signal is Signal.Failed) {
                runCatching { webSocket.cancel() }
                return signal
            }
            if (signal is Signal.Closed) {
                runCatching { webSocket.cancel() }
                return signal
            }
        }
        runCatching { webSocket.cancel() }
        return if (opened) Signal.Closed(-1, "setupComplete 없음") else Signal.Timeout
    }

    private fun handleFrame(raw: String, signals: LinkedBlockingQueue<Signal>, startedAt: Long) {
        val events = GeminiLiveProtocol.parseServerMessage(raw) ?: return
        for (event in events) {
            when (event) {
                LiveServerEvent.SetupComplete ->
                    signals.offer(Signal.SetupComplete(System.currentTimeMillis() - startedAt))
                is LiveServerEvent.Error -> signals.offer(Signal.ServerError(event.raw.ifBlank { event.message }))
                else -> Unit
            }
        }
    }

    private sealed interface Signal {
        data class SetupComplete(val elapsedMs: Long) : Signal
        data class ServerError(val raw: String) : Signal
        data class Closed(val code: Int, val reason: String) : Signal
        data class Failed(val message: String?, val httpCode: Int?) : Signal
        object Timeout : Signal
    }

    private fun Signal?.errorText(): String? = when (this) {
        is Signal.ServerError -> raw
        is Signal.Closed -> reason.ifBlank { "소켓 닫힘 (code=$code)" }
        is Signal.Failed -> message
        else -> null
    }
}
