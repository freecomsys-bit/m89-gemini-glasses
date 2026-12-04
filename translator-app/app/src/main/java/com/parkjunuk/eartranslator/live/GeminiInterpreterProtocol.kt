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
}

/**
 * The Gemini Live wire format of the interpreter.
 *
 * It is the setup shape `M89 비서` verified on the phone (`BidiGenerateContent`, PCM16 in/out,
 * Korean speech config, transcription, context compression), reduced to what a simultaneous
 * interpreter needs: no tools, no camera, no search. The one thing it adds is the strict
 * interpreter instruction, which is what stops the model from answering the other person instead
 * of translating them.
 */
object GeminiInterpreterProtocol {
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
        searchTools: Boolean = true,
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
                JSONObject().put("text", InterpreterPrompt.systemInstruction(mode, listen, left, right)),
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
        // The assistant answers questions about the world, so it gets Google Search grounding. The
        // interpreter stays tool-free on purpose: a tool would let it act instead of translate.
        // [searchTools] false is the retry for a key or model that refuses the tool.
        if (mode == AssistantMode.ASSISTANT && searchTools) {
            setup.put("tools", assistantTools())
        }
        return JSONObject().put("setup", setup).toString()
    }

    /**
     * The tools an AI 비서 session declares. Google Search is what turns "실시간 데이터베이스 접근
     * 권한이 없어 알려줄 수 없다" into a real answer about today's weather, news or exchange rate.
     */
    fun assistantTools(): JSONArray = JSONArray().put(JSONObject().put("googleSearch", JSONObject()))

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
        if (message.has("setupComplete")) events += InterpreterEvent.SetupComplete
        message.optJSONObject("sessionResumptionUpdate")
            ?.optString("newHandle")
            ?.takeIf { it.isNotBlank() }
            ?.let { events += InterpreterEvent.Resumption(it) }
        message.optJSONObject("goAway")?.let { goAway ->
            events += InterpreterEvent.GoAway(goAway.optString("timeLeft"))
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

    const val ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
}
