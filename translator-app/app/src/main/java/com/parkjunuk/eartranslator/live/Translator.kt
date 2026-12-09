package com.parkjunuk.eartranslator.live

import android.util.Base64
import android.util.Log
import com.parkjunuk.eartranslator.prefs.AiEngine
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.EarPrefs
import com.parkjunuk.eartranslator.prefs.PartnerLanguage
import com.parkjunuk.eartranslator.prefs.SituationPreset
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

    /**
     * 1.0.23: one 👥 sentence of the 🧱 3단 mode — the language, what was said, and the translation,
     * from a single request. [target] is the one the app settled on ([DialogueTurn.target]), not
     * necessarily the one the model printed: the pair decides the ear, so it decides the direction.
     */
    data class DialogueResult(
        val ok: Boolean,
        val target: ConversationLanguage? = null,
        val transcript: String = "",
        val translation: String = "",
        val model: String = "",
        val error: String? = null,
    )

    private const val GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/"
    private const val OPENAI_BASE = "https://api.openai.com/v1"
    private const val BUSY_RETRY_DELAY_MS = 400L
    private const val OPENAI_CHAT_MODEL = "gpt-4o-mini"

    private const val TAG = "Translator"

    /**
     * 1.0.23: the answer was not the JSON the request asked for. The caller retries once with the
     * stricter prompt and, if it happens again, puts this one line on screen and keeps listening.
     */
    private const val BAD_DIALOGUE_JSON = "응답 형식이 올바르지 않습니다"

    /** The recording is my Korean: the chat half of that pipeline stays Korean-to-foreign. */
    private const val TRAVEL_SYSTEM_PROMPT =
        "You are a precise, natural Korean-to-foreign interpreter for a traveler."

    /**
     * 1.0.21: the text request names its own direction, so the system line only has to keep the
     * model to a translation — no greeting, no explanation, no answer.
     */
    private const val TEXT_SYSTEM_PROMPT =
        "You are a precise, natural interpreter. Translate the user's sentence into the language " +
            "asked for and output only that translation: no greeting, no explanation, no answer."

    /**
     * 1.0.23: the chat half of the 👥 3단 mode on the OpenAI engine. It must not be [TEXT_SYSTEM_PROMPT],
     * which asks for a bare translation; this request asks for a JSON object and nothing else.
     */
    private const val DIALOGUE_SYSTEM_PROMPT =
        "You are a precise, natural interpreter. Follow the instruction exactly and answer with " +
            "the JSON object it asks for, and nothing else: no greeting, no explanation, no answer."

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
            AiEngine.GEMINI -> translateAudioGemini(prefs.geminiKey, wav, target, prefs.situation)
            AiEngine.OPENAI -> translateAudioOpenAi(prefs, wav, target, prefs.situation)
        }

    /** Typed fallback, and the retry when a recorded request is rejected. */
    fun translateText(prefs: EarPrefs, text: String, target: PartnerLanguage): Result =
        translateTextTo(prefs, text, target.spoken)

    /**
     * 1.0.21: the same one-shot request, into any of the five 👥 동시대화통역 languages.
     *
     * The 👥 pair is [ConversationLanguage], where Korean is a full member — the fallback after a
     * direction violation has to be able to answer "Japanese in, Korean out" as well, which
     * [PartnerLanguage] cannot say.
     */
    fun translateText(prefs: EarPrefs, text: String, target: ConversationLanguage): Result =
        translateTextTo(prefs, text, target.spoken)

    // ── 1.0.23: 👥 3단 모드 — 한 번의 요청으로 언어 판정 + 번역 ─────────────────────────

    /**
     * One utterance WAV in, `{source_language, transcript, translation}` out.
     *
     * Exactly one request per attempt (the JSON shape is retried once, with
     * [DialogueTurn.strictPrompt]), the fastest model first, and the same quota/busy handling as
     * every other request in this object, so a spent allowance is reported once instead of walking
     * the model chain.
     */
    fun translateDialogue(
        prefs: EarPrefs,
        wav: ByteArray,
        left: ConversationLanguage,
        right: ConversationLanguage,
    ): DialogueResult = when (prefs.engine) {
        AiEngine.GEMINI -> translateDialogueGemini(prefs.geminiKey, wav, left, right, prefs.situation)
        AiEngine.OPENAI -> translateDialogueOpenAi(prefs, wav, left, right, prefs.situation)
    }

    private fun dialogueResult(
        reading: DialogueTurn.Reading,
        model: String,
        transcript: String,
    ): DialogueResult = DialogueResult(
        ok = true,
        target = reading.target,
        transcript = reading.transcript.ifBlank { transcript },
        translation = reading.translation,
        model = model,
    )

    private fun translateDialogueGemini(
        apiKey: String,
        wav: ByteArray,
        left: ConversationLanguage,
        right: ConversationLanguage,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): DialogueResult {
        val key = apiKey.trim()
        if (key.isBlank()) return DialogueResult(false, error = "Gemini API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        var lastError = "번역에 실패했습니다"
        var brokenJson = false
        // Two attempts and no more: the first answer, and one stricter repeat when it was not JSON.
        for (attempt in 0..1) {
            val prompt = if (attempt == 0) {
                DialogueTurn.prompt(left, right, situation)
            } else {
                DialogueTurn.strictPrompt(left, right, situation)
            }
            for (model in geminiModels) {
                var busyRetries = 0
                var leaveModel = false
                while (!leaveModel) {
                    when (val result = requestGemini(key, model, prompt, wav)) {
                        is Attempt.Ok -> {
                            val reading = DialogueTurn.read(result.text, left, right)
                            if (reading != null) {
                                return dialogueResult(reading, result.model, reading.transcript)
                            }
                            Log.w(TAG, "dialogue answer was not the asked JSON (model=$model)")
                            brokenJson = true
                            leaveModel = true
                        }
                        is Attempt.Missing -> {
                            lastError = result.message
                            leaveModel = true
                        }
                        is Attempt.Busy -> {
                            if (busyRetries < 1) {
                                busyRetries++
                                runCatching { Thread.sleep(BUSY_RETRY_DELAY_MS * busyRetries) }
                            } else {
                                lastError = result.message
                                leaveModel = true
                            }
                        }
                        is Attempt.Failed -> {
                            lastError = result.message
                            if (result.fatal) return DialogueResult(false, error = result.message)
                            leaveModel = true
                        }
                        is Attempt.Quota -> return DialogueResult(false, error = result.message)
                    }
                }
                // A wrong shape is a prompt problem, not a model problem: go to the retry instead of
                // spending the rest of the chain on it.
                if (brokenJson) break
            }
        }
        return DialogueResult(false, error = if (brokenJson) BAD_DIALOGUE_JSON else lastError)
    }

    /**
     * The same request on the OpenAI engine: one transcription (the language is not named, because
     * either side may be the one speaking) and one chat call that does the judging and translating.
     */
    private fun translateDialogueOpenAi(
        prefs: EarPrefs,
        wav: ByteArray,
        left: ConversationLanguage,
        right: ConversationLanguage,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): DialogueResult {
        val key = prefs.openAiKey.trim()
        if (key.isBlank()) return DialogueResult(false, error = "OpenAI API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        var transcript = ""
        var lastError = "음성을 알아듣지 못했습니다"
        for (candidate in listOf(prefs.openAiTranscribeModel, "whisper-1").distinct()) {
            val outcome = transcribe(key, wav, candidate, language = null)
            if (outcome.ok) {
                transcript = outcome.text.trim()
                break
            }
            lastError = outcome.error ?: lastError
        }
        if (transcript.isBlank()) return DialogueResult(false, error = lastError)
        var brokenJson = false
        for (attempt in 0..1) {
            val prompt = if (attempt == 0) {
                DialogueTurn.prompt(left, right, situation)
            } else {
                DialogueTurn.strictPrompt(left, right, situation)
            }
            val chat = chat(key, prompt + "\n\n[transcript]\n" + transcript, DIALOGUE_SYSTEM_PROMPT)
            if (!chat.ok) return DialogueResult(false, error = chat.error)
            val reading = DialogueTurn.read(chat.text, left, right)
            if (reading != null) return dialogueResult(reading, chat.model, transcript)
            brokenJson = true
        }
        return DialogueResult(false, error = if (brokenJson) BAD_DIALOGUE_JSON else lastError)
    }

    internal fun translateTextTo(prefs: EarPrefs, text: String, targetSpoken: String): Result {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return Result(false, error = "번역할 내용이 없습니다.")
        val situation = prefs.situation
        return when (prefs.engine) {
            AiEngine.GEMINI -> translateTextGemini(prefs.geminiKey, trimmed, targetSpoken, situation)
            AiEngine.OPENAI -> translateTextOpenAi(prefs.openAiKey, trimmed, targetSpoken, situation)
        }
    }

    /**
     * The one-sentence request. 1.0.12 adds the situation the user tapped (여행·공항 / 식당·카페 /
     * 쇼핑·면세) as one short Korean line, with the same rule the live interpreter carries: choose
     * the words the place uses, never add what was not said.
     */
    internal fun prompt(
        target: PartnerLanguage,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): String = buildString {
        append("다음은 여행 중 한국어 발화다. ")
        append(target.spoken).append("로 자연스럽고 공손한 구어체로 번역해라. ")
        append("의미를 더하거나 빼지 말고 짧게 옮긴다. ")
        if (situation.koHint.isNotBlank()) append(situation.koHint).append(' ')
        append("아래 JSON 형식으로만 답한다: ")
        append("""{"transcript":"들은 그대로의 한국어","translation":"번역문"}""")
    }

    internal fun textPrompt(
        text: String,
        target: PartnerLanguage,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): String = buildString {
        append("다음 한국어를 ${target.spoken}로 자연스럽고 공손한 구어체로 번역해라. ")
        if (situation.koHint.isNotBlank()) append(situation.koHint).append(' ')
        append("번역문만 출력한다:\n")
        append(text)
    }

    /**
     * The one-sentence text request, by language name. 1.0.21 does not assume the source is Korean:
     * in 👥 동시대화통역 the sentence to re-translate is whichever side just spoke.
     */
    internal fun textPromptTo(
        text: String,
        targetSpoken: String,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): String = buildString {
        append("다음 문장을 $targetSpoken 로 자연스럽고 공손한 구어체로 번역해라. ")
        if (situation.koHint.isNotBlank()) append(situation.koHint).append(' ')
        append("번역문만 출력한다:\n")
        append(text)
    }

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

    private fun translateAudioGemini(
        apiKey: String,
        wav: ByteArray,
        target: PartnerLanguage,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, error = "Gemini API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        var lastError = "번역에 실패했습니다"
        for (model in geminiModels) {
            var busyRetries = 0
            while (true) {
                when (val attempt = requestGemini(key, model, prompt(target, situation), wav)) {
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
                    is Attempt.Quota ->
                        // Out of capacity: every model in the chain would answer 429 too.
                        return Result(false, error = attempt.message)
                }
            }
        }
        return Result(false, error = lastError)
    }

    private fun translateTextGemini(
        apiKey: String,
        text: String,
        targetSpoken: String,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, error = "Gemini API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        var lastError = "번역에 실패했습니다"
        for (model in geminiModels) {
            when (val attempt = requestGemini(key, model, textPromptTo(text, targetSpoken, situation), audio = null)) {
                is Attempt.Ok -> return Result(true, text, attempt.text.trim(), attempt.model)
                is Attempt.Missing -> lastError = attempt.message
                is Attempt.Busy -> lastError = attempt.message
                is Attempt.Failed -> {
                    lastError = attempt.message
                    if (attempt.fatal) return Result(false, error = attempt.message)
                }
                is Attempt.Quota -> return Result(false, error = attempt.message)
            }
        }
        return Result(false, error = lastError)
    }

    private sealed interface Attempt {
        data class Ok(val text: String, val model: String) : Attempt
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

        /** The allowance is spent (or the minute is full): the message is already user-ready. */
        data class Quota(val message: String) : Attempt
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
                // A spent allowance or a full minute is not a per-model problem: say it in the
                // one wording, and for an exhausted allowance stop the whole chain here.
                when (GeminiErrorFormatter.kindOf(result.code, raw)) {
                    GeminiErrorFormatter.Kind.PER_MINUTE -> return Attempt.Busy(GeminiErrorFormatter.RATE_LIMITED)
                    GeminiErrorFormatter.Kind.EXHAUSTED -> return Attempt.Quota(GeminiErrorFormatter.QUOTA_EXHAUSTED)
                    GeminiErrorFormatter.Kind.NONE -> Unit
                }
                return when (result.code) {
                    404 -> Attempt.Missing("모델 $model 을(를) 찾을 수 없습니다")
                    400 -> Attempt.Failed(
                        "요청이 거부되었습니다 (HTTP 400): ${serverMessage ?: "음성 형식을 확인하세요"}",
                        fatal = true,
                        code = 400,
                    )
                    401, 403 -> Attempt.Failed("이 키로는 번역을 쓸 수 없습니다 (HTTP ${result.code})", fatal = true)
                    429 -> Attempt.Quota(GeminiErrorFormatter.QUOTA_EXHAUSTED)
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

    private fun translateAudioOpenAi(
        prefs: EarPrefs,
        wav: ByteArray,
        target: PartnerLanguage,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): Result {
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
        val chat = chat(key, prompt(target, situation) + "\n\n[원문]\n" + transcript)
        if (!chat.ok) return Result(false, error = chat.error)
        val parsed = parseJson(chat.text)
        return Result(
            ok = true,
            transcript = parsed.first.ifBlank { transcript },
            translation = parsed.second.ifBlank { chat.text.trim() },
            model = chat.model,
        )
    }

    private fun translateTextOpenAi(
        apiKey: String,
        text: String,
        targetSpoken: String,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): Result {
        val key = apiKey.trim()
        if (key.isBlank()) return Result(false, error = "OpenAI API 키가 없습니다. 설정에서 키를 입력해 주세요.")
        val chat = chat(key, textPromptTo(text, targetSpoken, situation), TEXT_SYSTEM_PROMPT)
        return if (chat.ok) {
            Result(true, text, chat.text.trim(), chat.model)
        } else {
            Result(false, error = chat.error)
        }
    }

    private data class TextResult(val ok: Boolean, val text: String = "", val model: String = "", val error: String? = null)

    /**
     * [language] names the spoken language when it is known ("ko" for my own recording); null lets
     * the model detect it, which is what the 👥 3단 mode needs because either side may be speaking.
     */
    private fun transcribe(
        apiKey: String,
        wav: ByteArray,
        model: String,
        language: String? = "ko",
    ): TextResult {
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart(
                "file",
                "speech.wav",
                wav.toRequestBody("audio/wav".toMediaType()),
            )
        // The audio of "내 말 통역하기" is always my Korean: naming it skips the language guess and
        // shortens the round trip. The 3단 mode passes null and lets the recording speak for itself.
        if (!language.isNullOrBlank()) builder.addFormDataPart("language", language)
        val body = builder.build()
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

    private fun chat(apiKey: String, user: String, system: String = TRAVEL_SYSTEM_PROMPT): TextResult {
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
                            .put("content", system),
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
