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
    )

    private const val GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val OPENAI_BASE = "https://api.openai.com/v1"
    private const val BUSY_RETRY_DELAY_MS = 400L
    private const val OPENAI_CHAT_MODEL = "gpt-4o-mini"

    /**
     * The fastest Gemini models for one spoken sentence, tried in this order.
     *
     * 1.0.3 drops the names that were only guesses (`gemini-3.8-flash` and friends went straight
     * to 404, and each 404 was a full round trip before the real model was tried): that dead first
     * attempt was most of the "번역이 너무 오래 걸린다" the user reported. flash-lite answers a short
     * utterance fastest, flash is the fallback when it is busy.
     */
    private val geminiModels = listOf("gemini-2.5-flash-lite", "gemini-2.5-flash")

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

    /** The request settings that keep a one-sentence translation fast (no thinking pause). */
    fun generationConfig(): JSONObject = JSONObject()
        .put("temperature", 0.2)
        .put("maxOutputTokens", 600)
        .put("thinkingConfig", JSONObject().put("thinkingBudget", 0))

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
                        return Result(true, parsed.first, parsed.second, attempt.model)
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
                is Attempt.Ok -> return Result(true, text, attempt.text.trim(), attempt.model)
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
        data class Ok(val text: String, val model: String) : Attempt
        data class Missing(val message: String) : Attempt
        data class Busy(val message: String) : Attempt
        /** [fatal] when retrying with another model cannot help (bad key, rejected request). */
        data class Failed(val message: String, val fatal: Boolean = false) : Attempt
    }

    private fun requestGemini(
        apiKey: String,
        model: String,
        prompt: String,
        audio: ByteArray?,
    ): Attempt {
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
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put(
                "generationConfig",
                generationConfig(),
            )
            .toString()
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
                    400 -> Attempt.Failed("요청이 거부되었습니다 (HTTP 400): ${serverMessage ?: "음성 형식을 확인하세요"}", fatal = true)
                    401, 403 -> Attempt.Failed("이 키로는 번역을 쓸 수 없습니다 (HTTP ${result.code})", fatal = true)
                    429 -> Attempt.Busy("요청 한도를 넘었습니다. 잠시 뒤 다시 시도하세요.")
                    500, 502, 503, 504 -> Attempt.Busy("모델 $model 이(가) 잠시 과부하입니다 (HTTP ${result.code}).")
                    else -> Attempt.Failed("번역 실패 (HTTP ${result.code}): ${serverMessage ?: "알 수 없는 오류"}")
                }
            }
            val answer = extractGeminiText(raw)
            if (answer.isBlank()) return Attempt.Failed("모델이 빈 답변을 보냈습니다")
            return Attempt.Ok(answer, model)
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
        )
    }

    private fun translateTextOpenAi(apiKey: String, text: String, target: PartnerLanguage): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, error = "OpenAI API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        val chat = chat(key, textPrompt(text, target))
        return if (chat.ok) {
            Result(true, text, chat.text.trim(), chat.model)
        } else {
            Result(false, error = chat.error)
        }
    }

    private data class TextResult(val ok: Boolean, val text: String = "", val model: String = "", val error: String? = null)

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
                TextResult(true, text, OPENAI_CHAT_MODEL)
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
}
