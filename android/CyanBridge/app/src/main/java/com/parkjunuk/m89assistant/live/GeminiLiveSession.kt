package com.parkjunuk.m89assistant.live

import android.content.Context
import android.util.Log
import com.parkjunuk.m89assistant.prefs.AppPrefs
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

/**
 * The Live session the M89 비서 runs: straight to Google with the user's own API key.
 *
 * Wire format comes from [GeminiLiveProtocol] (the shape the sixth-patch device build verified).
 * This class owns the socket, the setup fallback, the reconnect and the audio pipeline.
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
        /** The Live API samples realtime video at up to 1 fps with no ordering guarantee. */
        private const val IMAGE_INGEST_WAIT_MS = 1_500L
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
        openSocket()
    }

    override fun stop(reason: String?) {
        active = false
        ready = false
        setupWatchdog?.cancel()
        setupWatchdog = null
        pendingPhoto = null
        pendingText = null
        val current = socket
        socket = null
        runCatching { current?.close(1000, "user stop") }
        runCatching { current?.cancel() }
        audio?.release()
        audio = null
        setState(LiveSession.State.IDLE, reason.orEmpty())
    }

    /**
     * Asks the model about one glasses photo. On the direct endpoint the verified path is a
     * `realtimeInput.video` frame followed by the prompt as a text turn after the ingest wait —
     * Google handles video and text as concurrent streams, so the question is paced behind the
     * frame. Starts the session when it is not running yet.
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
        scope.launch { sendPhotoTurn(jpeg, text) }
    }

    private suspend fun sendPhotoTurn(jpeg: ByteArray, text: String) {
        val queued = socket?.send(
            GeminiLiveProtocol.buildRealtimeBlob("video", GeminiLiveProtocol.IMAGE_MIME_TYPE, jpeg),
        ) == true
        if (queued) delay(IMAGE_INGEST_WAIT_MS)
        socket?.send(GeminiLiveProtocol.buildClientTextTurn(text))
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
            if (!ready && profile == GeminiLiveProtocol.SetupProfile.FULL && httpCode == null) {
                // The handshake itself failed: one retry with the minimal setup.
                retryWithMinimal("연결 실패: ${t.message}")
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
                is LiveServerEvent.Error -> {
                    val detail = event.message.ifBlank { event.raw.take(300) }
                    if (!ready && profile == GeminiLiveProtocol.SetupProfile.FULL) {
                        // A FULL-only field (Live Search grounding, VAD tuning, compression) was
                        // refused: the minimal setup carries what every Live model accepts, so the
                        // session still starts instead of failing on the extra features.
                        retryWithMinimal("setup 거부: $detail")
                    } else {
                        fail(detail)
                    }
                }
                LiveServerEvent.SetupComplete -> onSetupComplete()
                is LiveServerEvent.SessionResumptionUpdate -> Unit
                is LiveServerEvent.GoAway -> Log.i(TAG, "Live goAway timeLeft=${event.timeLeft}")
                is LiveServerEvent.Transcription -> listener.onTranscript(event.input, event.text)
                LiveServerEvent.Interrupted -> audio?.interrupt()
                is LiveServerEvent.ModelAudio -> audio?.play(event.pcm)
                LiveServerEvent.TurnComplete -> Unit
            }
        }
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
        pendingPhoto?.let { (jpeg, text) ->
            pendingPhoto = null
            scope.launch { sendPhotoTurn(jpeg, text) }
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
                if (profile == GeminiLiveProtocol.SetupProfile.FULL) {
                    retryWithMinimal("세션 설정 응답이 ${SETUP_TIMEOUT_MS / 1000}초 안에 오지 않았습니다")
                } else {
                    fail("세션 설정에 실패했습니다: 서버가 setupComplete를 보내지 않았습니다")
                }
            }
        }
    }

    private fun retryWithMinimal(reason: String) {
        Log.w(TAG, "FULL setup rejected ($reason); retrying MINIMAL")
        profile = GeminiLiveProtocol.SetupProfile.MINIMAL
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
