package com.parkjunuk.eartranslator.live

import android.util.Base64
import com.parkjunuk.eartranslator.prefs.AiEngine
import com.parkjunuk.eartranslator.prefs.EarPrefs
import com.parkjunuk.eartranslator.prefs.PartnerLanguage
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * The one-shot translation behind "내 말 통역하기": my Korean, recorded once, comes back as the
 * partner's language — the pipeline `M89 비서` already proved (one Gemini audio request that
 * returns `{"transcript","translation"}`, or OpenAI transcription plus a chat completion).
 *
 * The continuous direction (the partner into Korean) does not use this; that is the live session.
 */
object Translator {
    data class Result(
        val ok: Boolean,
        val transcript: String = "",
        val translation: String = "",
        val model: String = "",
        val error: String? = null,
        /** 1.0.9: what this call is estimated to have cost, added to the saved total by the caller. */
        val costUsd: Double = 0.0,
    )

    private const val GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val OPENAI_BASE = "https://api.openai.com/v1"
    private const val BUSY_RETRY_DELAY_MS = 400L
    private const val OPENAI_CHAT_MODEL = "gpt-4o-mini"

    /**
     * The fastest Gemini models for one spoken sentence, tried in this order.
     *
     * 1.0.7 leaves the retired 2.5 names behind: `gemini-2.5-flash` was withdrawn and answers 404
     * on this key, and `gemini-2.5-flash-lite` is now limited to keys that already used it. Google's
     * own migration path takes a 2.5 Flash caller to `gemini-3.5-flash-lite`, whose default thinking
     * level is already MINIMAL, so the fastest model is the first one tried; 3.8 Flash and 3.6 Flash
     * follow for throughput, and 2.5 Flash-Lite stays as a last resort for a key that still has it.
     */
    private val geminiModels = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-3.6-flash",
        "gemini-3-flash-preview",
        "gemini-2.5-flash-lite",
    )

    /**
     * Timeouts tuned for a one-sentence request: 5 s to connect and 20 s to read is already
     * generous for 20 s of audio on flash-lite, and failing fast lets the next model or the retry
     * button answer before the user gives up.
     */
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    fun translateAudio(prefs: EarPrefs, wav: ByteArray, target: PartnerLanguage): Result =
        when (prefs.engine) {
            AiEngine.GEMINI -> translateAudioGemini(prefs.geminiKey, wav, target)
            AiEngine.OPENAI -> translateAudioOpenAi(prefs, wav, target)
        }

    /** Typed fallback, and the retry when a recorded request is rejected. */
    fun translateText(prefs: EarPrefs, text: String, target: PartnerLanguage): Result {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return Result(false, error = "번역할 내용이 없습니다.")
        return when (prefs.engine) {
            AiEngine.GEMINI -> translateTextGemini(prefs.geminiKey, trimmed, target)
            AiEngine.OPENAI -> translateTextOpenAi(prefs.openAiKey, trimmed, target)
        }
    }

    private fun prompt(target: PartnerLanguage): String = buildString {
        append("다음은 여행 중 한국어 발화다. ")
        append(target.spoken).append("로 자연스럽고 공손한 구어체로 번역해라. ")
        append("의미를 더하거나 빼지 말고 짧게 옮긴다. ")
        append("아래 JSON 형식으로만 답한다: ")
        append("""{"transcript":"들은 그대로의 한국어","translation":"번역문"}""")
    }

    private fun textPrompt(text: String, target: PartnerLanguage): String =
        "다음 한국어를 ${target.spoken}로 자연스럽고 공손한 구어체로 번역해라. 번역문만 출력한다:\n$text"

    /** The model chain is the speed contract: the fastest first, no guessed names. Tested. */
    fun geminiModelChain(): List<String> = geminiModels

    /**
     * The request settings that keep a one-sentence translation fast (no thinking pause).
     *
     * Gemini 3 controls the pause with `thinkingLevel`; the 2.5-era `thinkingBudget: 0` is deprecated
     * for those models and is refused intermittently (HTTP 400), so each generation gets the form it
     * documents. `temperature` is a deprecated sampling parameter that Gemini 3 ignores today and
     * rejects in later generations, so the app no longer sends it.
     */
    fun generationConfig(model: String = geminiModels.first()): JSONObject {
        val config = JSONObject().put("maxOutputTokens", 600)
        if (model.startsWith("gemini-2.5")) {
            config.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        } else {
            config.put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
        }
        return config
    }

    /** The same request with no thinking block: the retry when a model refuses it (HTTP 400). */
    fun plainGenerationConfig(): JSONObject = JSONObject().put("maxOutputTokens", 600)

    /**
     * Whether a refused request should be sent once more with [plainGenerationConfig].
     *
     * A 400 is a refused body, and the thinking block is the one part a model generation can refuse
     * (thinkingLevel against a 2.5 model, or the retired budget form against a 3.x model). A bad key,
     * a missing model or a quota is not fixed by dropping it.
     */
    fun retriesWithoutThinking(code: Int, config: JSONObject): Boolean =
        code == 400 && config.has("thinkingConfig")

    /** The body of one `generateContent` call; plain JSON so the tests read exactly what is sent. */
    fun buildGeminiBody(
        prompt: String,
        audio: ByteArray?,
        config: JSONObject = generationConfig(),
    ): JSONObject {
        val parts = JSONArray().put(JSONObject().put("text", prompt))
        if (audio != null) {
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", "audio/wav")
                        .put("data", Base64.encodeToString(audio, Base64.NO_WRAP)),
                ),
            )
        }
        return JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("generationConfig", config)
    }

    // ── Gemini ───────────────────────────────────────────────────────────────

    private fun translateAudioGemini(apiKey: String, wav: ByteArray, target: PartnerLanguage): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, error = "Gemini API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        var lastError = "번역에 실패했습니다"
        for (model in geminiModels) {
            var busyRetries = 0
            while (true) {
                when (val attempt = requestGemini(key, model, prompt(target), wav)) {
                    is Attempt.Ok -> {
                        val parsed = parseJson(attempt.text)
                        return Result(
                            ok = true,
                            transcript = parsed.first,
                            translation = parsed.second,
                            model = attempt.model,
                            costUsd = UsageTracker.geminiTranslateCostUsd(attempt.model, attempt.usage),
                        )
                    }
                    is Attempt.Missing -> {
                        lastError = attempt.message
                        break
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
                    is Attempt.Failed -> {
                        lastError = attempt.message
                        // A wrong key or a rejected body will fail on every model; a timeout or a
                        // server hiccup is worth one more try on the next model in the chain.
                        if (attempt.fatal) return Result(false, error = attempt.message)
                        break
                    }
                }
            }
        }
        return Result(false, error = lastError)
    }

    private fun translateTextGemini(apiKey: String, text: String, target: PartnerLanguage): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, error = "Gemini API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        var lastError = "번역에 실패했습니다"
        for (model in geminiModels) {
            when (val attempt = requestGemini(key, model, textPrompt(text, target), audio = null)) {
                is Attempt.Ok -> return Result(
                    ok = true,
                    transcript = text,
                    translation = attempt.text.trim(),
                    model = attempt.model,
                    costUsd = UsageTracker.geminiTranslateCostUsd(attempt.model, attempt.usage),
                )
                is Attempt.Missing -> lastError = attempt.message
                is Attempt.Busy -> lastError = attempt.message
                is Attempt.Failed -> {
                    lastError = attempt.message
                    if (attempt.fatal) return Result(false, error = attempt.message)
                }
            }
        }
        return Result(false, error = lastError)
    }

    private sealed interface Attempt {
        data class Ok(
            val text: String,
            val model: String,
            /** 1.0.9: the tokens the answer reported, when this server generation reports them. */
            val usage: UsageTracker.TokenUsage? = null,
        ) : Attempt
        data class Missing(val message: String) : Attempt
        data class Busy(val message: String) : Attempt
        /**
         * [fatal] when retrying with another model cannot help (bad key, rejected request), and
         * [code] the HTTP status so a 400 can be retried without the thinking block.
         */
        data class Failed(
            val message: String,
            val fatal: Boolean = false,
            val code: Int = 0,
        ) : Attempt
    }

    private fun requestGemini(
        apiKey: String,
        model: String,
        prompt: String,
        audio: ByteArray?,
    ): Attempt {
        val config = generationConfig(model)
        val first = sendGemini(apiKey, model, prompt, audio, config)
        if (first is Attempt.Failed && retriesWithoutThinking(first.code, config)) {
            // The model generation wants another form of the thinking setting: one more try with
            // the plain settings is what Google's migration guide asks for.
            return sendGemini(apiKey, model, prompt, audio, plainGenerationConfig())
        }
        return first
    }

    private fun sendGemini(
        apiKey: String,
        model: String,
        prompt: String,
        audio: ByteArray?,
        config: JSONObject,
    ): Attempt {
        val body = buildGeminiBody(prompt, audio, config).toString()
        val request = Request.Builder()
            .url(GEMINI_ENDPOINT + model + ":generateContent")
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
                    404 -> Attempt.Missing("모델 $model 을(를) 찾을 수 없습니다")
                    400 -> Attempt.Failed(
                        "요청이 거부되었습니다 (HTTP 400): ${serverMessage ?: "음성 형식을 확인하세요"}",
                        fatal = true,
                        code = 400,
                    )
                    401, 403 -> Attempt.Failed("이 키로는 번역을 쓸 수 없습니다 (HTTP ${result.code})", fatal = true)
                    429 -> Attempt.Busy("요청 한도를 넘었습니다. 잠시 뒤 다시 시도하세요.")
                    500, 502, 503, 504 -> Attempt.Busy("모델 $model 이(가) 잠시 과부하입니다 (HTTP ${result.code}).")
                    else -> Attempt.Failed("번역 실패 (HTTP ${result.code}): ${serverMessage ?: "알 수 없는 오류"}")
                }
            }
            val answer = extractGeminiText(raw)
            if (answer.isBlank()) return Attempt.Failed("모델이 빈 답변을 보냈습니다")
            return Attempt.Ok(answer, model, parseUsage(raw))
        }
    }

    // ── OpenAI ───────────────────────────────────────────────────────────────

    private fun translateAudioOpenAi(prefs: EarPrefs, wav: ByteArray, target: PartnerLanguage): Result {
        val key = prefs.openAiKey.trim()
        if (key.isBlank()) return Result(false, error = "OpenAI API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        var transcript = ""
        var lastError = "음성을 알아듣지 못했습니다"
        for (candidate in listOf(prefs.openAiTranscribeModel, "whisper-1").distinct()) {
            val outcome = transcribe(key, wav, candidate)
            if (outcome.ok) {
                transcript = outcome.text.trim()
                break
            }
            lastError = outcome.error ?: lastError
        }
        if (transcript.isBlank()) return Result(false, error = lastError)
        val chat = chat(key, prompt(target) + "\n\n[원문]\n" + transcript)
        if (!chat.ok) return Result(false, error = chat.error)
        val parsed = parseJson(chat.text)
        return Result(
            ok = true,
            transcript = parsed.first.ifBlank { transcript },
            translation = parsed.second.ifBlank { chat.text.trim() },
            model = chat.model,
            costUsd = UsageTracker.openAiTranslateCostUsd(chat.model, chat.usage),
        )
    }

    private fun translateTextOpenAi(apiKey: String, text: String, target: PartnerLanguage): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, error = "OpenAI API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        val chat = chat(key, textPrompt(text, target))
        return if (chat.ok) {
            Result(
                ok = true,
                transcript = text,
                translation = chat.text.trim(),
                model = chat.model,
                costUsd = UsageTracker.openAiTranslateCostUsd(chat.model, chat.usage),
            )
        } else {
            Result(false, error = chat.error)
        }
    }

    private data class TextResult(
        val ok: Boolean,
        val text: String = "",
        val model: String = "",
        val error: String? = null,
        /** 1.0.9: billed tokens of the chat completion, when the server reports them. */
        val usage: UsageTracker.TokenUsage? = null,
    )

    private fun transcribe(apiKey: String, wav: ByteArray, model: String): TextResult {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            // The audio is always my Korean: naming it skips the language guess and shortens the
            // round trip.
            .addFormDataPart("language", "ko")
            .addFormDataPart(
                "file",
                "speech.wav",
                wav.toRequestBody("audio/wav".toMediaType()),
            )
            .build()
        val request = Request.Builder()
            .url("$OPENAI_BASE/audio/transcriptions")
            .header("Authorization", "Bearer $apiKey")
            .post(body)
            .build()
        val response = runCatching { http.newCall(request).execute() }
            .getOrElse { return TextResult(false, error = "네트워크 오류: ${it.message}") }
        response.use { result ->
            val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
            if (!result.isSuccessful) {
                return TextResult(false, error = "음성 인식 실패 (HTTP ${result.code}): ${openAiError(raw)}")
            }
            val text = runCatching { JSONObject(raw).optString("text") }.getOrNull().orEmpty()
            return if (text.isBlank()) {
                TextResult(false, error = "음성을 알아듣지 못했습니다.")
            } else {
                TextResult(true, text, model)
            }
        }
    }

    private fun chat(apiKey: String, user: String): TextResult {
        val body = JSONObject()
            .put("model", OPENAI_CHAT_MODEL)
            .put("temperature", 0.2)
            .put("max_tokens", 400)
            .put(
                "messages",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("role", "system")
                            .put("content", "You are a precise, natural Korean-to-foreign interpreter for a traveler."),
                    )
                    .put(JSONObject().put("role", "user").put("content", user)),
            )
            .toString()
        val request = Request.Builder()
            .url("$OPENAI_BASE/chat/completions")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val response = runCatching { http.newCall(request).execute() }
            .getOrElse { return TextResult(false, error = "네트워크 오류: ${it.message}") }
        response.use { result ->
            val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
            if (!result.isSuccessful) {
                return TextResult(false, error = "번역 실패 (HTTP ${result.code}): ${openAiError(raw)}")
            }
            val text = extractOpenAiText(raw)
            return if (text.isBlank()) {
                TextResult(false, error = "모델이 빈 답변을 보냈습니다")
            } else {
                TextResult(true, text, OPENAI_CHAT_MODEL, usage = parseOpenAiUsage(raw))
            }
        }
    }

    // ── shared ───────────────────────────────────────────────────────────────

    /** `{"transcript": "...", "translation": "..."}`; falls back to the whole answer. */
    fun parseJson(answer: String): Pair<String, String> {
        val trimmed = answer.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        runCatching { JSONObject(trimmed) }.getOrNull()?.let { json ->
            val translation = json.optString("translation").trim()
            if (translation.isNotBlank()) return json.optString("transcript").trim() to translation
        }
        val start = answer.indexOf('{')
        val end = answer.lastIndexOf('}')
        if (start >= 0 && end > start) {
            runCatching { JSONObject(answer.substring(start, end + 1)) }.getOrNull()?.let { json ->
                val translation = json.optString("translation").trim()
                if (translation.isNotBlank()) return json.optString("transcript").trim() to translation
            }
        }
        return "" to answer.trim()
    }

    private fun extractGeminiText(raw: String): String {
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
                if (text.isNotBlank()) builder.append(text)
            }
        }
        return builder.toString().trim()
    }

    private fun extractOpenAiText(raw: String): String {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        val choices = root.optJSONArray("choices") ?: return ""
        val first = choices.optJSONObject(0) ?: return ""
        return first.optJSONObject("message")?.optString("content").orEmpty().trim()
    }

    private fun openAiError(raw: String): String = runCatching {
        JSONObject(raw).optJSONObject("error")?.optString("message")
    }.getOrNull().orEmpty().ifBlank { "알 수 없는 오류" }

    /** `usageMetadata` of one `generateContent` answer, or null when it reported none. */
    fun parseUsage(raw: String): UsageTracker.TokenUsage? = runCatching {
        GeminiInterpreterProtocol.parseUsageMetadata(JSONObject(raw).optJSONObject("usageMetadata"))
    }.getOrNull()

    /** `usage` of one `chat/completions` answer, or null when the server reported none. */
    fun parseOpenAiUsage(raw: String): UsageTracker.TokenUsage? = runCatching {
        val usage = JSONObject(raw).optJSONObject("usage") ?: return null
        val prompt = usage.optLong("prompt_tokens", 0L)
        val completion = usage.optLong("completion_tokens", 0L)
        if (prompt <= 0L && completion <= 0L) {
            null
        } else {
            // A chat turn has no audio tokens: the prompt is text (the transcript is text too) and
            // the answer is text.
            UsageTracker.TokenUsage(inputTextTokens = prompt, outputTextTokens = completion)
        }
    }.getOrNull()
}
