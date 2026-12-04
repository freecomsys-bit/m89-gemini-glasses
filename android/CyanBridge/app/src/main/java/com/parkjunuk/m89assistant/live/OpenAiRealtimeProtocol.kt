package com.parkjunuk.m89assistant.live

import android.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** One decoded OpenAI Realtime server event the session reacts to. */
sealed interface OpenAiEvent {
    data object SessionCreated : OpenAiEvent

    data object SessionUpdated : OpenAiEvent

    data object SpeechStarted : OpenAiEvent

    /** The user's turn ended and the server committed their audio (`speech_stopped`). */
    data object SpeechStopped : OpenAiEvent

    /** The server started a response (`response.created`). */
    data object ResponseCreated : OpenAiEvent

    /** 24 kHz mono PCM16 model audio from `response.output_audio.delta`. */
    class Audio(val pcm: ByteArray) : OpenAiEvent

    data class InputDelta(val text: String) : OpenAiEvent

    data class InputDone(val text: String) : OpenAiEvent

    data class OutputDelta(val text: String) : OpenAiEvent

    data class OutputDone(val text: String) : OpenAiEvent

    data class ServerError(val message: String, val param: String?, val code: String?) : OpenAiEvent

    data object ResponseDone : OpenAiEvent
}

/**
 * The OpenAI Realtime WebSocket codec: the connect request, every outgoing frame and the incoming
 * events, written to the GA (generally available) interface at `/v1/realtime`.
 *
 * The Beta interface (`OpenAI-Beta: realtime=v1` on the same URL) was retired; sending that header
 * is what produced "The Realtime Beta API is no longer supported. Please use /v1/realtime for the
 * GA API." So the request carries no Beta header, and the session object always uses the GA shape
 * (`session.type`, `audio.input` / `audio.output`, `output_modalities`).
 *
 * Incoming names are read in both the GA spelling (`response.output_audio.delta`,
 * `response.output_audio_transcript.delta`) and the older preview spelling, so a server that
 * still emits either one never goes silent.
 */
object OpenAiRealtimeProtocol {
    const val ENDPOINT = "https://api.openai.com/v1/realtime"
    const val DEFAULT_MODEL = "gpt-realtime"
    const val INPUT_SAMPLE_RATE_HZ = 24_000
    const val OUTPUT_SAMPLE_RATE_HZ = 24_000
    const val DEFAULT_TRANSCRIBE_MODEL = "gpt-4o-mini-transcribe"

    /** GA picker list shown in the settings. */
    val MODELS = listOf("gpt-realtime", "gpt-realtime-2.1", "gpt-realtime-mini", "gpt-realtime-2.1-mini")

    /**
     * Tried in order when the account cannot open the model it asked for (`model_not_found`,
     * no access). The chosen model always comes first; this is only the tail of that chain.
     */
    val MODEL_FALLBACKS = listOf("gpt-realtime", "gpt-realtime-mini")

    /** Voices the GA Realtime API accepts. */
    val VOICES = listOf("alloy", "ash", "ballad", "coral", "echo", "sage", "shimmer", "verse", "marin", "cedar")

    /**
     * Beta-era preview names cannot be opened on the GA interface, and keeping one in the saved
     * settings would fail every start. They are mapped to their GA replacement instead.
     */
    fun normalizeModel(model: String): String {
        val trimmed = model.trim()
        if (trimmed.isBlank()) return DEFAULT_MODEL
        val lower = trimmed.lowercase()
        if (lower.startsWith("gpt-4o-realtime") || lower.startsWith("gpt-4o-mini-realtime")) {
            return DEFAULT_MODEL
        }
        return trimmed
    }

    /** The model to try first, then the fallbacks, without duplicates. */
    fun modelChain(model: String): List<String> =
        (listOf(normalizeModel(model)) + MODEL_FALLBACKS).distinct()

    fun normalizeVoice(voice: String): String {
        val trimmed = voice.trim().lowercase()
        return if (trimmed in VOICES) trimmed else "alloy"
    }

    /** OkHttp only accepts http/https; `newWebSocket` upgrades this URL itself. */
    fun buildConnectRequest(apiKey: String, model: String): Request {
        val url = ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("model", normalizeModel(model))
            .build()
        return Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            // Deliberately no `OpenAI-Beta: realtime=v1`: that header selects the retired Beta API.
            .build()
    }

    /** How much of the session configuration a `session.update` carries. */
    enum class SessionShape {
        /** Everything the app wants: noise-free VAD tuning and Korean-capable transcription. */
        FULL,

        /**
         * Only the fields the session cannot work without. Sent once when the server rejects a
         * field of [FULL] as an unknown/unsupported parameter.
         */
        MINIMAL,
    }

    /**
     * Builds the GA `session.update`. `session.type` must be `realtime`, output audio lives under
     * `session.audio.output` and the modalities field is `output_modalities`; the preview-era flat
     * fields (`modalities`, `voice`, `input_audio_format`) are not sent at all.
     */
    fun buildSessionUpdate(
        instructions: String,
        voice: String,
        transcribeModel: String,
        shape: SessionShape = SessionShape.FULL,
    ): String {
        val audioInput = JSONObject().put("format", pcmFormat(INPUT_SAMPLE_RATE_HZ))
        when (shape) {
            SessionShape.FULL -> {
                audioInput.put(
                    "transcription",
                    JSONObject().put(
                        "model",
                        transcribeModel.trim().ifBlank { DEFAULT_TRANSCRIBE_MODEL },
                    ),
                )
                audioInput.put("turn_detection", serverVad())
            }
            // The minimal shape still keeps `create_response = false`: answering is the app's job
            // (see [serverVad]), so a fallback session must not start answering on its own.
            SessionShape.MINIMAL -> audioInput.put(
                "turn_detection",
                JSONObject().put("type", "server_vad").put("create_response", false),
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
            .put("instructions", instructions.take(8_000))
            .put("output_modalities", JSONArray().put("audio"))
            .put("audio", audio)
        return JSONObject().put("type", "session.update").put("session", session).toString()
    }

    private fun pcmFormat(rate: Int): JSONObject = JSONObject()
        .put("type", "audio/pcm")
        .put("rate", rate)

    /**
     * Server VAD finds where the user's turn ends, but it does not answer on its own.
     *
     * `create_response = true` made the server answer 500 ms after the user stopped talking — long
     * before the glasses photo (about 4.2 s from the moment they started) was in the conversation.
     * The model then answered a question about what the user was looking at without ever seeing
     * it and said no photo was sent. The session now creates the response itself when
     * `input_audio_buffer.speech_stopped` arrives, after the photo is in.
     */
    private fun serverVad(): JSONObject = JSONObject()
        .put("type", "server_vad")
        .put("threshold", 0.5)
        .put("prefix_padding_ms", 300)
        // A little more than 500 ms: a Korean sentence that trails off keeps its last syllable.
        .put("silence_duration_ms", 700)
        .put("create_response", false)
        .put("interrupt_response", true)

    /** `input_audio_buffer.append` at the session's 24 kHz PCM16 input format. */
    fun buildAudioAppend(pcm24k: ByteArray): String = JSONObject()
        .put("type", "input_audio_buffer.append")
        .put("audio", Base64.encodeToString(pcm24k, Base64.NO_WRAP))
        .toString()

    /**
     * One user turn with the glasses photo, mirrored as `input_image` + `input_text`.
     *
     * Confirmed against the GA reference: a user message content part is `input_image` with
     * `image_url` as a `data:` URI (PNG or JPEG) and an optional `detail` of `auto`/`low`/`high`,
     * which defaults to `auto` (= high). `gpt-realtime`, `gpt-realtime-2` and `gpt-realtime-mini`
     * all list images as an input modality on `/v1/realtime`, so this shape is what the server
     * expects.
     */
    fun buildImageTurn(image: ByteArray, text: String): String {
        val content = JSONArray()
            .put(
                JSONObject()
                    .put("type", "input_image")
                    .put(
                        "image_url",
                        "data:image/jpeg;base64," + Base64.encodeToString(image, Base64.NO_WRAP),
                    )
                    .put("detail", "high"),
            )
            .put(JSONObject().put("type", "input_text").put("text", text.take(2_000)))
        return itemCreate(content)
    }

    fun buildTextTurn(text: String): String = itemCreate(
        JSONArray().put(JSONObject().put("type", "input_text").put("text", text.take(2_000))),
    )

    private fun itemCreate(content: JSONArray): String {
        val item = JSONObject()
            .put("type", "message")
            .put("role", "user")
            .put("content", content)
        return JSONObject()
            .put("type", "conversation.item.create")
            .put("item", item)
            .toString()
    }

    fun buildResponseCreate(): String = JSONObject()
        .put("type", "response.create")
        .put("response", JSONObject().put("output_modalities", JSONArray().put("audio")))
        .toString()

    fun buildResponseCancel(): String = JSONObject().put("type", "response.cancel").toString()

    /** Decodes one server frame; `null` when it is not a JSON object. */
    fun parseServerMessage(raw: String): List<OpenAiEvent>? {
        val message = runCatching { JSONObject(raw) }.getOrElse { return null }
        val type = message.optString("type")
        val events = mutableListOf<OpenAiEvent>()
        when (type) {
            "session.created" -> events += OpenAiEvent.SessionCreated
            "session.updated" -> events += OpenAiEvent.SessionUpdated
            "input_audio_buffer.speech_started" -> events += OpenAiEvent.SpeechStarted
            "input_audio_buffer.speech_stopped" -> events += OpenAiEvent.SpeechStopped
            "response.created" -> events += OpenAiEvent.ResponseCreated
            "conversation.item.input_audio_transcription.delta" ->
                message.optString("delta").takeIf { it.isNotBlank() }?.let { events += OpenAiEvent.InputDelta(it) }
            "conversation.item.input_audio_transcription.completed" ->
                message.optString("transcript").takeIf { it.isNotBlank() }?.let { events += OpenAiEvent.InputDone(it) }
            "conversation.item.input_audio_transcription.failed" -> {
                val error = message.optJSONObject("error")
                events += OpenAiEvent.ServerError(
                    message = "음성 받아쓰기에 실패했습니다: " +
                        (error?.optString("message").orEmpty().ifBlank { raw.take(300) }),
                    param = error?.optString("param")?.takeIf { it.isNotBlank() },
                    code = error?.optString("code")?.takeIf { it.isNotBlank() },
                )
            }
            // GA spelling first, the preview spelling kept as a fallback.
            "response.output_audio_transcript.delta",
            "response.audio_transcript.delta",
            "response.output_text.delta",
            "response.text.delta",
            -> message.optString("delta").takeIf { it.isNotBlank() }?.let { events += OpenAiEvent.OutputDelta(it) }
            "response.output_audio_transcript.done",
            "response.audio_transcript.done",
            "response.output_text.done",
            "response.text.done",
            -> {
                val text = message.optString("transcript")
                    .ifBlank { message.optString("text") }
                    .ifBlank { message.optString("delta") }
                if (text.isNotBlank()) events += OpenAiEvent.OutputDone(text)
            }
            "response.output_audio.delta", "response.audio.delta" -> {
                val encoded = message.optString("delta")
                if (encoded.isNotBlank()) {
                    runCatching { Base64.decode(encoded, Base64.DEFAULT) }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { events += OpenAiEvent.Audio(it) }
                }
            }
            "response.done" -> events += OpenAiEvent.ResponseDone
            "error" -> {
                val error = message.optJSONObject("error")
                events += OpenAiEvent.ServerError(
                    message = error?.optString("message").orEmpty().ifBlank { raw.take(300) },
                    param = error?.optString("param")?.takeIf { it.isNotBlank() },
                    code = error?.optString("code")?.takeIf { it.isNotBlank() },
                )
            }
        }
        return events
    }
}
