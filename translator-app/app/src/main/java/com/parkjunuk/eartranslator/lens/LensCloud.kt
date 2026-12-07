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
 * [gemini] answers one *chunk* of at most [LensCloudFormat.MAX_BOXES] boxes: the OCR texts go out
 * with their indexes, and the Korean comes back keyed by the same index. The caller sends the boxes
 * that have no Korean yet in chunks ([LensBatch.chunks]) and joins the results, so a single chunk
 * that fails leaves only its own boxes in the original language.
 *
 * Every method is blocking; the analyzer thread is the only caller. 1.0.20 never refuses a frame
 * because of the number: an answer is read per box ([LensCloudFormat.parseGeminiIndexedAnswer]) and
 * the boxes it skipped stay original.
 */
internal class LensCloud {

    data class Result(
        /** One slot per requested box: its Korean, or `null` when the answer did not carry it. */
        val translations: List<String?>? = null,
        val error: String? = null,
        /** The key's allowance is spent or the minute is full: fall back and stay quiet for a while. */
        val quota: Boolean = false,
        /** A wrong key or a refused request: retrying another model cannot help. */
        val fatal: Boolean = false,
        /** At least one box of the answer had no Korean for its index. */
        val partial: Boolean = false,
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

        /** Body shapes, richest first: schema + thinking, schema only, tokens only. */
        const val CONFIG_COUNT = 3

        /** No second model is tried after this long: the user is still holding the phone up. */
        const val MODEL_CHAIN_BUDGET_MS = 11_000L
    }

    /** The fast models, first three: a frame does not need the whole chain's patience. */
    private val models: List<String> = Translator.geminiModelChain().take(3)

    /** The body shape that last worked for each model; a refused kind is not tried again. */
    private val configAt = HashMap<String, Int>()

    /** A model name that answered 404 will not exist on the next frame either. */
    private val deadModels = HashSet<String>()

    // ── Gemini ───────────────────────────────────────────────────────────────────────────────

    fun gemini(apiKey: String, sourceLabel: String?, texts: List<String>): Result {
        val key = apiKey.trim()
        if (key.isBlank()) {
            return Result(error = "Gemini 키가 없습니다. 렌즈 설정에서 키를 입력해 주세요.", fatal = true)
        }
        if (texts.isEmpty()) return Result(translations = emptyList())
        if (texts.size > LensCloudFormat.MAX_BOXES) {
            // The caller chunks; this only guards a future caller that forgets.
            return Result(error = "한 번에 ${LensCloudFormat.MAX_BOXES}개까지 번역합니다")
        }
        val count = texts.size
        val maxTokens = (180 + count * 90).coerceAtMost(2_048)
        val startedAt = System.currentTimeMillis()
        var lastError = "번역에 실패했습니다"
        for (model in models) {
            if (deadModels.contains(model)) continue
            // A dead network must not keep the analyzer for three timeouts in a row.
            if (System.currentTimeMillis() - startedAt > MODEL_CHAIN_BUDGET_MS) {
                lastError = "Gemini 응답이 너무 늦습니다"
                break
            }
            val answer = sendGemini(key, model, texts, sourceLabel, maxTokens)
            when {
                answer.quota -> return Result(error = answer.error, quota = true)
                answer.auth -> return Result(error = answer.error, fatal = true)
                answer.notFound -> {
                    deadModels.add(model)
                    lastError = answer.error ?: lastError
                }
                answer.text != null -> {
                    val parsed = LensCloudFormat.parseGeminiIndexedAnswer(answer.text, count)
                    if (parsed != null) {
                        val filled = parsed.count { !it.isNullOrBlank() }
                        if (filled == 0) {
                            // A parseable but empty answer (all slots blank): try the next model.
                            lastError = "Gemini가 빈 번역을 보냈습니다"
                        } else {
                            return Result(
                                translations = parsed,
                                model = model,
                                partial = filled < count,
                            )
                        }
                    } else {
                        lastError = "Gemini 응답이 상자 수와 맞지 않습니다 (일부 원문 표시)"
                    }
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
        val auth: Boolean = false,
        val notFound: Boolean = false,
        /** The server refused this body shape (HTTP 400): try a plainer one. */
        val refused: Boolean = false,
    )

    /**
     * One model with the body shapes it might accept. Gemini 3 documents `thinkingLevel`, the 2.5-era
     * `thinkingBudget` is refused intermittently, and a response schema is not accepted everywhere —
     * the interpreter already retries a 400 without its thinking block, and the lens does the same
     * here. Only a refused key (401/403) is fatal; a 400 is a body to change, not a dead end.
     */
    private fun sendGemini(
        key: String,
        model: String,
        texts: List<String>,
        sourceLabel: String?,
        maxTokens: Int,
    ): Reply {
        val start = configAt[model] ?: 0
        var last: Reply? = null
        for (variant in start until CONFIG_COUNT) {
            if (variant > start) Thread.sleep(120)
            val reply = post(key, model, texts, sourceLabel, maxTokens, variant)
            when {
                reply.refused && variant < CONFIG_COUNT - 1 -> last = reply
                reply.text != null -> {
                    configAt[model] = variant
                    return reply
                }
                else -> return reply
            }
        }
        return last ?: Reply(error = "$model 이(가) 요청을 받지 않았습니다")
    }

    private fun post(
        key: String,
        model: String,
        texts: List<String>,
        sourceLabel: String?,
        maxTokens: Int,
        variant: Int,
    ): Reply {
        val body = LensCloudFormat.geminiBody(texts, sourceLabel, maxTokens)
        body.put("generationConfig", config(model, maxTokens, variant))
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
                    400 -> Reply(
                        error = "Gemini가 요청을 거부했습니다 (HTTP 400): ${server.ifBlank { "요청 형식" }}",
                        refused = true,
                    )
                    401, 403 -> Reply(error = "이 Gemini 키로는 번역할 수 없습니다 (HTTP ${result.code})", auth = true)
                    404 -> Reply(error = "모델 $model 을(를) 찾을 수 없습니다", notFound = true)
                    else -> Reply(error = "Gemini 번역 실패 (HTTP ${result.code}): ${server.ifBlank { "알 수 없는 오류" }}")
                }
            }
            val text = LensCloudFormat.geminiText(raw)
            if (text.isBlank()) {
                val why = LensCloudFormat.geminiFinishReason(raw)
                Reply(
                    error = if (why == "MAX_TOKENS") {
                        "Gemini 답변이 길이 제한에 잘렸습니다"
                    } else {
                        "Gemini가 빈 답변을 보냈습니다"
                    },
                )
            } else {
                Reply(text = text)
            }
        }
    }

    /**
     * Variant 0: the model's own thinking setting plus a JSON schema.
     * Variant 1: the same, without the schema.
     * Variant 2: tokens only — the body the interpreter falls back to on a 400.
     */
    private fun config(model: String, maxTokens: Int, variant: Int): JSONObject {
        if (variant >= 2) return JSONObject().put("maxOutputTokens", maxTokens)
        val config = Translator.generationConfig(model)
        config.put("maxOutputTokens", maxTokens)
        if (variant == 0) {
            config.put("responseMimeType", "application/json")
            config.put("responseSchema", LensCloudFormat.geminiSchema())
        } else {
            config.put("responseMimeType", "application/json")
        }
        return config
    }

    // ── Google Cloud Translation v2 (kept for the next step) ─────────────────────────────────

    fun google(apiKey: String, sourceTag: String?, texts: List<String>): Result {
        val key = apiKey.trim()
        if (key.isBlank()) {
            return Result(error = "구글 번역 API 키가 없습니다.", fatal = true)
        }
        if (texts.isEmpty()) return Result(translations = emptyList())
        if (texts.size > LensCloudFormat.MAX_BOXES) {
            return Result(error = "한 번에 ${LensCloudFormat.MAX_BOXES}개까지 번역합니다")
        }
        val count = texts.size
        val form = LensCloudFormat.googleForm(texts, sourceTag)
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
