package com.parkjunuk.m89assistant.live

import android.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * The precise photo analysis path — a separate, non-realtime request to a full vision model.
 *
 * The Live session is optimized for conversation speed; a complex menu, small print or a busy
 * scene benefits from the REST `generateContent` model instead. Same personal API key, explicit
 * model chain with a fallback, and a plain Korean answer for the screen and TTS.
 */
object VisionAnalyzer {
    data class Result(
        val ok: Boolean,
        val text: String,
        val model: String = "",
        val error: String? = null,
    )

    /** Preferred model first; a 404/unsupported model falls through to the next. */
    val MODELS = listOf("gemini-3.8-flash", "gemini-2.5-flash")

    private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val MAX_OUTPUT_TOKENS = 1_200

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun analyze(apiKey: String, jpeg: ByteArray, prompt: String): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, "", error = "Gemini API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        if (jpeg.isEmpty()) return Result(false, "", error = "사진이 비어 있습니다.")
        var lastError = "분석에 실패했습니다"
        for (model in MODELS) {
            when (val attempt = requestModel(key, model, jpeg, prompt)) {
                is Attempt.Ok -> return Result(true, attempt.text, attempt.model)
                is Attempt.ModelMissing -> {
                    lastError = attempt.message
                    continue
                }
                is Attempt.Failed -> return Result(false, "", model, attempt.message)
            }
        }
        return Result(false, "", error = lastError)
    }

    private sealed interface Attempt {
        data class Ok(val text: String, val model: String) : Attempt
        data class ModelMissing(val message: String) : Attempt
        data class Failed(val message: String) : Attempt
    }

    private fun requestModel(apiKey: String, model: String, jpeg: ByteArray, prompt: String): Attempt {
        val body = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "parts",
                            JSONArray()
                                .put(JSONObject().put("text", prompt))
                                .put(
                                    JSONObject().put(
                                        "inlineData",
                                        JSONObject()
                                            .put("mimeType", "image/jpeg")
                                            .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP)),
                                    ),
                                ),
                        ),
                ),
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.2)
                    .put("maxOutputTokens", MAX_OUTPUT_TOKENS),
            )
            .toString()
        val request = Request.Builder()
            .url(ENDPOINT + model + ":generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val response = runCatching { http.newCall(request).execute() }
            .getOrElse { return Attempt.Failed("네트워크 오류: ${it.message}") }
        response.use { result ->
            val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
            if (!result.isSuccessful) {
                val serverMessage = runCatching {
                    JSONObject(raw).optJSONObject("error")?.optString("message")
                }.getOrNull()
                return when (result.code) {
                    404 -> Attempt.ModelMissing("모델 $model 을(를) 찾을 수 없습니다")
                    400 -> Attempt.Failed("요청이 거부되었습니다 (HTTP 400): ${serverMessage ?: "이미지나 프롬프트를 확인하세요"}")
                    401, 403 -> Attempt.Failed("이 키로는 분석을 쓸 수 없습니다 (HTTP ${result.code})")
                    429 -> Attempt.Failed("요청 한도를 넘었습니다 (HTTP 429). 잠시 뒤 다시 시도하세요.")
                    else -> Attempt.Failed("분석 실패 (HTTP ${result.code}): ${serverMessage ?: "알 수 없는 오류"}")
                }
            }
            val text = extractText(raw)
            return if (text.isBlank()) {
                Attempt.Failed("모델이 빈 답변을 보냈습니다")
            } else {
                Attempt.Ok(text, model)
            }
        }
    }

    private fun extractText(raw: String): String {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        val candidates = root.optJSONArray("candidates") ?: return ""
        val builder = StringBuilder()
        for (index in 0 until candidates.length()) {
            val parts = candidates.optJSONObject(index)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: continue
            for (partIndex in 0 until parts.length()) {
                val text = parts.optJSONObject(partIndex)?.optString("text").orEmpty()
                if (text.isNotBlank()) {
                    if (builder.isNotEmpty()) builder.append('\n')
                    builder.append(text)
                }
            }
        }
        return builder.toString().trim()
    }
}
