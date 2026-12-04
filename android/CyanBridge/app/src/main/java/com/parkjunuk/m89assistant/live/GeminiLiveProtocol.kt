package com.parkjunuk.m89assistant.live

import java.util.Base64
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** One function call the server asks the client to run (`toolCall.functionCalls[]`). */
data class LiveFunctionCall(val id: String, val name: String, val args: JSONObject?)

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

    /** The model wants these functions run, and each answered with a matching `id`. */
    data class ToolCall(val calls: List<LiveFunctionCall>) : LiveServerEvent

    /** Calls withdrawn because the user interrupted: no response may be sent for these ids. */
    data class ToolCallCancellation(val ids: List<String>) : LiveServerEvent
}

/**
 * Pure Gemini Live WebSocket codec: builds every outgoing frame and decodes incoming frames.
 *
 * The setup shape (`generationConfig.speechConfig`, VAD tuning, MINIMAL fallback) is the one the
 * M89-S device verified in 1.0.5. 1.0.6 adds the `take_photo` function tool: declared in
 * `setup.tools[].functionDeclarations` (OpenAPI-style `parameters` with the v1beta uppercase
 * `OBJECT` schema type), called by the model through a top-level `toolCall` message, and answered
 * with a top-level `toolResponse` whose `functionResponses[]` carry the matching `id` and — for a
 * photo — the JPEG as `parts[].inlineData` (the documented multimodal function response).
 */
object GeminiLiveProtocol {
    const val INPUT_SAMPLE_RATE_HZ = 16_000
    const val OUTPUT_SAMPLE_RATE_HZ = 24_000
    const val INPUT_AUDIO_MIME_TYPE = "audio/pcm;rate=$INPUT_SAMPLE_RATE_HZ"
    const val IMAGE_MIME_TYPE = "image/jpeg"

    /** The only function the app declares: the glasses take one photo the model can look at. */
    const val TAKE_PHOTO = TAKE_PHOTO_TOOL

    /**
     * How much of the documented setup a key-only session sends.
     *
     * The camera tool is the point of 1.0.6, so it survives every profile except [BARE]. A key or
     * model that refuses a FULL-only field (Live Search, VAD tuning, compression) falls to
     * [MINIMAL], which still carries `take_photo`; only a model that refuses function calling
     * falls all the way to [BARE], where the conversation still works and 📸 still works.
     */
    enum class SetupProfile { FULL, MINIMAL, BARE }

    /**
     * Builds the `setup` frame. [FULL] carries VAD tuning, context compression, resumption,
     * transcriptions, Live Search and the camera tool; [MINIMAL] carries the camera tool and the
     * fields every Live model accepts; [BARE] carries neither tool.
     */
    fun buildSetup(
        model: String,
        language: String,
        voice: String,
        systemPrompt: String,
        profile: SetupProfile = SetupProfile.FULL,
    ): String {
        val assistantPrompt = systemPrompt.trim().take(4_000).ifBlank { DEFAULT_ASSISTANT_PROMPT }
        val toolsEnabled = profile != SetupProfile.BARE
        val systemInstructionText = listOf(
            assistantPrompt,
            "You are Gemini Live in the user's M89-S smart glasses.",
            "You support 97 languages. Respond in the language the user is currently speaking, defaulting to $language only when unclear. Switch immediately when the user asks to speak another language.",
            "Keep spoken answers concise, helpful, and safe for a hands-free conversation.",
            "When a fresh glasses photo comes with a question, use it as visual context and answer what matters first.",
            if (toolsEnabled) CAMERA_TOOL_POLICY else NO_CAMERA_TOOL_POLICY,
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
        when (profile) {
            SetupProfile.FULL -> {
                val automaticActivityDetection = JSONObject()
                    .put("disabled", false)
                    .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                    .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                    .put("prefixPaddingMs", 40)
                    // Short silence before the model answers: ordinary talk is answered quickly,
                    // and a look-at-this question is answered by the camera tool instead, which
                    // the model runs before it speaks (behavior BLOCKING).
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
                // Live Google Search: the model can answer about today's weather, news, prices and
                // other current facts instead of only what it was trained on. If a key or model
                // refuses the tool, the server rejects this FULL setup and the session retries
                // MINIMAL, which keeps the camera tool but drops the search tool.
                setup.put("tools", tools(profile))
                setup.put("inputAudioTranscription", JSONObject())
                setup.put("outputAudioTranscription", JSONObject())
                setup.put("sessionResumption", JSONObject())
                setup.put("contextWindowCompression", contextWindowCompression)
            }
            SetupProfile.MINIMAL -> setup.put("tools", tools(profile))
            SetupProfile.BARE -> Unit
        }
        return JSONObject().put("setup", setup).toString()
    }

    /** `setup.tools`: Live Search first (FULL only), then the camera function declaration. */
    private fun tools(profile: SetupProfile): JSONArray {
        val tools = JSONArray()
        if (profile == SetupProfile.FULL) {
            tools.put(JSONObject().put("googleSearch", JSONObject()))
        }
        tools.put(
            JSONObject().put("functionDeclarations", JSONArray().put(takePhotoDeclaration())),
        )
        return tools
    }

    /**
     * `take_photo`: no arguments, and BLOCKING so the model waits for the picture before it
     * answers instead of talking first and looking afterwards.
     *
     * The description says a look-at-this question takes a new photo even when an earlier picture
     * is already in the conversation: the model reads the tool description as strictly as the
     * system instruction, and the old wording let it answer "이게 뭐야?" from a 📸 photo taken
     * minutes before.
     */
    fun takePhotoDeclaration(): JSONObject = JSONObject()
        .put("name", TAKE_PHOTO)
        .put(
            "description",
            "Takes one photo with the smart-glasses camera and returns it. " +
                "Call this BEFORE you answer whenever the user asks about what they are looking at: " +
                "what something is, what is in front of them, reading a menu, sign, label or price, " +
                "translating text they can see, or checking a person or an object. " +
                "Such a question always needs a NEW photo: even when an earlier photo is already in the " +
                "conversation, take a new one and answer from it, unless the user explicitly asks about " +
                "that earlier photo. " +
                "One photo is enough for one question. " +
                "Do not call it for weather, news, general knowledge, small talk or language practice.",
        )
        // Only supported (and only needed) on BidiGenerateContent.
        .put("behavior", "BLOCKING")
        .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))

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
     * both in `clientContent`, which the model receives in order. One ordered turn is what keeps
     * the model from answering before the picture is in — the failure that said "전송된 사진이 없다".
     */
    fun buildClientImageTurn(mimeType: String, bytes: ByteArray, text: String): String {
        val parts = JSONArray()
            .put(inlineDataPart(mimeType, bytes))
            .put(JSONObject().put("text", text.take(2_000)))
        return clientContentTurn(parts)
    }

    private fun inlineDataPart(mimeType: String, bytes: ByteArray): JSONObject = JSONObject().put(
        "inlineData",
        JSONObject()
            .put("mimeType", mimeType)
            .put("data", encode(bytes)),
    )

    private fun clientContentTurn(parts: JSONArray): String {
        val content = JSONObject()
            .put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put("turnComplete", true)
        return JSONObject().put("clientContent", content).toString()
    }

    /**
     * Answers one `toolCall` with the matching `id` and `name`. [image] goes in as the
     * `functionResponse.parts[].inlineData` the Live API documents for multimodal function
     * responses, so the model has the picture the moment it reads the result.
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
            // Function responses attach media in `parts`, not inside the `response` JSON.
            val part = JSONObject().put(
                "inlineData",
                JSONObject()
                    .put("mimeType", mimeType)
                    .put("data", encode(image)),
            )
            response.put("parts", JSONArray().put(part))
        }
        return JSONObject()
            .put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(response)))
            .toString()
    }

    /** A `realtimeInput` media blob; [field] is `audio` or `video`. */
    fun buildRealtimeBlob(field: String, mimeType: String, bytes: ByteArray): String {
        val realtimeInput = JSONObject().put(
            field,
            JSONObject()
                .put("mimeType", mimeType)
                .put("data", encode(bytes)),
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

        message.optJSONObject("toolCall")?.let { toolCall ->
            val calls = mutableListOf<LiveFunctionCall>()
            val listed = toolCall.optJSONArray("functionCalls")
            if (listed != null) {
                for (index in 0 until listed.length()) {
                    val call = listed.optJSONObject(index) ?: continue
                    val name = call.optString("name")
                    if (name.isBlank()) continue
                    calls += LiveFunctionCall(
                        id = call.optString("id"),
                        name = name,
                        args = call.optJSONObject("args"),
                    )
                }
            }
            if (calls.isNotEmpty()) events += LiveServerEvent.ToolCall(calls)
        }

        message.optJSONObject("toolCallCancellation")?.let { cancellation ->
            val ids = mutableListOf<String>()
            val listed = cancellation.optJSONArray("ids")
            if (listed != null) {
                for (index in 0 until listed.length()) {
                    listed.optString(index).takeIf { it.isNotBlank() }?.let { ids += it }
                }
            }
            if (ids.isNotEmpty()) events += LiveServerEvent.ToolCallCancellation(ids)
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
                    runCatching { decode(encoded) }
                        .getOrNull()
                        ?.let { events += LiveServerEvent.ModelAudio(it) }
                }
            }
        }
        if (serverContent.optBoolean("turnComplete", false)) events += LiveServerEvent.TurnComplete
        return events
    }

    /**
     * Base64 without line breaks, as the API expects. `java.util.Base64` rather than the Android
     * one so the protocol can be checked by a plain JVM unit test.
     */
    private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    /** Tolerates line breaks a server may wrap base64 in. */
    private fun decode(text: String): ByteArray = Base64.getMimeDecoder().decode(text)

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

    /**
     * The camera rule, kept out of the user's own prompt so a custom prompt cannot switch the
     * glasses into taking a picture of every sentence.
     *
     * A look-at-this question always takes a NEW photo. A session may already hold an earlier
     * picture (📸 pressed a moment ago), and without this rule the model answered from that old
     * picture instead of the glasses' current view — "이게 뭐야?" described what was captured
     * minutes before.
     */
    const val CAMERA_TOOL_POLICY =
        "Camera: call take_photo ONCE before answering when the answer depends on what is in front of " +
            "the user — what something is, what they are looking at, reading a menu, sign, label, price " +
            "or notice, translating visible text, or checking a person or object. " +
            "A look-at-this question (\"이거 뭐야\", \"이게 뭐야\", \"봐봐\", \"앞에 뭐 있어\", \"읽어줘\", " +
            "\"번역해줘\", \"얼마야\", \"what is this\", \"read this\", \"translate this\") always needs a NEW photo: " +
            "even if an earlier photo is already in this conversation, call take_photo and answer only from " +
            "the picture it returns now. Do not answer such a question from an earlier photo; reuse one only " +
            "when the user explicitly refers back to it (\"아까 그 사진\", \"방금 찍은 사진\"). " +
            "The photo comes back with the tool result; answer only from what it actually shows, most " +
            "important first. " +
            "Never call take_photo for weather, news, general knowledge, small talk, or language " +
            "practice: answer those immediately without a photo. If the tool result says the photo " +
            "failed, say that in one short sentence and move on instead of retrying."

    const val NO_CAMERA_TOOL_POLICY =
        "Camera: this session has no camera tool. If the user asks about what they are looking at, " +
            "say in one short sentence that the camera is unavailable and answer what you can without it."
}
