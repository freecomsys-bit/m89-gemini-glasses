package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AiEngine
import com.parkjunuk.eartranslator.prefs.EarPrefs
import java.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 🔍 정밀 사진 분석: one phone photo to a full vision model over REST, apart from the live session.
 *
 * The live session is tuned for speed; a menu, small print or a price list is read far more
 * accurately by a REST model that has the whole picture and no conversation to keep up with. It is
 * the pattern `M89 비서`'s `VisionAnalyzer` verified, with this app's own keys and engine setting:
 *
 *  - Gemini `generateContent` with Google Search grounding (`gemini-2.5-flash` first), and
 *  - OpenAI `chat/completions` with `gpt-4o-mini` / `gpt-4o` vision.
 *
 * Both walk a model chain so a busy (503/429) or retired (404) model does not lose the photo. The
 * request bodies and the response parsing are plain functions so the unit tests cover them without
 * a network or an Android device.
 */
object VisionAnalyzer {
    data class Result(
        val ok: Boolean,
        val text: String,
        val model: String = "",
        val error: String? = null,
    )

    /** Precision models, best first. The brief names `gemini-2.5-flash` for this path. */
    val GEMINI_MODELS = listOf(
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-2.5-pro",
    )

    /** OpenAI vision models, cheapest first: reading a photo does not need the largest model. */
    val OPENAI_MODELS = listOf("gpt-4o-mini", "gpt-4o")

    private const val GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val OPENAI_ENDPOINT = "https://api.openai.com/v1/chat/completions"
    private const val MAX_OUTPUT_TOKENS = 1_200
    private const val BUSY_RETRY_DELAY_MS = 700L

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun analyze(prefs: EarPrefs, jpeg: ByteArray, prompt: String): Result {
        if (jpeg.isEmpty()) return Result(false, "", error = "사진이 비어 있습니다.")
        return when (prefs.engine) {
            AiEngine.OPENAI -> analyzeOpenAi(prefs.openAiKey, jpeg, prompt)
            AiEngine.GEMINI -> analyzeGemini(prefs.geminiKey, jpeg, prompt)
        }
    }

    // ── Gemini ───────────────────────────────────────────────────────────────

    fun buildGeminiBody(jpeg: ByteArray, prompt: String, useSearch: Boolean = true): JSONObject {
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
                                            .put("data", Base64.getEncoder().encodeToString(jpeg)),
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
        if (useSearch) {
            // Live Google Search grounding: a menu's prices or a shop's name can be checked.
            body.put("tools", JSONArray().put(JSONObject().put("googleSearch", JSONObject())))
        }
        return body
    }

    private sealed interface Attempt {
        data class Ok(val text: String, val model: String) : Attempt
        data class ModelMissing(val message: String) : Attempt
        data class ToolsRejected(val message: String) : Attempt
        data class Busy(val message: String) : Attempt
        data class Failed(val message: String) : Attempt
    }

    private fun analyzeGemini(apiKey: String, jpeg: ByteArray, prompt: String): Result {
        val key = apiKey.trim()
        if (key.isBlank()) {
            return Result(false, "", error = "Gemini API 키가 없습니다. ⚙️ 설정에서 키를 입력해 주세요.")
        }
        var lastError = "사진 분석에 실패했습니다"
        for (model in GEMINI_MODELS) {
            var useSearch = true
            var busyRetries = 0
            while (true) {
                when (val attempt = requestGemini(key, model, jpeg, prompt, useSearch)) {
                    is Attempt.Ok -> return Result(true, attempt.text, attempt.model)
                    is Attempt.ModelMissing -> {
                        lastError = attempt.message
                        break
                    }
                    is Attempt.ToolsRejected -> {
                        // The key or model refused Live Search grounding: send the photo again with
                        // no tools rather than losing the analysis.
                        if (useSearch) {
                            useSearch = false
                            continue
                        }
                        return Result(false, "", model, attempt.message)
                    }
                    is Attempt.Busy -> {
                        if (busyRetries < 1) {
                            busyRetries++
                            runCatching { Thread.sleep(BUSY_RETRY_DELAY_MS * busyRetries) }
                            continue
                        }
                        lastError = attempt.message
                        break
                    }
                    is Attempt.Failed -> return Result(false, "", model, attempt.message)
                }
            }
        }
        return Result(false, "", error = lastError)
    }

    private fun requestGemini(
        apiKey: String,
        model: String,
        jpeg: ByteArray,
        prompt: String,
        useSearch: Boolean,
    ): Attempt {
        val request = Request.Builder()
            .url(GEMINI_ENDPOINT + model + ":generateContent")
            .header("x-goog-api-key", apiKey)
            .post(
                buildGeminiBody(jpeg, prompt, useSearch).toString()
                    .toRequestBody("application/json; charset=utf-8".toMediaType()),
            )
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
                    400 -> Attempt.ToolsRejected(
                        "요청이 거부되었습니다 (HTTP 400): ${serverMessage ?: "이미지나 프롬프트를 확인하세요"}",
                    )
                    401, 403 -> Attempt.Failed("이 키로는 분석을 쓸 수 없습니다 (HTTP ${result.code})")
                    429 -> Attempt.Busy("요청 한도를 넘었습니다 (HTTP 429). 잠시 뒤 다시 시도하세요.")
                    500, 502, 503, 504 ->
                        Attempt.Busy("모델 $model 이(가) 잠시 과부하입니다 (HTTP ${result.code}).")
                    else -> Attempt.Failed("분석 실패 (HTTP ${result.code}): ${serverMessage ?: "알 수 없는 오류"}")
                }
            }
            val text = parseGeminiText(raw)
            return if (text.isBlank()) {
                Attempt.Failed("모델이 빈 답변을 보냈습니다")
            } else {
                Attempt.Ok(text, model)
            }
        }
    }

    /** The text of every candidate part, joined: Gemini can answer across several parts. */
    fun parseGeminiText(raw: String): String {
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

    // ── OpenAI ───────────────────────────────────────────────────────────────

    fun buildOpenAiBody(model: String, jpeg: ByteArray, prompt: String): JSONObject = JSONObject()
        .put("model", model)
        .put("temperature", 0.2)
        .put("max_tokens", MAX_OUTPUT_TOKENS)
        .put(
            "messages",
            JSONArray().put(
                JSONObject()
                    .put("role", "user")
                    .put(
                        "content",
                        JSONArray()
                            .put(JSONObject().put("type", "text").put("text", prompt))
                            .put(
                                JSONObject()
                                    .put("type", "image_url")
                                    .put(
                                        "image_url",
                                        JSONObject()
                                            .put(
                                                "url",
                                                "data:image/jpeg;base64," +
                                                    Base64.getEncoder().encodeToString(jpeg),
                                            )
                                            .put("detail", "high"),
                                    ),
                            ),
                    ),
            ),
        )

    fun parseOpenAiText(raw: String): String {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        val choices = root.optJSONArray("choices") ?: return ""
        val builder = StringBuilder()
        for (index in 0 until choices.length()) {
            val content = choices.optJSONObject(index)
                ?.optJSONObject("message")
                ?.optString("content")
                .orEmpty()
            if (content.isNotBlank()) {
                if (builder.isNotEmpty()) builder.append('\n')
                builder.append(content)
            }
        }
        return builder.toString().trim()
    }

    private fun analyzeOpenAi(apiKey: String, jpeg: ByteArray, prompt: String): Result {
        val key = apiKey.trim()
        if (key.isBlank()) {
            return Result(false, "", error = "OpenAI API 키가 없습니다. ⚙️ 설정에서 키를 입력해 주세요.")
        }
        var lastError = "사진 분석에 실패했습니다"
        for (model in OPENAI_MODELS) {
            val request = Request.Builder()
                .url(OPENAI_ENDPOINT)
                .header("Authorization", "Bearer $key")
                .post(
                    buildOpenAiBody(model, jpeg, prompt).toString()
                        .toRequestBody("application/json; charset=utf-8".toMediaType()),
                )
                .build()
            val response = runCatching { http.newCall(request).execute() }
                .getOrElse { return Result(false, "", model, "네트워크 오류: ${it.message}") }
            response.use { result ->
                val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
                if (!result.isSuccessful) {
                    val serverMessage = runCatching {
                        JSONObject(raw).optJSONObject("error")?.optString("message")
                    }.getOrNull()
                    lastError = when (result.code) {
                        404 -> "모델 $model 을(를) 찾을 수 없습니다"
                        401, 403 -> "이 키로는 분석을 쓸 수 없습니다 (HTTP ${result.code})"
                        429 -> "요청 한도를 넘었습니다 (HTTP 429). 잠시 뒤 다시 시도하세요."
                        else -> "분석 실패 (HTTP ${result.code}): ${serverMessage ?: "알 수 없는 오류"}"
                    }
                    // A missing model falls through to the next one; anything else is final.
                    if (result.code != 404) return Result(false, "", model, lastError)
                    continue
                }
                val text = parseOpenAiText(raw)
                return if (text.isBlank()) {
                    Result(false, "", model, "모델이 빈 답변을 보냈습니다")
                } else {
                    Result(true, text, model)
                }
            }
        }
        return Result(false, "", error = lastError)
    }
}
