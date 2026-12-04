package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** One decoded OpenAI Realtime server event the interpreter reacts to. */
sealed interface OpenAiInterpreterEvent {
    data object SessionCreated : OpenAiInterpreterEvent

    data object SessionUpdated : OpenAiInterpreterEvent

    data object SpeechStarted : OpenAiInterpreterEvent

    /** A fragment of what the speaker said. */
    data class OriginalDelta(val text: String) : OpenAiInterpreterEvent

    /** The finished transcript of one utterance, for a server that sent no deltas. */
    data class OriginalDone(val text: String) : OpenAiInterpreterEvent

    /** A fragment of the Korean translation. */
    data class TranslationDelta(val text: String) : OpenAiInterpreterEvent

    /** 24 kHz mono PCM16 Korean speech from `response.output_audio.delta`. */
    class Audio(val pcm: ByteArray) : OpenAiInterpreterEvent

    data object ResponseDone : OpenAiInterpreterEvent

    /**
     * The model asked for a tool: in the assistant mode that is [WebSearchTool], and the app has
     * to run it and send the result back before the answer can be spoken.
     */
    data class FunctionCall(
        val name: String,
        val callId: String,
        val arguments: String,
    ) : OpenAiInterpreterEvent

    data class ServerError(val message: String, val param: String?, val code: String?) :
        OpenAiInterpreterEvent

    /**
     * 1.0.9: `response.done`'s `usage` — the tokens the server actually billed for the turn.
     * Sent just before [ResponseDone]; the balance card prices this instead of its own estimate.
     */
    data class Usage(val usage: UsageTracker.TokenUsage) : OpenAiInterpreterEvent
}

/**
 * The OpenAI Realtime wire format of the interpreter, on the GA interface (`/v1/realtime`, no
 * retired `OpenAI-Beta` header).
 *
 * It is the shape `M89 비서` verified: `session.type = "realtime"`, `audio.input`/`audio.output`,
 * `output_modalities`. What it changes is the instruction (the strict interpreter rule) and the
 * turn detection: the server answers 350 ms after the speaker stops, so the Korean follows the
 * other person closely, and the input transcription is pinned to the chosen language where the
 * app knows it.
 */
object OpenAiInterpreterProtocol {
    const val ENDPOINT = "https://api.openai.com/v1/realtime"
    const val DEFAULT_MODEL = "gpt-realtime"
    const val INPUT_SAMPLE_RATE_HZ = 24_000
    const val OUTPUT_SAMPLE_RATE_HZ = 24_000
    const val DEFAULT_TRANSCRIBE_MODEL = "gpt-4o-mini-transcribe"

    val MODELS = listOf("gpt-realtime", "gpt-realtime-2.1", "gpt-realtime-mini", "gpt-realtime-2.1-mini")

    /** Tried in order when the account cannot open the model it asked for. */
    val MODEL_FALLBACKS = listOf("gpt-realtime", "gpt-realtime-mini")

    val VOICES = listOf("marin", "cedar", "alloy", "ash", "coral", "sage", "verse", "shimmer")

    fun normalizeModel(model: String): String {
        val trimmed = model.trim()
        if (trimmed.isBlank()) return DEFAULT_MODEL
        val lower = trimmed.lowercase()
        if (lower.startsWith("gpt-4o-realtime") || lower.startsWith("gpt-4o-mini-realtime")) {
            return DEFAULT_MODEL
        }
        return trimmed
    }

    fun modelChain(model: String): List<String> =
        (listOf(normalizeModel(model)) + MODEL_FALLBACKS).distinct()

    fun normalizeVoice(voice: String): String {
        val trimmed = voice.trim().lowercase()
        return if (trimmed in VOICES) trimmed else "marin"
    }

    fun buildConnectRequest(apiKey: String, model: String): Request = Request.Builder()
        .url(
            ENDPOINT.toHttpUrl().newBuilder()
                .addQueryParameter("model", normalizeModel(model))
                .build(),
        )
        .header("Authorization", "Bearer ${apiKey.trim()}")
        // No `OpenAI-Beta: realtime=v1`: that header selects the retired Beta API.
        .build()

    enum class SessionShape { FULL, MINIMAL }

    /**
     * The GA `session.update`: Korean output audio, the input transcription that feeds the original
     * subtitle, and server VAD that answers as soon as the speaker stops.
     *
     * 1.0.4: in [AssistantMode.DUAL_EAR] the input transcription is left to the model (`listen`
     * is one fixed partner language there, but two people speak), and the instruction is the
     * dual-ear one built from [left] and [right].
     */
    fun buildSessionUpdate(
        listen: ListenLanguage,
        voice: String,
        transcribeModel: String,
        shape: SessionShape = SessionShape.FULL,
        mode: AssistantMode = AssistantMode.INTERPRET,
        toolProfile: ToolProfile = ToolProfile.SEARCH_AND_CAMERA,
        left: ConversationLanguage = ConversationLanguage.KOREAN,
        right: ConversationLanguage = ConversationLanguage.ENGLISH,
    ): String {
        val transcription = JSONObject()
            .put("model", transcribeModel.trim().ifBlank { DEFAULT_TRANSCRIBE_MODEL })
        // Telling the transcriber the language stops an English word inside Japanese from being
        // heard as English. AUTO leaves it to the model, and so does the dual-ear mode, where the
        // speaker changes from sentence to sentence.
        if (mode != AssistantMode.DUAL_EAR) listen.partner?.let { transcription.put("language", it.apiCode) }
        val audioInput = JSONObject().put("format", pcmFormat(INPUT_SAMPLE_RATE_HZ))
        if (shape == SessionShape.FULL) {
            audioInput.put("transcription", transcription)
            audioInput.put(
                "turn_detection",
                JSONObject()
                    .put("type", "server_vad")
                    .put("threshold", 0.5)
                    .put("prefix_padding_ms", 250)
                    .put("silence_duration_ms", 350)
                    .put("create_response", true)
                    .put("interrupt_response", true),
            )
        } else {
            // A refused field is dropped, but the turn detection the interpreter depends on stays.
            audioInput.put(
                "turn_detection",
                JSONObject().put("type", "server_vad").put("create_response", true),
            )
        }
        val audio = JSONObject()
            .put("input", audioInput)
            .put(
                "output",
                JSONObject()
                    .put("format", pcmFormat(OUTPUT_SAMPLE_RATE_HZ))
                    .put("voice", normalizeVoice(voice)),
            )
        val session = JSONObject()
            .put("type", "realtime")
            .put(
                "instructions",
                InterpreterPrompt.systemInstruction(
                    mode = mode,
                    listen = listen,
                    left = left,
                    right = right,
                    cameraTool = mode == AssistantMode.ASSISTANT && toolProfile.camera,
                ).take(8_000),
            )
            .put("output_modalities", JSONArray().put("audio"))
            .put("audio", audio)
        // The assistant may search the live web and look through the phone camera; the interpreter
        // gets no tool, because a tool would let it act instead of translate. [toolProfile] is how
        // an account or model that refuses a tool still gets a session.
        if (mode == AssistantMode.ASSISTANT && (toolProfile.search || toolProfile.camera)) {
            session.put("tools", assistantTools(toolProfile))
            session.put("tool_choice", "auto")
        }
        return JSONObject().put("type", "session.update").put("session", session).toString()
    }

    /** The functions the AI 비서 mode registers on the session: search, and the phone camera. */
    fun assistantTools(toolProfile: ToolProfile = ToolProfile.SEARCH_AND_CAMERA): JSONArray {
        val tools = JSONArray()
        if (toolProfile.search) tools.put(WebSearchTool.toolDefinition())
        if (toolProfile.camera) tools.put(takePhotoToolDefinition())
        return tools
    }

    /**
     * `take_photo` as a Realtime function: no arguments. The wording is `M89 비서` 1.0.7's verified
     * declaration — a look-at-this question always needs a NEW photo — with the phone camera in
     * place of the glasses.
     */
    fun takePhotoToolDefinition(): JSONObject = JSONObject()
        .put("type", "function")
        .put("name", GeminiInterpreterProtocol.TAKE_PHOTO)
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
        .put(
            "parameters",
            JSONObject()
                .put("type", "object")
                .put("properties", JSONObject())
                .put("required", JSONArray()),
        )

    private fun pcmFormat(rate: Int): JSONObject = JSONObject()
        .put("type", "audio/pcm")
        .put("rate", rate)

    /** `input_audio_buffer.append` at the session's 24 kHz PCM16 input format. */
    fun buildAudioAppend(pcm24k: ByteArray): String = JSONObject()
        .put("type", "input_audio_buffer.append")
        .put("audio", Base64.getEncoder().encodeToString(pcm24k))
        .toString()

    /**
     * One user turn with the phone photo, mirrored as `input_image` + `input_text` — the GA shape
     * `M89 비서` verified: `image_url` as a `data:` URI and `detail: high` for small print.
     */
    fun buildImageTurn(image: ByteArray, text: String): String {
        val content = JSONArray()
            .put(
                JSONObject()
                    .put("type", "input_image")
                    .put(
                        "image_url",
                        "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(image),
                    )
                    .put("detail", "high"),
            )
            .put(JSONObject().put("type", "input_text").put("text", text.take(2_000)))
        val item = JSONObject()
            .put("type", "message")
            .put("role", "user")
            .put("content", content)
        return JSONObject()
            .put("type", "conversation.item.create")
            .put("item", item)
            .toString()
    }

    /** `response.create`: ask for the spoken answer after a photo or a tool result was sent. */
    fun buildResponseCreate(): String = JSONObject()
        .put("type", "response.create")
        .put("response", JSONObject().put("output_modalities", JSONArray().put("audio")))
        .toString()

    /** The `function_call_output` item alone, for a tool answer that is not the last frame. */
    fun buildFunctionCallOutputItem(callId: String, output: String): String = JSONObject()
        .put("type", "conversation.item.create")
        .put(
            "item",
            JSONObject()
                .put("type", "function_call_output")
                .put("call_id", callId)
                .put("output", output.take(8_000)),
        )
        .toString()

    /**
     * A typed question: one user text message, then a response, so the answer comes back as speech
     * and transcript like a spoken one.
     */
    fun buildTextMessages(text: String): List<String> = listOf(
        JSONObject()
            .put("type", "conversation.item.create")
            .put(
                "item",
                JSONObject()
                    .put("type", "message")
                    .put("role", "user")
                    .put(
                        "content",
                        JSONArray().put(
                            JSONObject()
                                .put("type", "input_text")
                                .put("text", text.trim()),
                        ),
                    ),
            )
            .toString(),
        JSONObject().put("type", "response.create").toString(),
    )

    /**
     * Hands the model the result of a tool call and asks it to answer now: first the output item,
     * then `response.create`, exactly like a typed question.
     */
    fun buildFunctionCallOutput(callId: String, output: String): List<String> = listOf(
        JSONObject()
            .put("type", "conversation.item.create")
            .put(
                "item",
                JSONObject()
                    .put("type", "function_call_output")
                    .put("call_id", callId)
                    .put("output", output),
            )
            .toString(),
        JSONObject().put("type", "response.create").toString(),
    )

    /** Decodes one server frame; `null` when it is not a JSON object. */
    fun parseServerMessage(raw: String): List<OpenAiInterpreterEvent>? {
        val message = runCatching { JSONObject(raw) }.getOrElse { return null }
        val events = mutableListOf<OpenAiInterpreterEvent>()
        when (message.optString("type")) {
            "session.created" -> events += OpenAiInterpreterEvent.SessionCreated
            "session.updated" -> events += OpenAiInterpreterEvent.SessionUpdated
            "input_audio_buffer.speech_started" -> events += OpenAiInterpreterEvent.SpeechStarted
            "conversation.item.input_audio_transcription.delta" ->
                message.optString("delta").takeIf { it.isNotBlank() }
                    ?.let { events += OpenAiInterpreterEvent.OriginalDelta(it) }
            "conversation.item.input_audio_transcription.completed" ->
                message.optString("transcript").takeIf { it.isNotBlank() }
                    ?.let { events += OpenAiInterpreterEvent.OriginalDone(it) }
            "response.output_audio_transcript.delta",
            "response.audio_transcript.delta",
            "response.output_text.delta",
            "response.text.delta",
            -> message.optString("delta").takeIf { it.isNotBlank() }
                ?.let { events += OpenAiInterpreterEvent.TranslationDelta(it) }
            "response.output_audio.delta", "response.audio.delta" -> {
                val encoded = message.optString("delta")
                if (encoded.isNotBlank()) {
                    runCatching { Base64.getMimeDecoder().decode(encoded) }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { events += OpenAiInterpreterEvent.Audio(it) }
                }
            }
            "response.done" -> {
                parseUsage(message.optJSONObject("response")?.optJSONObject("usage"))?.let {
                    events += OpenAiInterpreterEvent.Usage(it)
                }
                events += OpenAiInterpreterEvent.ResponseDone
            }
            "response.function_call_arguments.done" -> {
                val name = message.optString("name")
                val callId = message.optString("call_id")
                if (callId.isNotBlank()) {
                    events += OpenAiInterpreterEvent.FunctionCall(
                        name = name,
                        callId = callId,
                        arguments = message.optString("arguments"),
                    )
                }
            }
            "error" -> {
                val error = message.optJSONObject("error")
                events += OpenAiInterpreterEvent.ServerError(
                    message = error?.optString("message").orEmpty().ifBlank { raw.take(300) },
                    param = error?.optString("param")?.takeIf { it.isNotBlank() },
                    code = error?.optString("code")?.takeIf { it.isNotBlank() },
                )
            }
        }
        return events
    }

    /**
     * `response.usage` of one Realtime turn as token counts per kind.
     *
     * GA reports `input_tokens` / `output_tokens` with `input_token_details.audio_tokens`,
     * `.text_tokens` and `.cached_tokens`, and `output_token_details.audio_tokens` /
     * `.text_tokens`. Without the details the whole input is audio (a realtime turn is microphone
     * audio) and the whole output is audio (the model speaks). `null` when nothing was reported.
     */
    fun parseUsage(usage: JSONObject?): UsageTracker.TokenUsage? {
        if (usage == null) return null
        val input = usage.optLong("input_tokens", 0L)
        val output = usage.optLong("output_tokens", 0L)
        if (input <= 0L && output <= 0L) return null

        val inputDetails = usage.optJSONObject("input_token_details")
        val outputDetails = usage.optJSONObject("output_token_details")
        val cached = inputDetails?.optLong("cached_tokens", 0L) ?: 0L
        var textIn = inputDetails?.optLong("text_tokens", 0L) ?: 0L
        val audioOut = outputDetails?.optLong("audio_tokens", 0L) ?: 0L
        val textOut = outputDetails?.optLong("text_tokens", 0L) ?: 0L

        // No split at all: everything came in as microphone audio and was spoken back.
        val inputAudio = if (inputDetails == null) input else inputDetails.optLong("audio_tokens", 0L)
        val outputAudio = if (outputDetails == null) output else audioOut
        val outputText = if (outputDetails == null) 0L else textOut

        return UsageTracker.TokenUsage(
            inputAudioTokens = inputAudio,
            inputTextTokens = maxOf(0L, textIn - cached),
            cachedInputTokens = cached,
            outputAudioTokens = outputAudio,
            outputTextTokens = outputText,
        )
    }
}
