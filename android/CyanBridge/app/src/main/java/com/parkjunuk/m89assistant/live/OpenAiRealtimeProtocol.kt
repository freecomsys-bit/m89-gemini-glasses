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

    /** 24 kHz mono PCM16 model audio from `response.audio.delta`. */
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
 * events. Both the GA session shape (`audio.input.format`, `response.output_audio.delta`) and the
 * older preview shape (`input_audio_format`, `response.audio.delta`) are recognised, so either
 * model selection works.
 */
object OpenAiRealtimeProtocol {
    const val ENDPOINT = "https://api.openai.com/v1/realtime"
    const val INPUT_SAMPLE_RATE_HZ = 24_000
    const val OUTPUT_SAMPLE_RATE_HZ = 24_000

    /** OkHttp only accepts http/https; `newWebSocket` upgrades this URL itself. */
    fun buildConnectRequest(apiKey: String, model: String): Request {
        val url = ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("model", model.trim().ifBlank { "gpt-realtime" })
            .build()
        return Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("OpenAI-Beta", "realtime=v1")
            .build()
    }

    /**
     * [legacy] true builds the preview-era session shape; false builds the GA shape. The session
     * flips this once when the server reports an unknown parameter.
     */
    fun buildSessionUpdate(
        instructions: String,
        voice: String,
        transcribeModel: String,
        legacy: Boolean,
    ): String {
        val session = JSONObject()
        // Only documented fields: an unknown parameter makes the server reject the whole session.
        session.put("instructions", instructions.take(8_000))
        val turnDetection = JSONObject()
            .put("type", "server_vad")
            .put("threshold", 0.5)
            .put("prefix_padding_ms", 300)
            .put("silence_duration_ms", 500)
        if (legacy) {
            session.put("modalities", JSONArray().put("audio").put("text"))
            session.put("voice", voice)
            session.put("input_audio_format", "pcm16")
            session.put("output_audio_format", "pcm16")
            session.put("input_audio_transcription", JSONObject().put("model", transcribeModel))
            session.put("turn_detection", turnDetection)
        } else {
            session.put("type", "realtime")
            session.put("output_modalities", JSONArray().put("audio"))
            session.put(
                "audio",
                JSONObject()
                    .put(
                        "input",
                        JSONObject()
                            .put(
                                "format",
                                JSONObject()
                                    .put("type", "audio/pcm")
                                    .put("rate", INPUT_SAMPLE_RATE_HZ),
                            )
                            .put("transcription", JSONObject().put("model", transcribeModel))
                            .put("turn_detection", turnDetection),
                    )
                    .put(
                        "output",
                        JSONObject()
                            .put(
                                "format",
                                JSONObject()
                                    .put("type", "audio/pcm")
                                    .put("rate", OUTPUT_SAMPLE_RATE_HZ),
                            )
                            .put("voice", voice),
                    ),
            )
        }
        // The language hint lives in the instructions text; neither session shape has its own field.
        return JSONObject().put("type", "session.update").put("session", session).toString()
    }

    fun buildAudioAppend(pcm24k: ByteArray): String = JSONObject()
        .put("type", "input_audio_buffer.append")
        .put("audio", Base64.encodeToString(pcm24k, Base64.NO_WRAP))
        .toString()

    /** One user turn with the glasses photo, mirrored as `input_image` + `input_text`. */
    fun buildImageTurn(image: ByteArray, text: String): String {
        val content = JSONArray()
            .put(
                JSONObject()
                    .put("type", "input_image")
                    .put(
                        "image_url",
                        "data:image/jpeg;base64," + Base64.encodeToString(image, Base64.NO_WRAP),
                    ),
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

    fun buildResponseCreate(): String = JSONObject().put("type", "response.create").toString()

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
            "conversation.item.input_audio_transcription.delta" ->
                message.optString("delta").takeIf { it.isNotBlank() }?.let { events += OpenAiEvent.InputDelta(it) }
            "conversation.item.input_audio_transcription.completed" ->
                message.optString("transcript").takeIf { it.isNotBlank() }?.let { events += OpenAiEvent.InputDone(it) }
            "response.audio_transcript.delta", "response.output_audio_transcript.delta" ->
                message.optString("delta").takeIf { it.isNotBlank() }?.let { events += OpenAiEvent.OutputDelta(it) }
            "response.audio_transcript.done", "response.output_audio_transcript.done" -> {
                val text = message.optString("transcript")
                    .ifBlank { message.optString("text") }
                    .ifBlank { message.optString("delta") }
                if (text.isNotBlank()) events += OpenAiEvent.OutputDone(text)
            }
            "response.audio.delta", "response.output_audio.delta" -> {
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
