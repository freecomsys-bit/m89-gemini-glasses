package com.parkjunuk.eartranslator.lens

import com.parkjunuk.eartranslator.live.Translator
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * The lens's online translators.
 *
 * [gemini] is the engine the user asked to try first: the OCR boxes of one frame go out with their
 * indexes, the Korean array comes back in the same order, and the model is the app's existing fast
 * chain (flash-lite first, MINIMAL/zero thinking) so a frame costs about as long as a photographed
 * sign takes to parse. [google] is Cloud Translation v2, kept ready but not called by the screen
 * until the user connects a billing account.
 *
 * Every method is blocking; the analyzer thread is the only caller. A count mismatch is a failure
 * for the whole frame, never a partial answer: see [LensCloudFormat].
 */
internal class LensCloud {

    data class Result(
        val translations: List<String>? = null,
        val error: String? = null,
        /** The key's allowance is spent or the minute is full: fall back and stay quiet for a while. */
        val quota: Boolean = false,
        /** A wrong key or a refused request: retrying another model cannot help. */
        val fatal: Boolean = false,
        val model: String = "",
    ) {
        val ok: Boolean get() = translations != null
    }

    private companion object {
        const val TAG = "LensCloud"

        /** A frame must answer while the user still holds the phone up: fail over, then fall back. */
        val http: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .callTimeout(14, TimeUnit.SECONDS)
            .build()

        const val GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/"
    }

    /** The fast models, first three: a frame does not need the whole chain's patience. */
    private val models: List<String> = Translator.geminiModelChain().take(3)

    // ── Gemini ───────────────────────────────────────────────────────────────────────────────

    fun gemini(apiKey: String, sourceLabel: String?, texts: List<String>): Result {
        val key = apiKey.trim()
        if (key.isBlank()) {
            return Result(error = "Gemini 키가 없습니다. 렌즈 설정에서 키를 입력해 주세요.", fatal = true)
        }
        if (texts.isEmpty()) return Result(translations = emptyList())
        val count = minOf(texts.size, LensCloudFormat.MAX_BOXES)
        val boxes = texts.take(count)
        val maxTokens = (180 + count * 90).coerceAtMost(2_048)
        var lastError = "번역에 실패했습니다"
        for (model in models) {
            val answer = sendGemini(key, model, boxes, sourceLabel, maxTokens)
            when {
                answer.quota -> return Result(error = answer.error, quota = true)
                answer.fatal -> return Result(error = answer.error, fatal = true)
                answer.text != null -> {
                    val parsed = LensCloudFormat.parseGeminiAnswer(answer.text, count)
                    if (parsed != null) return Result(translations = parsed, model = model)
                    lastError = "Gemini 응답의 개수가 상자 수와 다릅니다 (원문 표시)"
                }
                else -> lastError = answer.error ?: lastError
            }
        }
        return Result(error = lastError)
    }

    private class Reply(
        val text: String? = null,
        val error: String? = null,
        val quota: Boolean = false,
        val fatal: Boolean = false,
    )

    private fun sendGemini(
        key: String,
        model: String,
        texts: List<String>,
        sourceLabel: String?,
        maxTokens: Int,
    ): Reply {
        val body = LensCloudFormat.geminiBody(texts, sourceLabel, maxTokens)
        val config = Translator.generationConfig(model)
        body.put("generationConfig", config.put("maxOutputTokens", maxTokens))
        val request = Request.Builder()
            .url(GEMINI_ENDPOINT + model + ":generateContent")
            .header("x-goog-api-key", key)
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val response = runCatching { http.newCall(request).execute() }
            .getOrElse { return Reply(error = "네트워크 오류: ${it.message}") }
        return response.use { result ->
            val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
            if (!result.isSuccessful) {
                val server = LensCloudFormat.errorMessage(raw)
                return when (result.code) {
                    429 -> Reply(error = "Gemini 요청 한도에 걸렸습니다 — 빠른 번역으로 표시합니다", quota = true)
                    400 -> Reply(error = "Gemini가 요청을 거부했습니다 (HTTP 400): ${server.ifBlank { "요청 형식" }}", fatal = true)
                    401, 403 -> Reply(error = "이 Gemini 키로는 번역할 수 없습니다 (HTTP ${result.code})", fatal = true)
                    404 -> Reply(error = "모델 $model 을(를) 찾을 수 없습니다")
                    else -> Reply(error = "Gemini 번역 실패 (HTTP ${result.code}): ${server.ifBlank { "알 수 없는 오류" }}")
                }
            }
            val text = LensCloudFormat.geminiText(raw)
            if (text.isBlank()) Reply(error = "Gemini가 빈 답변을 보냈습니다") else Reply(text = text)
        }
    }

    // ── Google Cloud Translation v2 (kept for the next step) ─────────────────────────────────

    fun google(apiKey: String, sourceTag: String?, texts: List<String>): Result {
        val key = apiKey.trim()
        if (key.isBlank()) {
            return Result(error = "구글 번역 API 키가 없습니다.", fatal = true)
        }
        if (texts.isEmpty()) return Result(translations = emptyList())
        val count = minOf(texts.size, LensCloudFormat.MAX_BOXES)
        val form = LensCloudFormat.googleForm(texts.take(count), sourceTag)
        val request = Request.Builder()
            .url(LensCloudFormat.GOOGLE_URL + "?key=" + key)
            .post(form)
            .build()
        val response = runCatching { http.newCall(request).execute() }
            .getOrElse { return Result(error = "네트워크 오류: ${it.message}") }
        return response.use { result ->
            val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
            if (!result.isSuccessful) {
                val server = LensCloudFormat.errorMessage(raw)
                return when (result.code) {
                    429 -> Result(error = "구글 번역 요청 한도에 걸렸습니다", quota = true)
                    400, 403 -> Result(error = "구글 번역 요청이 거부되었습니다: ${server.ifBlank { "HTTP ${result.code}" }}", fatal = true)
                    else -> Result(error = "구글 번역 실패 (HTTP ${result.code}): ${server.ifBlank { "알 수 없는 오류" }}")
                }
            }
            val parsed = LensCloudFormat.parseGoogleAnswer(raw, count)
            if (parsed == null) {
                Result(error = "구글 번역 응답의 개수가 상자 수와 다릅니다 (원문 표시)")
            } else {
                Result(translations = parsed, model = "google-v2")
            }
        }
    }
}
