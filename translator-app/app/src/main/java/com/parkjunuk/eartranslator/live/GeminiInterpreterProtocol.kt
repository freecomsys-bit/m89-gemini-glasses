package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import java.util.Base64
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** One thing a Live server frame asks the app to do, in the order it must be handled. */
sealed interface InterpreterEvent {
    /** A top-level `error`; when present it is the only event of the message. */
    data class Error(val message: String, val raw: String) : InterpreterEvent

    data object SetupComplete : InterpreterEvent

    data class Resumption(val handle: String) : InterpreterEvent

    data class GoAway(val timeLeft: String) : InterpreterEvent

    /** A fragment of what the speaker said, as the server heard it. */
    data class OriginalDelta(val text: String) : InterpreterEvent

    /** A fragment of the Korean translation, as the server speaks it. */
    data class TranslationDelta(val text: String) : InterpreterEvent

    data object Interrupted : InterpreterEvent

    /** Decoded 24 kHz mono PCM16 Korean speech. */
    class Audio(val pcm: ByteArray) : InterpreterEvent

    data object TurnComplete : InterpreterEvent

    /**
     * `toolCall.functionCalls[]`: in the AI 비서 mode the model asks the app to run a tool. Only
     * `take_photo` is declared, so the app answers it with one phone photo.
     */
    data class ToolCall(val calls: List<LiveFunctionCall>) : InterpreterEvent

    /** The model withdrew a tool call before the app answered it. */
    data class ToolCallCancellation(val ids: List<String>) : InterpreterEvent

    /**
     * 1.0.9: `usageMetadata` of a turn the server priced itself (audio and text tokens apart).
     * The balance card prefers this over its own per-second estimate.
     */
    data class Usage(val usage: UsageTracker.TokenUsage) : InterpreterEvent
}

/** One function call the server asks the app to run. */
data class LiveFunctionCall(val id: String, val name: String)

/**
 * The Gemini Live wire format of the interpreter.
 *
 * It is the setup shape `M89 비서` verified on the phone (`BidiGenerateContent`, PCM16 in/out,
 * Korean speech config, transcription, context compression), reduced to what a simultaneous
 * interpreter needs: no tools, no camera, no search. The one thing it adds is the strict
 * interpreter instruction, which is what stops the model from answering the other person instead
 * of translating them.
 *
 * 1.0.5 adds the AI 비서's phone-camera tool: `assistantTools` declares `take_photo` beside Google
 * Search, `buildClientImageTurn` asks about a 📸 photo, and `buildToolResponse` answers a
 * `toolCall` with the picture attached. The interpreter modes still declare no tool at all.
 */
object GeminiInterpreterProtocol {
    /** The one function the AI 비서 mode declares, and the name the model calls. */
    const val TAKE_PHOTO = "take_photo"
    const val IMAGE_MIME_TYPE = "image/jpeg"

    const val INPUT_SAMPLE_RATE_HZ = 16_000
    const val OUTPUT_SAMPLE_RATE_HZ = 24_000
    const val INPUT_AUDIO_MIME_TYPE = "audio/pcm;rate=$INPUT_SAMPLE_RATE_HZ"
    const val OUTPUT_LANGUAGE = "ko-KR"

    /** The instruction the brief pins down, shared with the OpenAI path ([InterpreterPrompt]). */
    const val STRICT_PROMPT = InterpreterPrompt.STRICT

    fun languageRule(listen: ListenLanguage): String = InterpreterPrompt.languageRule(listen)

    fun systemInstruction(listen: ListenLanguage): String =
        InterpreterPrompt.systemInstruction(listen)

    /** How much of the documented setup a session sends. */
    enum class SetupProfile {
        /** VAD tuning, transcriptions, context compression and resumption. */
        FULL,

        /** What a model that refused a FULL-only field still accepts: transcriptions and resumption. */
        MINIMAL,
    }

    /**
     * Builds the `setup` frame. The speech config sits in `generationConfig` (a top-level one is
     * rejected with 1007), and the output language is Korean: the earbuds must hear Korean
     * whatever the other person speaks.
     *
     * 1.0.4 adds one exception, [AssistantMode.DUAL_EAR]: there the output alternates between two
     * languages, so no single `languageCode` is pinned and the model speaks each translation in the
     * language it was written in. Pinning `ko-KR` there would read a Japanese translation with a
     * Korean voice instead of giving the R ear Japanese.
     */
    fun buildSetup(
        model: String,
        listen: ListenLanguage,
        voice: String,
        profile: SetupProfile = SetupProfile.FULL,
        resumeHandle: String? = null,
        mode: AssistantMode = AssistantMode.INTERPRET,
        toolProfile: ToolProfile = ToolProfile.SEARCH_AND_CAMERA,
        left: ConversationLanguage = ConversationLanguage.KOREAN,
        right: ConversationLanguage = ConversationLanguage.ENGLISH,
    ): String {
        val speechConfig = JSONObject()
        if (mode != AssistantMode.DUAL_EAR) {
            speechConfig.put("languageCode", OUTPUT_LANGUAGE)
        }
        speechConfig.put(
            "voiceConfig",
            JSONObject().put(
                "prebuiltVoiceConfig",
                JSONObject().put("voiceName", voice.ifBlank { "Kore" }),
            ),
        )
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("speechConfig", speechConfig)
        val systemInstruction = JSONObject().put(
            "parts",
            JSONArray().put(
                JSONObject().put(
                    "text",
                    InterpreterPrompt.systemInstruction(
                        mode = mode,
                        listen = listen,
                        left = left,
                        right = right,
                        cameraTool = mode == AssistantMode.ASSISTANT && toolProfile.camera,
                    ),
                ),
            ),
        )
        val setup = JSONObject()
            .put("model", "models/" + model.trim().removePrefix("models/"))
            .put("generationConfig", generationConfig)
            .put("systemInstruction", systemInstruction)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
        if (profile == SetupProfile.FULL) {
            // START_SENSITIVITY_HIGH / END_SENSITIVITY_LOW plus a short silence tail is what makes
            // the translation follow the speaker almost word for word instead of after a pause.
            val activityDetection = JSONObject()
                .put("disabled", false)
                .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                .put("prefixPaddingMs", 40)
                .put("silenceDurationMs", 400)
            setup.put(
                "realtimeInputConfig",
                JSONObject()
                    .put("automaticActivityDetection", activityDetection)
                    .put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                    .put("turnCoverage", "TURN_INCLUDES_ALL_INPUT"),
            )
            // A conversation can run for an hour; without compression the session would run out of
            // context and fall silent.
            setup.put(
                "contextWindowCompression",
                JSONObject()
                    .put("triggerTokens", 20_000)
                    .put("slidingWindow", JSONObject().put("targetTokens", 6_000)),
            )
        }
        val resumption = JSONObject()
        resumeHandle?.takeIf { it.isNotBlank() }?.let { resumption.put("handle", it) }
        setup.put("sessionResumption", resumption)
        // The assistant answers questions about the world, so it gets Google Search grounding, and
        // it can look through the phone camera when the question is about what is in front of the
        // user. The interpreter stays tool-free on purpose: a tool would let it act instead of
        // translate. [toolProfile] is how a key or model that refuses a tool still gets a session.
        if (mode == AssistantMode.ASSISTANT && (toolProfile.search || toolProfile.camera)) {
            setup.put("tools", assistantTools(toolProfile))
        }
        return JSONObject().put("setup", setup).toString()
    }

    /**
     * The tools an AI 비서 session declares. Google Search is what turns "실시간 데이터베이스 접근
     * 권한이 없어 알려줄 수 없다" into a real answer about today's weather, news or exchange rate;
     * `take_photo` is what lets "이거 뭐야?" be answered from a fresh picture.
     */
    fun assistantTools(toolProfile: ToolProfile = ToolProfile.SEARCH_AND_CAMERA): JSONArray {
        val tools = JSONArray()
        if (toolProfile.search) tools.put(JSONObject().put("googleSearch", JSONObject()))
        if (toolProfile.camera) {
            tools.put(JSONObject().put("functionDeclarations", JSONArray().put(takePhotoDeclaration())))
        }
        return tools
    }

    /**
     * `take_photo`: no arguments, and BLOCKING so the model waits for the picture before it speaks
     * instead of talking first and looking afterwards. The wording is `M89 비서` 1.0.7's verified
     * declaration: a look-at-this question always needs a NEW photo, even when an earlier one is
     * already in the conversation.
     */
    fun takePhotoDeclaration(): JSONObject = JSONObject()
        .put("name", TAKE_PHOTO)
        .put(
            "description",
            "Takes one photo with the phone's back camera and returns it. " +
                "Call this BEFORE you answer whenever the user asks about what they are looking at: " +
                "what something is, what is in front of them, reading a menu, sign, label or price, " +
                "translating text they can see, or checking a person or an object. " +
                "Such a question always needs a NEW photo: even when an earlier photo is already in " +
                "the conversation, take a new one and answer from it, unless the user explicitly asks " +
                "about that earlier photo. One photo is enough for one question. " +
                "Do not call it for weather, news, general knowledge, small talk or language practice.",
        )
        .put("behavior", "BLOCKING")
        .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))

    /**
     * A photo question as one completed user turn: the image (`inlineData`) and then its text, both
     * in `clientContent`, so the model receives them in order and cannot answer before the picture
     * is in. `M89 비서` verified this shape on the phone.
     */
    fun buildClientImageTurn(mimeType: String, bytes: ByteArray, text: String): String {
        val parts = JSONArray()
            .put(inlineDataPart(mimeType, bytes))
            .put(JSONObject().put("text", text.take(2_000)))
        val content = JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("turnComplete", true)
        return JSONObject().put("clientContent", content).toString()
    }

    private fun inlineDataPart(mimeType: String, bytes: ByteArray): JSONObject = JSONObject().put(
        "inlineData",
        JSONObject()
            .put("mimeType", mimeType)
            .put("data", Base64.getEncoder().encodeToString(bytes)),
    )

    /**
     * Answers one `toolCall` with the matching `id` and `name`. [image] goes in as the
     * `functionResponse.parts[].inlineData` the Live API documents for a multimodal function
     * response, so the model has the picture the moment it reads the result.
     */
    fun buildToolResponse(
        callId: String,
        name: String,
        payload: JSONObject,
        image: ByteArray? = null,
        mimeType: String = IMAGE_MIME_TYPE,
    ): String {
        val response = JSONObject()
            .put("id", callId)
            .put("name", name)
            .put("response", payload)
        if (image != null) {
            response.put("parts", JSONArray().put(inlineDataPart(mimeType, image)))
        }
        return JSONObject()
            .put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(response)))
            .toString()
    }

    /** A `realtimeInput` media blob; [field] is `audio` or `video`. */
    fun buildRealtimeBlob(field: String, mimeType: String, bytes: ByteArray): String = JSONObject()
        .put(
            "realtimeInput",
            JSONObject()
                .put(field, JSONObject().put("mimeType", mimeType).put("data", Base64.getEncoder().encodeToString(bytes))),
        )
        .toString()

    /** One `realtimeInput.audio` blob: 100 ms of 16 kHz mono PCM16. */
    fun buildAudio(pcm16k: ByteArray): String = JSONObject()
        .put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", INPUT_AUDIO_MIME_TYPE)
                    .put("data", Base64.getEncoder().encodeToString(pcm16k)),
            ),
        )
        .toString()

    /** A typed question, sent as realtime text input so the answer still comes back as speech. */
    fun buildText(text: String): String = JSONObject()
        .put("realtimeInput", JSONObject().put("text", text.trim()))
        .toString()

    /**
     * The WebSocket upgrade for a personal key (`?key=`). OkHttp accepts only `http`/`https`, so a
     * `wss` URL thrown at it is exactly what once closed the app on the phone.
     */
    fun buildConnectRequest(apiKey: String): Request = Request.Builder()
        .url(httpUrl(ENDPOINT).newBuilder().addQueryParameter("key", apiKey.trim()).build())
        .build()

    fun httpUrl(raw: String): HttpUrl {
        val trimmed = raw.trim()
        val plain = when {
            trimmed.startsWith("wss://", ignoreCase = true) -> "https://" + trimmed.substring(6)
            trimmed.startsWith("ws://", ignoreCase = true) -> "http://" + trimmed.substring(5)
            else -> trimmed
        }
        return plain.toHttpUrl()
    }

    /** Decodes one server frame; `null` when it is not a JSON object. */
    fun parseServerMessage(raw: String): List<InterpreterEvent>? {
        val message = runCatching { JSONObject(raw) }.getOrElse { return null }
        message.optJSONObject("error")?.let { error ->
            return listOf(InterpreterEvent.Error(error.optString("message"), error.toString()))
        }
        val events = mutableListOf<InterpreterEvent>()
        parseUsageMetadata(message.optJSONObject("usageMetadata"))?.let {
            events += InterpreterEvent.Usage(it)
        }
        if (message.has("setupComplete")) events += InterpreterEvent.SetupComplete
        message.optJSONObject("sessionResumptionUpdate")
            ?.optString("newHandle")
            ?.takeIf { it.isNotBlank() }
            ?.let { events += InterpreterEvent.Resumption(it) }
        message.optJSONObject("goAway")?.let { goAway ->
            events += InterpreterEvent.GoAway(goAway.optString("timeLeft"))
        }
        message.optJSONObject("toolCall")?.let { toolCall ->
            val listed = toolCall.optJSONArray("functionCalls")
            val calls = mutableListOf<LiveFunctionCall>()
            if (listed != null) {
                for (index in 0 until listed.length()) {
                    val call = listed.optJSONObject(index) ?: continue
                    val id = call.optString("id")
                    val name = call.optString("name")
                    if (id.isNotBlank() && name.isNotBlank()) calls += LiveFunctionCall(id, name)
                }
            }
            if (calls.isNotEmpty()) events += InterpreterEvent.ToolCall(calls)
        }
        message.optJSONObject("toolCallCancellation")?.let { cancellation ->
            val listed = cancellation.optJSONArray("ids")
            val ids = mutableListOf<String>()
            if (listed != null) {
                for (index in 0 until listed.length()) {
                    listed.optString(index).takeIf { it.isNotBlank() }?.let { ids += it }
                }
            }
            if (ids.isNotEmpty()) events += InterpreterEvent.ToolCallCancellation(ids)
        }
        val serverContent = message.optJSONObject("serverContent") ?: return events
        serverContent.optJSONObject("inputTranscription")
            ?.optString("text")
            ?.takeIf { it.isNotBlank() }
            ?.let { events += InterpreterEvent.OriginalDelta(it) }
        serverContent.optJSONObject("outputTranscription")
            ?.optString("text")
            ?.takeIf { it.isNotBlank() }
            ?.let { events += InterpreterEvent.TranslationDelta(it) }
        if (serverContent.optBoolean("interrupted", false)) events += InterpreterEvent.Interrupted
        val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) {
            for (index in 0 until parts.length()) {
                val encoded = parts.optJSONObject(index)
                    ?.optJSONObject("inlineData")
                    ?.optString("data")
                    .orEmpty()
                if (encoded.isNotBlank()) {
                    runCatching { Base64.getMimeDecoder().decode(encoded) }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { events += InterpreterEvent.Audio(it) }
                }
            }
        }
        if (serverContent.optBoolean("turnComplete", false)) events += InterpreterEvent.TurnComplete
        return events
    }

    /**
     * `usageMetadata` of one Live turn (or of one REST answer) as token counts per modality.
     *
     * The Live API reports `promptTokenCount` / `responseTokenCount` with `promptTokensDetails[]` /
     * `responseTokensDetails[]` carrying the modality of each slice; a REST answer reports only the
     * totals. Without the details the whole prompt counts as audio input and the whole answer as
     * audio output, which is what a live conversation is made of; the REST callers price by their
     * own table instead. `null` when the object holds no token count at all.
     */
    fun parseUsageMetadata(usage: JSONObject?): UsageTracker.TokenUsage? {
        if (usage == null) return null
        val prompt = usage.optLong("promptTokenCount", 0L)
        val response = usage.optLong("responseTokenCount", 0L)
            .takeIf { it > 0L } ?: usage.optLong("candidatesTokenCount", 0L)
        val cached = usage.optLong("cachedContentTokenCount", 0L)
        if (prompt <= 0L && response <= 0L && cached <= 0L) return null

        var inputAudio = 0L
        var inputText = 0L
        var sawPromptDetails = false
        val promptDetails = usage.optJSONArray("promptTokensDetails")
        if (promptDetails != null) {
            for (index in 0 until promptDetails.length()) {
                val entry = promptDetails.optJSONObject(index) ?: continue
                val count = entry.optLong("tokenCount", 0L)
                if (count <= 0L) continue
                sawPromptDetails = true
                if (entry.optString("modality").uppercase() == "AUDIO") {
                    inputAudio += count
                } else {
                    inputText += count
                }
            }
        }
        if (!sawPromptDetails) {
            inputAudio = prompt
        } else if (prompt > inputAudio + inputText) {
            // Whatever the details did not classify still came in on the prompt.
            inputText += prompt - inputAudio - inputText
        }

        var outputAudio = 0L
        var outputText = 0L
        var sawResponseDetails = false
        val responseDetails = usage.optJSONArray("responseTokensDetails")
        if (responseDetails != null) {
            for (index in 0 until responseDetails.length()) {
                val entry = responseDetails.optJSONObject(index) ?: continue
                val count = entry.optLong("tokenCount", 0L)
                if (count <= 0L) continue
                sawResponseDetails = true
                if (entry.optString("modality").uppercase() == "AUDIO") {
                    outputAudio += count
                } else {
                    outputText += count
                }
            }
        }
        if (!sawResponseDetails) outputAudio = response

        // The cached slice is already part of the prompt above and is priced separately, so it is
        // taken out of the text side to keep one token from being paid for twice.
        val cachedFromText = minOf(cached, inputText)
        return UsageTracker.TokenUsage(
            inputAudioTokens = inputAudio,
            inputTextTokens = inputText - cachedFromText,
            cachedInputTokens = cached,
            outputAudioTokens = outputAudio,
            outputTextTokens = outputText,
        )
    }

    const val ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
}
