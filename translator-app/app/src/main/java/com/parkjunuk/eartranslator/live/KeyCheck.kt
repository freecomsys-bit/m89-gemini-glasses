package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.ListenLanguage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * The "키 확인" button's real test.
 *
 * Gemini is checked the only way that proves anything: open the same `BidiGenerateContent` socket
 * the interpreter opens and see whether Google accepts the setup with `setupComplete` (the shape
 * `M89 비서`'s LiveProbe established). A key or model that refuses the full setup is retried once
 * with the minimal one, so a working key is not reported as broken. OpenAI is checked with
 * `GET /v1/models`, which also says whether a realtime model is open to this key.
 */
object KeyCheck {
    data class Result(val ok: Boolean, val message: String)

    private const val SETUP_TIMEOUT_MS = 15_000L
    private const val OPENAI_BASE = "https://api.openai.com/v1"

    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val restHttp = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private sealed interface Signal {
        data class Ready(val model: String) : Signal
        /** [quota] when the refusal is a spent allowance, so the second setup shape can be skipped. */
        data class Refused(val message: String, val quota: Boolean = false) : Signal
    }

    fun gemini(apiKey: String, model: String, voice: String, listen: ListenLanguage): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, "먼저 Gemini API 키를 입력하세요.")
        val request = runCatching { GeminiInterpreterProtocol.buildConnectRequest(key) }
            .getOrElse { return Result(false, "연결 요청을 만들지 못했습니다: ${it.message}") }
        var lastError = "Google이 ${SETUP_TIMEOUT_MS / 1000}초 안에 응답하지 않았습니다."
        for (profile in GeminiInterpreterProtocol.SetupProfile.entries) {
            val queue = LinkedBlockingQueue<Signal>()
            val setup = GeminiInterpreterProtocol.buildSetup(
                model = model,
                listen = listen,
                voice = voice,
                profile = profile,
            )
            val socket = runCatching { http.newWebSocket(request, ProbeListener(queue, setup)) }
                .getOrElse { return Result(false, "연결을 열지 못했습니다: ${it.message}") }
            val signal = runCatching { queue.poll(SETUP_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
                .getOrNull()
            runCatching { socket.close(1000, "check done") }
            runCatching { socket.cancel() }
            when (signal) {
                is Signal.Ready -> return Result(
                    true,
                    if (profile == GeminiInterpreterProtocol.SetupProfile.FULL) {
                        "Gemini Live 준비 완료: Google이 전체 설정을 수락했습니다. (${signal.model})"
                    } else {
                        "Gemini Live는 시작됩니다. 전체 설정은 거부되어 최소 설정으로 연결합니다. " +
                            "(${signal.model})"
                    },
                )
                is Signal.Refused -> {
                    lastError = signal.message
                    // A spent allowance refuses every setup shape the same way.
                    if (signal.quota) return Result(false, lastError)
                }
                null -> Unit
            }
        }
        return Result(false, lastError)
    }

    fun openAi(apiKey: String): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, "먼저 OpenAI API 키를 입력하세요.")
        val request = Request.Builder()
            .url("$OPENAI_BASE/models")
            .header("Authorization", "Bearer $key")
            .get()
            .build()
        val response = runCatching { restHttp.newCall(request).execute() }
            .getOrElse { return Result(false, "네트워크 오류: ${it.message}") }
        response.use { result ->
            val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
            if (!result.isSuccessful) {
                return Result(
                    false,
                    when (result.code) {
                        401 -> "키가 올바르지 않습니다 (HTTP 401)."
                        403 -> "이 키로는 모델 목록을 볼 수 없습니다 (HTTP 403)."
                        429 -> "요청 한도를 넘었습니다 (HTTP 429). 잠시 뒤 다시 확인하세요."
                        else -> "확인 실패 (HTTP ${result.code}): ${errorMessage(raw)}"
                    },
                )
            }
            val data = runCatching { JSONObject(raw).optJSONArray("data") }.getOrNull()
            val total = data?.length() ?: 0
            val realtime = if (data == null) {
                0
            } else {
                (0 until data.length()).count { index ->
                    data.optJSONObject(index)?.optString("id").orEmpty().contains("realtime")
                }
            }
            val note = if (realtime > 0) {
                "실시간 모델 ${realtime}개를 이 키로 쓸 수 있습니다."
            } else {
                "이 키에 실시간 모델이 열려 있지 않습니다. 결제·사용 등급을 확인하세요."
            }
            return Result(true, "키가 유효합니다. 사용 가능한 모델 ${total}개. $note")
        }
    }

    private class ProbeListener(
        private val queue: LinkedBlockingQueue<Signal>,
        private val setup: String,
    ) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(setup)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val events = GeminiInterpreterProtocol.parseServerMessage(text) ?: return
            for (event in events) {
                when (event) {
                    InterpreterEvent.SetupComplete -> queue.offer(Signal.Ready(modelOf(setup)))
                    is InterpreterEvent.Error -> {
                        val quota = GeminiErrorFormatter.quotaMessage(event.code, event.raw)
                        queue.offer(
                            Signal.Refused(
                                quota ?: event.message.ifBlank { event.raw.take(200) },
                                quota = quota != null,
                            ),
                        )
                    }
                    else -> Unit
                }
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val httpCode = response?.code
            val body = response?.body?.let { runCatching { it.string() }.getOrNull() }
            val detail = buildString {
                append(t.message ?: "연결 오류")
                if (httpCode != null) append(" (HTTP ").append(httpCode).append(')')
                if (!body.isNullOrBlank()) append(": ").append(body.take(200))
            }
            val quota = GeminiErrorFormatter.quotaMessage(httpCode ?: 0, detail)
            queue.offer(Signal.Refused(quota ?: detail, quota = quota != null))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            val quota = GeminiErrorFormatter.quotaMessage(code, reason)
            queue.offer(
                Signal.Refused(quota ?: "연결이 닫혔습니다 (code=$code)", quota = quota != null),
            )
            webSocket.close(1000, null)
        }

        private fun modelOf(setup: String): String =
            runCatching { JSONObject(setup).optJSONObject("setup")?.optString("model") }
                .getOrNull()
                .orEmpty()
                .removePrefix("models/")
    }

    private fun errorMessage(raw: String): String = runCatching {
        JSONObject(raw).optJSONObject("error")?.optString("message")
    }.getOrNull().orEmpty().ifBlank { "알 수 없는 오류" }
}
