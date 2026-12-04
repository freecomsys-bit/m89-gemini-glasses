package com.parkjunuk.m89assistant.live

import android.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * The OpenAI (ChatGPT) REST side of the app: key check, precise photo analysis, speech
 * transcription and text translation. Used when the settings' AI engine is OpenAI.
 *
 * Every call goes straight to api.openai.com with the user's own key; nothing is relayed.
 */
object OpenAiApi {
    data class ChatResult(
        val ok: Boolean,
        val text: String = "",
        val model: String = "",
        val error: String? = null,
        /** The model does not exist for this key, so the caller may try its next model. */
        val missing: Boolean = false,
    )

    data class TranscriptResult(
        val ok: Boolean,
        val text: String = "",
        val model: String = "",
        val error: String? = null,
        val missing: Boolean = false,
    )

    data class KeyCheck(val ok: Boolean, val message: String)

    private const val BASE = "https://api.openai.com/v1"

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val wavMedia = "audio/wav".toMediaType()

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /** `GET /v1/models`: proves the key works, and says whether the chosen realtime model is open. */
    fun checkKey(apiKey: String, liveModel: String = ""): KeyCheck {
        val key = apiKey.trim()
        if (key.isBlank()) return KeyCheck(false, "먼저 OpenAI API 키를 입력하세요.")
        val request = Request.Builder()
            .url("$BASE/models")
            .header("Authorization", "Bearer $key")
            .get()
            .build()
        val response = runCatching { http.newCall(request).execute() }
            .getOrElse { return KeyCheck(false, "네트워크 오류: ${it.message}") }
        response.use { result ->
            val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
            if (!result.isSuccessful) {
                return KeyCheck(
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
            var realtime = 0
            var hasWanted = false
            val wanted = liveModel.trim().ifBlank { "gpt-realtime" }
            if (data != null) {
                for (index in 0 until data.length()) {
                    val id = data.optJSONObject(index)?.optString("id").orEmpty()
                    if (id.contains("realtime")) realtime++
                    if (id == wanted) hasWanted = true
                }
            }
            val detail = when {
                hasWanted -> "실시간 모델 $wanted 사용 가능."
                realtime > 0 ->
                    "실시간 모델 ${realtime}개 있음. $wanted 은(는) 목록에 없어 대화 시작 때 다른 모델로 넘어갑니다."
                else -> "실시간 모델(gpt-realtime)이 목록에 없습니다. 실시간 대화가 거부되면 모델을 바꿔 보세요."
            }
            return KeyCheck(true, "키가 유효합니다. 사용 가능한 모델 ${total}개. $detail")
        }
    }

    /** Precise photo analysis: `chat/completions` with the JPEG as a data URL. */
    fun analyzePhoto(apiKey: String, model: String, jpeg: ByteArray, prompt: String): ChatResult {
        val key = apiKey.trim()
        if (key.isBlank()) {
            return ChatResult(false, model = model, error = "OpenAI API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        }
        if (jpeg.isEmpty()) return ChatResult(false, model = model, error = "사진이 비어 있습니다.")
        val dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(
                JSONObject()
                    .put("type", "image_url")
                    .put("image_url", JSONObject().put("url", dataUrl).put("detail", "high")),
            )
        val body = JSONObject()
            .put("model", model)
            .put("temperature", 0.2)
            .put("max_tokens", 1_200)
            .put(
                "messages",
                JSONArray().put(JSONObject().put("role", "user").put("content", content)),
            )
        return chat(key, model, body)
    }

    /** A plain text completion, used for translation after transcription. */
    fun complete(apiKey: String, model: String, system: String, user: String): ChatResult {
        val key = apiKey.trim()
        if (key.isBlank()) {
            return ChatResult(false, model = model, error = "OpenAI API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        }
        val body = JSONObject()
            .put("model", model)
            .put("temperature", 0.2)
            .put("max_tokens", 800)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user)),
            )
        return chat(key, model, body)
    }

    /** `POST /v1/audio/transcriptions` with the 16 kHz WAV from the interpreter recorder. */
    fun transcribe(apiKey: String, wav: ByteArray, model: String): TranscriptResult {
        val key = apiKey.trim()
        if (key.isBlank()) {
            return TranscriptResult(
                false,
                model = model,
                error = "OpenAI API 키가 없습니다. 설정에서 키를 입력해 주세요.",
            )
        }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", "speech.wav", wav.toRequestBody(wavMedia))
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "json")
            .build()
        val request = Request.Builder()
            .url("$BASE/audio/transcriptions")
            .header("Authorization", "Bearer $key")
            .post(body)
            .build()
        val response = runCatching { http.newCall(request).execute() }
            .getOrElse { return TranscriptResult(false, model = model, error = "네트워크 오류: ${it.message}") }
        response.use { result ->
            val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
            if (!result.isSuccessful) {
                val detail = errorMessage(raw)
                return when (result.code) {
                    404 -> TranscriptResult(
                        false,
                        model = model,
                        error = "받아쓰기 모델 $model 을(를) 쓸 수 없습니다: $detail",
                        missing = true,
                    )
                    401, 403 -> TranscriptResult(
                        false,
                        model = model,
                        error = "이 키로는 받아쓰기를 쓸 수 없습니다 (HTTP ${result.code}): $detail",
                    )
                    429 -> TranscriptResult(
                        false,
                        model = model,
                        error = "요청 한도를 넘었습니다 (HTTP 429). 잠시 뒤 다시 시도하세요.",
                    )
                    else -> TranscriptResult(
                        false,
                        model = model,
                        error = "받아쓰기 실패 (HTTP ${result.code}): $detail",
                    )
                }
            }
            val text = runCatching { JSONObject(raw).optString("text") }.getOrNull().orEmpty().trim()
            return if (text.isBlank()) {
                TranscriptResult(false, model = model, error = "음성을 알아듣지 못했습니다")
            } else {
                TranscriptResult(true, text, model)
            }
        }
    }

    private fun chat(key: String, model: String, body: JSONObject): ChatResult {
        val request = Request.Builder()
            .url("$BASE/chat/completions")
            .header("Authorization", "Bearer $key")
            .post(body.toString().toRequestBody(jsonMedia))
            .build()
        val response = runCatching { http.newCall(request).execute() }
            .getOrElse { return ChatResult(false, model = model, error = "네트워크 오류: ${it.message}") }
        response.use { result ->
            val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
            if (!result.isSuccessful) {
                val detail = errorMessage(raw)
                val looksMissing = detail.contains("model", ignoreCase = true) &&
                    (detail.contains("does not exist", ignoreCase = true) ||
                        detail.contains("not found", ignoreCase = true) ||
                        detail.contains("unsupported", ignoreCase = true) ||
                        detail.contains("does not have access", ignoreCase = true))
                return when (result.code) {
                    404 -> ChatResult(false, model = model, error = "모델 $model 을(를) 쓸 수 없습니다: $detail", missing = true)
                    400 -> ChatResult(
                        false,
                        model = model,
                        error = "요청이 거부되었습니다 (HTTP 400): $detail",
                        missing = looksMissing,
                    )
                    401, 403 -> ChatResult(
                        false,
                        model = model,
                        error = "이 키로는 사용할 수 없습니다 (HTTP ${result.code}): $detail",
                    )
                    429 -> ChatResult(
                        false,
                        model = model,
                        error = "요청 한도를 넘었습니다 (HTTP 429). 잠시 뒤 다시 시도하세요.",
                    )
                    else -> ChatResult(false, model = model, error = "요청 실패 (HTTP ${result.code}): $detail")
                }
            }
            val text = extractText(raw)
            return if (text.isBlank()) {
                ChatResult(false, model = model, error = "모델이 빈 답변을 보냈습니다")
            } else {
                ChatResult(true, text, model)
            }
        }
    }

    private fun extractText(raw: String): String {
        val choices = runCatching { JSONObject(raw).optJSONArray("choices") }.getOrNull() ?: return ""
        val builder = StringBuilder()
        for (index in 0 until choices.length()) {
            val content = choices.optJSONObject(index)
                ?.optJSONObject("message")
                ?.opt("content")
            when (content) {
                is String -> if (content.isNotBlank()) {
                    if (builder.isNotEmpty()) builder.append('\n')
                    builder.append(content)
                }
                is JSONArray -> {
                    for (partIndex in 0 until content.length()) {
                        val text = content.optJSONObject(partIndex)?.optString("text").orEmpty()
                        if (text.isNotBlank()) {
                            if (builder.isNotEmpty()) builder.append('\n')
                            builder.append(text)
                        }
                    }
                }
            }
        }
        return builder.toString().trim()
    }

    private fun errorMessage(raw: String): String = runCatching {
        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "알 수 없는 오류"
}
