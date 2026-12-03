package com.parkjunuk.m89assistant.live

import android.util.Base64
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** The partner languages the interpreter tab offers. */
enum class TranslateLanguage(val code: String, val label: String, val flag: String, val speakName: String) {
    JAPANESE("ja-JP", "일본어", "🇯🇵", "일본어"),
    ENGLISH("en-US", "영어", "🇺🇸", "영어"),
    CHINESE("zh-CN", "중국어", "🇨🇳", "중국어"),
}

/**
 * Two-way interpreter backend: one Gemini REST call carries the recorded speech (audio/wav) and
 * returns both what was said and its translation, so the screen can show the original line and the
 * partner-facing translation.
 */
object Translator {
    data class Result(
        val ok: Boolean,
        val transcript: String,
        val translation: String,
        val model: String = "",
        val error: String? = null,
    )

    private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/"
    private val models = VisionAnalyzer.MODELS

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /** [fromKorean] true: the user's Korean speech → target language. False: partner → Korean. */
    fun translateAudio(
        apiKey: String,
        wav: ByteArray,
        target: TranslateLanguage,
        fromKorean: Boolean,
    ): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, "", "", error = "Gemini API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        val prompt = buildString {
            append("다음 음성을 듣고 ")
            if (fromKorean) {
                append("한국어 발화를 ").append(target.speakName).append("로 번역해라. ")
            } else {
                append(target.speakName).append(" 발화를 한국어로 번역해라. ")
            }
            append("여행 중 짧은 대화이므로 자연스럽고 공손한 구어체로 번역한다. ")
            append("아래 JSON 형식으로만 답한다: ")
            append("""{"transcript":"들은 그대로의 원문","translation":"번역문"}""")
        }
        return request(key, prompt, audio = wav, text = null).let { outcome ->
            when (outcome) {
                is Attempt.Ok -> {
                    val parsed = parseJson(outcome.text)
                    Result(
                        ok = true,
                        transcript = parsed.first,
                        translation = parsed.second,
                        model = outcome.model,
                    )
                }
                is Attempt.ModelMissing -> Result(false, "", "", error = outcome.message)
                is Attempt.Failed -> Result(false, "", "", error = outcome.message)
            }
        }
    }

    /** Text fallback for typed input, and for a retry when the audio request is rejected. */
    fun translateText(
        apiKey: String,
        text: String,
        target: TranslateLanguage,
        fromKorean: Boolean,
    ): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, "", "", error = "Gemini API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        val trimmed = text.trim()
        if (trimmed.isBlank()) return Result(false, "", "", error = "번역할 내용이 없습니다.")
        val prompt = if (fromKorean) {
            "다음 한국어를 ${target.speakName}로 자연스럽게 번역해라. 번역문만 출력한다:\n$trimmed"
        } else {
            "다음 ${target.speakName}를 한국어로 자연스럽게 번역해라. 번역문만 출력한다:\n$trimmed"
        }
        return when (val outcome = request(key, prompt, audio = null, text = trimmed)) {
            is Attempt.Ok -> Result(true, trimmed, outcome.text.trim(), outcome.model)
            is Attempt.ModelMissing -> Result(false, "", "", error = outcome.message)
            is Attempt.Failed -> Result(false, "", "", error = outcome.message)
        }
    }

    private sealed interface Attempt {
        data class Ok(val text: String, val model: String) : Attempt
        data class ModelMissing(val message: String) : Attempt
        data class Failed(val message: String) : Attempt
    }

    private fun request(apiKey: String, prompt: String, audio: ByteArray?, text: String?): Attempt {
        var lastError = "번역에 실패했습니다"
        for (model in models) {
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
                .put(
                    "contents",
                    JSONArray().put(JSONObject().put("role", "user").put("parts", parts)),
                )
                .put(
                    "generationConfig",
                    JSONObject().put("temperature", 0.2).put("maxOutputTokens", 800),
                )
                .toString()
            val httpRequest = Request.Builder()
                .url(ENDPOINT + model + ":generateContent")
                .header("x-goog-api-key", apiKey)
                .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            val response = runCatching { http.newCall(httpRequest).execute() }
                .getOrElse { return Attempt.Failed("네트워크 오류: ${it.message}") }
            response.use { result ->
                val raw = runCatching { result.body?.string().orEmpty() }.getOrDefault("")
                if (!result.isSuccessful) {
                    val serverMessage = runCatching {
                        JSONObject(raw).optJSONObject("error")?.optString("message")
                    }.getOrNull()
                    when (result.code) {
                        404 -> {
                            lastError = "모델 $model 을(를) 찾을 수 없습니다"
                            return@use
                        }
                        400 -> return Attempt.Failed(
                            "요청이 거부되었습니다 (HTTP 400): ${serverMessage ?: "음성 형식을 확인하세요"}",
                        )
                        401, 403 -> return Attempt.Failed("이 키로는 번역을 쓸 수 없습니다 (HTTP ${result.code})")
                        429 -> return Attempt.Failed("요청 한도를 넘었습니다. 잠시 뒤 다시 시도하세요.")
                        else -> return Attempt.Failed("번역 실패 (HTTP ${result.code}): ${serverMessage ?: "알 수 없는 오류"}")
                    }
                } else {
                    val answer = extractText(raw)
                    if (answer.isBlank()) return Attempt.Failed("모델이 빈 답변을 보냈습니다")
                    return Attempt.Ok(answer, model)
                }
            }
        }
        return Attempt.ModelMissing(lastError)
    }

    /** `{"transcript": "...", "translation": "..."}`; falls back to the whole answer. */
    private fun parseJson(answer: String): Pair<String, String> {
        val trimmed = answer.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val json = runCatching { JSONObject(trimmed) }.getOrNull()
        if (json != null) {
            val transcript = json.optString("transcript").trim()
            val translation = json.optString("translation").trim()
            if (translation.isNotBlank()) return transcript to translation
        }
        return "" to answer.trim()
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
                if (text.isNotBlank()) builder.append(text)
            }
        }
        return builder.toString().trim()
    }
}
