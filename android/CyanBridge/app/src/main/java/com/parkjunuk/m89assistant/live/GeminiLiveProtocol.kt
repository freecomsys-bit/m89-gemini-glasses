package com.parkjunuk.m89assistant.live

import android.util.Base64
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** One reaction-worthy item of a Gemini Live server message, in the order it must be handled. */
sealed interface LiveServerEvent {
    /** A top-level `error`; when present it is the only event of the message. */
    data class Error(val message: String, val raw: String) : LiveServerEvent

    data object SetupComplete : LiveServerEvent

    data class SessionResumptionUpdate(val newHandle: String) : LiveServerEvent

    data class GoAway(val timeLeft: String) : LiveServerEvent

    data class Transcription(val input: Boolean, val text: String) : LiveServerEvent

    data object Interrupted : LiveServerEvent

    /** Decoded 24 kHz mono PCM16 model audio from one `modelTurn` part. */
    class ModelAudio(val pcm: ByteArray) : LiveServerEvent

    data object TurnComplete : LiveServerEvent
}

/**
 * Pure Gemini Live WebSocket codec: builds every outgoing frame and decodes incoming frames.
 * Ported unchanged from the sixth-patch build (`GeminiLiveProtocol`): the setup shape —
 * `generationConfig.speechConfig`, `TURN_INCLUDES_ALL_INPUT`, the MINIMAL fallback — is what the
 * M89-S device verified.
 */
object GeminiLiveProtocol {
    const val INPUT_SAMPLE_RATE_HZ = 16_000
    const val OUTPUT_SAMPLE_RATE_HZ = 24_000
    const val INPUT_AUDIO_MIME_TYPE = "audio/pcm;rate=$INPUT_SAMPLE_RATE_HZ"
    const val IMAGE_MIME_TYPE = "image/jpeg"

    /** How much of the documented setup a key-only session sends. */
    enum class SetupProfile { FULL, MINIMAL }

    /**
     * Builds the `setup` frame. [FULL] carries VAD tuning, context compression, resumption and
     * transcriptions; [MINIMAL] carries only the fields every Live model accepts and is used to
     * retry once when the server rejects [FULL] with "Invalid JSON payload".
     */
    fun buildSetup(
        model: String,
        language: String,
        voice: String,
        systemPrompt: String,
        profile: SetupProfile = SetupProfile.FULL,
    ): String {
        val assistantPrompt = systemPrompt.trim().take(4_000).ifBlank { DEFAULT_ASSISTANT_PROMPT }
        val systemInstructionText = listOf(
            assistantPrompt,
            "You are Gemini Live in the user's M89-S smart glasses.",
            "You support 97 languages. Respond in the language the user is currently speaking, defaulting to $language only when unclear. Switch immediately when the user asks to speak another language.",
            "Keep spoken answers concise, helpful, and safe for a hands-free conversation.",
            "When a fresh glasses photo comes with a question, use it as visual context and answer what matters first.",
        ).joinToString(" ")
        val systemInstruction = JSONObject().put(
            "parts",
            JSONArray().put(JSONObject().put("text", systemInstructionText)),
        )
        val generationConfig = JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
        generationConfig.put("speechConfig", speechConfig(language, voice))
        val setup = JSONObject()
            .put("model", model)
            .put("generationConfig", generationConfig)
            .put("systemInstruction", systemInstruction)
        if (profile == SetupProfile.FULL) {
            val automaticActivityDetection = JSONObject()
                .put("disabled", false)
                .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                .put("prefixPaddingMs", 40)
                .put("silenceDurationMs", 500)
            val realtimeInputConfig = JSONObject()
                .put("automaticActivityDetection", automaticActivityDetection)
                .put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                // The documented enum; the older TURN_INCLUDES_AUDIO_ACTIVITY_AND_ALL_VIDEO is
                // rejected by the current API and made the server refuse the whole setup.
                .put("turnCoverage", "TURN_INCLUDES_ALL_INPUT")
            val contextWindowCompression = JSONObject()
                .put("triggerTokens", 25_000)
                .put("slidingWindow", JSONObject().put("targetTokens", 8_000))
            setup.put("realtimeInputConfig", realtimeInputConfig)
            // Live Google Search: the model can answer about today's weather, news, prices and other
            // current facts instead of only what it was trained on. If a key or model refuses the
            // tool, the server rejects this FULL setup and the session retries MINIMAL, which
            // carries no tools.
            setup.put("tools", JSONArray().put(JSONObject().put("googleSearch", JSONObject())))
            setup.put("inputAudioTranscription", JSONObject())
            setup.put("outputAudioTranscription", JSONObject())
            setup.put("sessionResumption", JSONObject())
            setup.put("contextWindowCompression", contextWindowCompression)
        }
        return JSONObject().put("setup", setup).toString()
    }

    /** `speechConfig` belongs to `generationConfig`; a top-level one is rejected with 1007. */
    private fun speechConfig(language: String, voice: String): JSONObject {
        val languageCode = language.takeIf { it.isNotBlank() } ?: "ko-KR"
        val voiceName = voice.takeIf { it.isNotBlank() } ?: "Kore"
        return JSONObject()
            .put("languageCode", languageCode)
            .put(
                "voiceConfig",
                JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voiceName)),
            )
    }

    /** A completed user text turn (`clientContent`), capped at 2,000 characters. */
    fun buildClientTextTurn(text: String): String {
        val parts = JSONArray().put(JSONObject().put("text", text.take(2_000)))
        return clientContentTurn(parts)
    }

    /**
     * A photo question as one completed user turn: the image (`inlineData`) and then its text,
     * both in `clientContent`, which the model receives in order.
     */
    fun buildClientImageTurn(mimeType: String, bytes: ByteArray, text: String): String {
        val parts = JSONArray()
            .put(
                JSONObject().put(
                    "inlineData",
                    JSONObject()
                        .put("mimeType", mimeType)
                        .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)),
                ),
            )
            .put(JSONObject().put("text", text.take(2_000)))
        return clientContentTurn(parts)
    }

    private fun clientContentTurn(parts: JSONArray): String {
        val content = JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("turnComplete", true)
        return JSONObject().put("clientContent", content).toString()
    }

    /** A `realtimeInput` media blob; [field] is `audio` or `video`. */
    fun buildRealtimeBlob(field: String, mimeType: String, bytes: ByteArray): String {
        val realtimeInput = JSONObject().put(
            field,
            JSONObject()
                .put("mimeType", mimeType)
                .put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)),
        )
        return JSONObject().put("realtimeInput", realtimeInput).toString()
    }

    /**
     * The WebSocket upgrade request for a personal key (the documented `?key=` query).
     *
     * OkHttp's [HttpUrl] knows only `http` and `https`: handing it a `wss`/`ws` URL throws
     * `IllegalArgumentException: Expected URL scheme 'http' or 'https' but was 'wss'`, which is
     * exactly what closed the 1.0.1-m89 app on the phone. The upgrade itself is done by
     * `OkHttpClient.newWebSocket`, so the request always carries the `https`(or `http`) form of
     * [ENDPOINT].
     */
    fun buildConnectRequest(apiKey: String): Request {
        val url = httpUrl(ENDPOINT).newBuilder()
            .addQueryParameter("key", apiKey)
            .build()
        return Request.Builder().url(url).build()
    }

    /**
     * The `http`/`https` form of a `ws`/`wss` (or already plain) URL, as OkHttp requires. Every
     * `Request.Builder().url(...)`, `.toHttpUrl()` and `HttpUrl.get(...)` in the app goes through
     * here so no socket URL can reach OkHttp with a scheme it rejects.
     */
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
    fun parseServerMessage(raw: String): List<LiveServerEvent>? {
        val message = runCatching { JSONObject(raw) }.getOrElse { return null }
        message.optJSONObject("error")?.let { error ->
            return listOf(LiveServerEvent.Error(error.optString("message"), error.toString()))
        }
        val events = mutableListOf<LiveServerEvent>()
        if (message.has("setupComplete")) events += LiveServerEvent.SetupComplete

        message.optJSONObject("sessionResumptionUpdate")
            ?.optString("newHandle")
            ?.takeIf { it.isNotBlank() }
            ?.let { events += LiveServerEvent.SessionResumptionUpdate(it) }

        message.optJSONObject("goAway")?.let { goAway ->
            events += LiveServerEvent.GoAway(goAway.optString("timeLeft"))
        }

        val serverContent = message.optJSONObject("serverContent") ?: return events
        serverContent.optJSONObject("inputTranscription")
            ?.optString("text")
            ?.takeIf { it.isNotBlank() }
            ?.let { events += LiveServerEvent.Transcription(input = true, text = it) }
        serverContent.optJSONObject("outputTranscription")
            ?.optString("text")
            ?.takeIf { it.isNotBlank() }
            ?.let { events += LiveServerEvent.Transcription(input = false, text = it) }

        if (serverContent.optBoolean("interrupted", false)) events += LiveServerEvent.Interrupted

        val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) {
            for (index in 0 until parts.length()) {
                val encoded = parts.optJSONObject(index)
                    ?.optJSONObject("inlineData")
                    ?.optString("data")
                    .orEmpty()
                if (encoded.isNotBlank()) {
                    runCatching { Base64.decode(encoded, Base64.DEFAULT) }
                        .getOrNull()
                        ?.let { events += LiveServerEvent.ModelAudio(it) }
                }
            }
        }
        if (serverContent.optBoolean("turnComplete", false)) events += LiveServerEvent.TurnComplete
        return events
    }

    /**
     * The v1beta bidiGenerateContent WebSocket of the Generative Language API, in its native `wss`
     * form. It never goes to OkHttp as-is: [buildConnectRequest] takes the `https` form through
     * [httpUrl].
     */
    const val ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    const val DEFAULT_ASSISTANT_PROMPT =
        "You are the user's AI assistant for M89-S smart glasses. " +
            "Answer the user's request directly, most useful answer first, then stop."
}
