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
 *  - Gemini `generateContent` with Google Search grounding (`gemini-3.8-flash` first), and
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
        /** 1.0.9: what this analysis is estimated to have cost, added to the saved total by the caller. */
        val costUsd: Double = 0.0,
    )

    /**
     * Precision models, best first. 3.8 Flash reads a menu or small print most accurately; 3.5
     * Flash-Lite is the fast fallback, 3.6 Flash and 3 Flash follow, and 2.5 Flash-Lite stays as a
     * last resort for a key that still has it (2.5 Flash itself and 2.5 Pro are retired in 1.0.7).
     */
    val GEMINI_MODELS = listOf(
        "gemini-3.8-flash",
        "gemini-3.5-flash-lite",
        "gemini-3.6-flash",
        "gemini-3-flash-preview",
        "gemini-2.5-flash-lite",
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
        val result = when (prefs.engine) {
            AiEngine.OPENAI -> analyzeOpenAi(prefs.openAiKey, jpeg, prompt)
            AiEngine.GEMINI -> analyzeGemini(prefs.geminiKey, jpeg, prompt)
        }
        // The card shows this text and the speaker reads it out: markup is noise either way.
        return if (result.ok) result.copy(text = cleanMarkdown(result.text)) else result
    }

    /**
     * The answer as plain text, without the markdown a vision model likes to answer in.
     *
     * 1.0.7's report showed `* **요약:**` verbatim in the 분석 카드: the asterisks are read as
     * characters on a small phone and are spoken as nothing by TTS, so every mode's prompt also
     * asks for plain sentences and this pass removes what still slips through — `**bold**`,
     * `__bold__`, `#` headings, backticks, and `*`/`-`/`+` list markers turned into `•`.
     */
    fun cleanMarkdown(raw: String): String {
        if (raw.isBlank()) return ""
        val heading = Regex("^(\\s*)#{1,6}\\s+")
        val bullet = Regex("^(\\s*)[*\\-+]\\s+")
        val lines = raw.lines().map { line ->
            var body = line.trimEnd()
            body = body.replace(heading, "$1")
            body = body.replace(bullet, "$1• ")
            body = body.replace("**", "").replace("__", "")
            body = body.replace("`", "")
            body.replace("*", "")
        }
        val out = StringBuilder()
        var blankRun = 0
        for (line in lines) {
            if (line.isBlank()) {
                blankRun++
                if (blankRun > 1) continue
            } else {
                blankRun = 0
            }
            if (out.isNotEmpty()) out.append('\n')
            out.append(line)
        }
        return out.toString().trim()
    }

    // ── Gemini ───────────────────────────────────────────────────────────────

    /**
     * The body of one `generateContent` call.
     *
     * [useSearch] adds Google Search grounding; [useThinking] adds the thinking setting each model
     * documents — `thinkingLevel` for Gemini 3, the retired `thinkingBudget: 0` for a 2.5 fallback.
     * `temperature` is a deprecated sampling parameter for Gemini 3 (ignored now, rejected later), so
     * the app does not send it. Both switches exist so a refused 400 body can be narrowed down.
     */
    fun buildGeminiBody(
        jpeg: ByteArray,
        prompt: String,
        useSearch: Boolean = true,
        useThinking: Boolean = true,
        model: String = GEMINI_MODELS.first(),
    ): JSONObject {
        val generationConfig = JSONObject()
            .put("maxOutputTokens", MAX_OUTPUT_TOKENS)
        if (useThinking) {
            generationConfig.put(
                "thinkingConfig",
                if (model.startsWith("gemini-2.5")) {
                    JSONObject().put("thinkingBudget", 0)
                } else {
                    // LOW keeps some reasoning for a menu or small print without the MEDIUM default's
                    // latency on the 90 s read timeout.
                    JSONObject().put("thinkingLevel", "LOW")
                },
            )
        }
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
            .put("generationConfig", generationConfig)
        if (useSearch) {
            // Live Google Search grounding: a menu's prices or a shop's name can be checked.
            body.put("tools", JSONArray().put(JSONObject().put("googleSearch", JSONObject())))
        }
        return body
    }

    private sealed interface Attempt {
        data class Ok(
            val text: String,
            val model: String,
            /** 1.0.9: the tokens this answer reported, when the server reports them. */
            val usage: UsageTracker.TokenUsage? = null,
        ) : Attempt
        data class ModelMissing(val message: String) : Attempt
        /** HTTP 400: the body was refused (grounding not on this plan, or the thinking setting). */
        data class Rejected(val message: String) : Attempt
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
            var useThinking = true
            var busyRetries = 0
            while (true) {
                when (val attempt = requestGemini(key, model, jpeg, prompt, useSearch, useThinking)) {
                    is Attempt.Ok -> return Result(
                        ok = true,
                        text = attempt.text,
                        model = attempt.model,
                        costUsd = UsageTracker.geminiVisionCostUsd(attempt.model, attempt.usage),
                    )
                    is Attempt.ModelMissing -> {
                        lastError = attempt.message
                        break
                    }
                    is Attempt.Rejected -> {
                        // A 400 is a refused body: Search grounding on a plan that does not include it,
                        // or a thinking setting the model generation does not take. Drop one at a
                        // time so the photo is still read rather than lost.
                        if (useSearch) {
                            useSearch = false
                            continue
                        }
                        if (useThinking) {
                            useThinking = false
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
        useThinking: Boolean,
    ): Attempt {
        val request = Request.Builder()
            .url(GEMINI_ENDPOINT + model + ":generateContent")
            .header("x-goog-api-key", apiKey)
            .post(
                buildGeminiBody(jpeg, prompt, useSearch, useThinking, model).toString()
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
                    400 -> Attempt.Rejected(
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
                Attempt.Ok(text, model, parseUsage(raw))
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
                    Result(
                        ok = true,
                        text = text,
                        model = model,
                        costUsd = UsageTracker.openAiVisionCostUsd(model, parseOpenAiUsage(raw)),
                    )
                }
            }
        }
        return Result(false, "", error = lastError)
    }

    /** `usageMetadata` of one `generateContent` answer (the picture is most of the prompt). */
    fun parseUsage(raw: String): UsageTracker.TokenUsage? = runCatching {
        GeminiInterpreterProtocol.parseUsageMetadata(JSONObject(raw).optJSONObject("usageMetadata"))
    }.getOrNull()

    /** `usage` of one `chat/completions` vision answer. */
    fun parseOpenAiUsage(raw: String): UsageTracker.TokenUsage? = runCatching {
        val usage = JSONObject(raw).optJSONObject("usage") ?: return null
        val prompt = usage.optLong("prompt_tokens", 0L)
        val completion = usage.optLong("completion_tokens", 0L)
        if (prompt <= 0L && completion <= 0L) {
            null
        } else {
            UsageTracker.TokenUsage(inputTextTokens = prompt, outputTextTokens = completion)
        }
    }.getOrNull()
}
