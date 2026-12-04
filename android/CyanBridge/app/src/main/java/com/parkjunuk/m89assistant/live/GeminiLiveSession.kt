package com.parkjunuk.m89assistant.live

import android.content.Context
import android.util.Log
import com.parkjunuk.m89assistant.prefs.AppPrefs
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * The Live session the M89 비서 runs: straight to Google with the user's own API key.
 *
 * Wire format comes from [GeminiLiveProtocol]. This class owns the socket, the setup ladder, the
 * reconnect, the audio pipeline and the camera tool: when the model calls `take_photo` the session
 * asks [LiveController] for one glasses photo through [LiveSession.Listener.onPhotoRequested],
 * answers the call with the JPEG attached to the function response, and the model speaks from
 * that picture. Ordinary talk never takes a photo, so there is no shutter sound in a normal
 * conversation.
 */
class GeminiLiveSession(
    context: Context,
    private val prefs: AppPrefs,
    private val listener: LiveSession.Listener,
) : LiveSession {
    companion object {
        private const val TAG = "GeminiLiveSession"
        private const val SETUP_TIMEOUT_MS = 20_000L
        private const val MAX_RECONNECTS = 1

        /** How long the video-frame path waits before it reports the photo to a refusing model. */
        private const val IMAGE_FRAME_INGEST_WAIT_MS = 1_200L
    }

    private val appContext: Context = context.applicationContext

    @Volatile
    override var state: LiveSession.State = LiveSession.State.IDLE
        private set

    @Volatile
    private var ready = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var audio: LiveAudioIo? = null
    private var socket: WebSocket? = null
    private var active = false
    private var profile = GeminiLiveProtocol.SetupProfile.FULL
    private var reconnects = 0
    private var setupWatchdog: Job? = null
    /** Latest photo and text queued before `setupComplete`; the new session sends them first. */
    private var pendingPhoto: Pair<ByteArray, String>? = null
    private var pendingText: String? = null
    /** A photo handed over as context (primed), waiting for a session that is not ready yet. */
    private var pendingPrime: Pair<ByteArray, String>? = null
    /** Tool calls already being handled, so a repeated call is not photographed twice. */
    private val toolCallsInFlight: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    /** Calls the server withdrew (the user interrupted); they must not be answered. */
    private val cancelledToolCalls: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    /** The call whose response is being sent, for the one degradation retry on a tool error. */
    @Volatile
    private var lastToolCallId: String? = null
    /**
     * True while the model accepts the JPEG inside `functionResponse.parts[].inlineData`. If the
     * server refuses it, the photo goes as a `realtimeInput.video` frame before a plain response.
     */
    @Volatile
    private var toolImageInResponse = true

    private val language: String get() = runCatching { prefs.language }.getOrDefault("ko-KR")
    private val voice: String get() = runCatching { prefs.voice }.getOrDefault("Kore")
    private val model: String get() = "models/" + prefs.model.removePrefix("models/")
    private val systemPrompt: String get() = prefs.systemPrompt()

    override fun start() {
        if (active) return
        active = true
        ready = false
        reconnects = 0
        profile = GeminiLiveProtocol.SetupProfile.FULL
        toolCallsInFlight.clear()
        cancelledToolCalls.clear()
        openSocket()
    }

    override fun stop(reason: String?) {
        active = false
        ready = false
        setupWatchdog?.cancel()
        setupWatchdog = null
        pendingPhoto = null
        pendingText = null
        pendingPrime = null
        toolCallsInFlight.clear()
        cancelledToolCalls.clear()
        val current = socket
        socket = null
        runCatching { current?.close(1000, "user stop") }
        runCatching { current?.cancel() }
        audio?.release()
        audio = null
        setState(LiveSession.State.IDLE, reason.orEmpty())
    }

    /**
     * Asks the model about one glasses photo, as one ordered user turn: the picture and then the
     * question in the same `clientContent` frame. Starts the session when it is not running yet.
     */
    override fun askAboutPhoto(jpeg: ByteArray, question: String) {
        val text = question.ifBlank { "지금 이 사진에 대해 알려 줘." }
        if (!active) {
            pendingPhoto = jpeg to text
            start()
            return
        }
        if (!ready) {
            pendingPhoto = jpeg to text
            return
        }
        socket?.send(
            GeminiLiveProtocol.buildClientImageTurn(
                GeminiLiveProtocol.IMAGE_MIME_TYPE,
                jpeg,
                text,
            ),
        )
    }

    /**
     * Adds a photo as context without asking for an answer (`turnComplete = false`), so a session
     * that opens right after 📸 knows that picture when the user first asks about it.
     */
    override fun primePhoto(jpeg: ByteArray, note: String) {
        val text = note.ifBlank { "사용자가 방금 안경으로 찍은 사진이다." }
        if (!active || !ready) {
            pendingPrime = jpeg to text
            return
        }
        socket?.send(
            GeminiLiveProtocol.buildClientImageContext(
                GeminiLiveProtocol.IMAGE_MIME_TYPE,
                jpeg,
                text,
            ),
        )
    }

    /** A completed text turn, used for mode changes and typed questions. */
    override fun sendText(text: String) {
        val trimmed = text.trim()
        if (trimmed.isBlank()) return
        if (!active) {
            start()
            pendingText = trimmed
            return
        }
        if (!ready) {
            pendingText = trimmed
            return
        }
        socket?.send(GeminiLiveProtocol.buildClientTextTurn(trimmed))
    }

    override fun interruptPlayback() {
        audio?.interrupt()
    }

    // ── camera tool ──────────────────────────────────────────────────────────

    /**
     * The model asked for a glance: capture one glasses photo and answer the call with it.
     *
     * The photo is taken through the screen's own capture path, so the "최근 안경 사진" preview and
     * the "촬영 중" indicator update exactly as they do for the 📸 button.
     */
    private fun onToolCall(event: LiveServerEvent.ToolCall) {
        for (call in event.calls) {
            if (call.name != GeminiLiveProtocol.TAKE_PHOTO) {
                socket?.send(
                    GeminiLiveProtocol.buildToolResponse(
                        call.id,
                        call.name,
                        JSONObject().put("error", "지원하지 않는 도구다: ${call.name}"),
                    ),
                )
                continue
            }
            if (!toolCallsInFlight.add(call.id)) continue
            lastToolCallId = call.id
            listener.onPhotoRequested { jpeg -> answerPhotoCall(call, jpeg) }
        }
    }

    private fun answerPhotoCall(call: LiveFunctionCall, jpeg: ByteArray?) {
        if (cancelledToolCalls.contains(call.id)) {
            toolCallsInFlight.remove(call.id)
            return
        }
        if (jpeg == null) {
            toolCallsInFlight.remove(call.id)
            socket?.send(
                GeminiLiveProtocol.buildToolResponse(
                    call.id,
                    call.name,
                    JSONObject()
                        .put("status", "error")
                        .put(
                            "message",
                            "안경 사진을 찍지 못했다. 사진 없이 아는 만큼만 짧게 답하고, " +
                                "다시 보려면 📸 버튼을 눌러 달라고 안내한다.",
                        ),
                ),
            )
            return
        }
        if (!toolImageInResponse) {
            // This model refused the inline image in a function response: give it the frame on the
            // video stream, then the plain result once it has had a moment to take it in.
            socket?.send(
                GeminiLiveProtocol.buildRealtimeBlob(
                    "video",
                    GeminiLiveProtocol.IMAGE_MIME_TYPE,
                    jpeg,
                ),
            )
            scope.launch {
                delay(IMAGE_FRAME_INGEST_WAIT_MS)
                sendPhotoToolResult(call, jpeg, includeImage = false)
            }
            return
        }
        sendPhotoToolResult(call, jpeg, includeImage = true)
    }

    private fun sendPhotoToolResult(call: LiveFunctionCall, jpeg: ByteArray, includeImage: Boolean) {
        val payload = JSONObject()
            .put("status", "ok")
            .put(
                "note",
                "방금 안경 카메라로 찍은 사진 한 장이다. 이 사진에 실제로 보이는 것만 근거로, " +
                    "사용자가 물은 것부터 짧게 답한다.",
            )
        socket?.send(
            GeminiLiveProtocol.buildToolResponse(
                call.id,
                call.name,
                payload,
                image = if (includeImage) jpeg else null,
            ),
        )
    }

    // ── socket ───────────────────────────────────────────────────────────────

    private fun openSocket() {
        val key = prefs.apiKey.trim()
        if (key.isBlank()) {
            fail("Gemini API 키가 없습니다. 설정에서 키를 입력해 주세요.")
            return
        }
        setState(LiveSession.State.CONNECTING, "Gemini Live 연결 중")
        // Building the request used to throw here (a `wss://` URL OkHttp rejects) on whatever thread
        // started the session, which took the whole app down. A bad request is a session error now.
        val request: Request = runCatching { GeminiLiveProtocol.buildConnectRequest(key) }
            .getOrElse { error ->
                fail("연결 요청을 만들지 못했습니다: ${error.message ?: error::class.java.simpleName}")
                return
            }
        socket = http.newWebSocket(request, socketListener)
        startSetupWatchdog()
    }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!active) {
                runCatching { webSocket.close(1000, "idle") }
                return
            }
            Log.i(TAG, "Live socket open; sending setup profile=$profile")
            webSocket.send(
                GeminiLiveProtocol.buildSetup(
                    model = model,
                    language = language,
                    voice = voice,
                    systemPrompt = systemPrompt,
                    profile = profile,
                ),
            )
        }

        override fun onMessage(webSocket: WebSocket, text: String) = handleFrame(text)

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = handleFrame(bytes.utf8())

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(1000, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (socket === webSocket) socket = null
            if (active) handleDisconnect("소켓이 닫혔습니다 (code=$code${if (reason.isBlank()) "" else ", $reason"})")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (socket === webSocket) socket = null
            val httpCode = response?.code
            val body = response?.body?.let { runCatching { it.string() }.getOrNull() }
            Log.w(TAG, "Live socket failure: ${t.message} http=$httpCode body=${body?.take(300)}")
            if (!ready && httpCode == null && profile != GeminiLiveProtocol.SetupProfile.BARE) {
                // The handshake itself failed: one retry lower in the setup ladder.
                retryLowerProfile("연결 실패: ${t.message}")
                return
            }
            if (active) {
                val detail = buildString {
                    append(t.message ?: "연결 오류")
                    if (httpCode != null) append(" (HTTP ").append(httpCode).append(')')
                    if (!body.isNullOrBlank()) append(": ").append(body.take(200))
                }
                fail(detail)
            }
        }
    }

    private fun handleFrame(raw: String) {
        val events = GeminiLiveProtocol.parseServerMessage(raw) ?: run {
            Log.d(TAG, "non-JSON Live frame (${raw.length} chars)")
            return
        }
        for (event in events) {
            when (event) {
                is LiveServerEvent.Error -> onServerError(event)
                LiveServerEvent.SetupComplete -> onSetupComplete()
                is LiveServerEvent.SessionResumptionUpdate -> Unit
                is LiveServerEvent.GoAway -> Log.i(TAG, "Live goAway timeLeft=${event.timeLeft}")
                is LiveServerEvent.Transcription -> listener.onTranscript(event.input, event.text)
                LiveServerEvent.Interrupted -> audio?.interrupt()
                is LiveServerEvent.ModelAudio -> audio?.play(event.pcm)
                LiveServerEvent.TurnComplete -> Unit
                is LiveServerEvent.ToolCall -> onToolCall(event)
                is LiveServerEvent.ToolCallCancellation -> {
                    event.ids.forEach { id ->
                        cancelledToolCalls += id
                        toolCallsInFlight += id
                    }
                    Log.i(TAG, "tool calls cancelled: ${event.ids.joinToString()}")
                }
            }
        }
    }

    private fun onServerError(event: LiveServerEvent.Error) {
        val detail = event.message.ifBlank { event.raw.take(300) }
        if (!ready) {
            // A FULL-only field (Live Search grounding, VAD tuning, compression) was refused: the
            // next profile keeps the camera tool and drops what the model cannot take.
            if (profile == GeminiLiveProtocol.SetupProfile.BARE) {
                fail(detail)
            } else {
                retryLowerProfile("setup 거부: $detail")
            }
            return
        }
        val lower = detail.lowercase()
        val toolProblem = listOf("function", "tool", "parts", "inline").any { lower.contains(it) }
        if (toolProblem && toolImageInResponse) {
            // The model took the function call but not the inline JPEG. Keep the session: report
            // the failure for this call, and send the next photo as a video frame instead.
            Log.w(TAG, "inline image in a function response was refused ($detail); switching to frames")
            toolImageInResponse = false
            val callId = lastToolCallId
            if (!callId.isNullOrBlank()) {
                socket?.send(
                    GeminiLiveProtocol.buildToolResponse(
                        callId,
                        GeminiLiveProtocol.TAKE_PHOTO,
                        JSONObject()
                            .put("status", "error")
                            .put("message", "사진을 전달하지 못했다. 사진 없이 짧게 답한다."),
                    ),
                )
            }
            listener.onError("안경 사진을 모델에 전달하는 방식을 바꿉니다: $detail")
            return
        }
        fail(detail)
    }

    private fun onSetupComplete() {
        if (state == LiveSession.State.READY) return
        ready = true
        setupWatchdog?.cancel()
        setupWatchdog = null
        Log.i(TAG, "Live setupComplete model=${prefs.model} profile=$profile")
        audio = LiveAudioIo(
            context = appContext,
            onMicChunk = { chunk -> sendMic(chunk) },
            onSpeechStart = { listener.onSpeechStart() },
            onSpeechEnd = { },
            onError = { detail -> listener.onError(detail) },
        ).also { it.startCapture() }
        setState(LiveSession.State.READY, "듣고 있어요")
        listener.onSetupComplete()
        pendingPrime?.let { (jpeg, note) ->
            pendingPrime = null
            socket?.send(
                GeminiLiveProtocol.buildClientImageContext(
                    GeminiLiveProtocol.IMAGE_MIME_TYPE,
                    jpeg,
                    note,
                ),
            )
        }
        pendingPhoto?.let { (jpeg, text) ->
            pendingPhoto = null
            socket?.send(
                GeminiLiveProtocol.buildClientImageTurn(
                    GeminiLiveProtocol.IMAGE_MIME_TYPE,
                    jpeg,
                    text,
                ),
            )
        }
        pendingText?.let { text ->
            pendingText = null
            socket?.send(GeminiLiveProtocol.buildClientTextTurn(text))
        }
    }

    private fun sendMic(chunk: ByteArray) {
        if (!ready) return
        socket?.send(
            GeminiLiveProtocol.buildRealtimeBlob(
                "audio",
                GeminiLiveProtocol.INPUT_AUDIO_MIME_TYPE,
                chunk,
            ),
        )
    }

    private fun startSetupWatchdog() {
        setupWatchdog?.cancel()
        setupWatchdog = scope.launch {
            delay(SETUP_TIMEOUT_MS)
            if (!ready && active) {
                if (profile == GeminiLiveProtocol.SetupProfile.BARE) {
                    fail("세션 설정에 실패했습니다: 서버가 setupComplete를 보내지 않았습니다")
                } else {
                    retryLowerProfile("세션 설정 응답이 ${SETUP_TIMEOUT_MS / 1000}초 안에 오지 않았습니다")
                }
            }
        }
    }

    /** FULL → MINIMAL → BARE: each step keeps as much as the server accepted so far. */
    private fun retryLowerProfile(reason: String) {
        val next = when (profile) {
            GeminiLiveProtocol.SetupProfile.FULL -> GeminiLiveProtocol.SetupProfile.MINIMAL
            GeminiLiveProtocol.SetupProfile.MINIMAL -> GeminiLiveProtocol.SetupProfile.BARE
            GeminiLiveProtocol.SetupProfile.BARE -> GeminiLiveProtocol.SetupProfile.BARE
        }
        Log.w(TAG, "setup profile $profile rejected ($reason); retrying $next")
        profile = next
        setupWatchdog?.cancel()
        setupWatchdog = null
        val current = socket
        socket = null
        runCatching { current?.cancel() }
        if (!active) return
        scope.launch {
            delay(300)
            if (!active) return@launch
            openSocket()
        }
    }

    private fun handleDisconnect(reason: String) {
        ready = false
        audio?.release()
        audio = null
        if (reconnects < MAX_RECONNECTS) {
            reconnects++
            setState(LiveSession.State.CONNECTING, "다시 연결 중")
            scope.launch {
                delay(800)
                if (active) openSocket()
            }
        } else {
            fail(reason)
        }
    }

    private fun fail(message: String) {
        active = false
        ready = false
        setupWatchdog?.cancel()
        setupWatchdog = null
        val current = socket
        socket = null
        runCatching { current?.cancel() }
        audio?.release()
        audio = null
        setState(LiveSession.State.ERROR, message)
        listener.onError(message)
    }

    private fun setState(next: LiveSession.State, detail: String) {
        state = next
        listener.onState(next, detail)
    }
}
