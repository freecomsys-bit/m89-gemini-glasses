package com.parkjunuk.eartranslator.live

import android.content.Context
import android.util.Log
import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.EarPrefs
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
 * The continuous interpreter on Gemini Live.
 *
 * The microphone streams from the moment the app hears `setupComplete` until the user presses 중지.
 * The server's own voice-activity detection decides where one utterance ends, the model answers
 * with Korean speech (and a Korean transcript) for each one, and a strict interpreter instruction
 * makes that answer a translation rather than a reply. A Live socket is finite: `goAway` or a
 * dropped socket opens a new one, with the resumption handle when Google gave us one, and the
 * microphone keeps running across the reconnect so a long conversation is not cut in the middle.
 */
class GeminiInterpreterSession(
    context: Context,
    private val prefs: EarPrefs,
    private val listener: InterpreterSession.Listener,
) : InterpreterSession {
    companion object {
        private const val TAG = "GeminiInterpreter"
        private const val SETUP_TIMEOUT_MS = 20_000L
        private const val MAX_RECONNECTS = 6
        private const val GO_AWAY_PAUSE_MS = 1_500L
    }

    private val appContext: Context = context.applicationContext

    @Volatile
    override var state: InterpreterSession.State = InterpreterSession.State.IDLE
        private set

    @Volatile
    private var ready = false
    private var active = false
    private var profile = GeminiInterpreterProtocol.SetupProfile.FULL
    private var resumeHandle: String? = null
    private var reconnects = 0
    private var muted = false
    private var setupWatchdog: Job? = null

    /**
     * Set when a key or model refused the Search tool: the assistant then starts without it (the
     * 1.0.2 behaviour) instead of not starting at all.
     */
    private var toolsDropped = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var audio: InterpreterAudioIo? = null
    private var socket: WebSocket? = null

    private val model: String get() = prefs.geminiModel
    private val voice: String get() = prefs.geminiVoice
    private val listen get() = prefs.listen
    private val mode get() = prefs.mode
    private val left get() = prefs.leftLanguage
    private val right get() = prefs.rightLanguage

    override fun start() {
        if (active) return
        active = true
        ready = false
        reconnects = 0
        profile = GeminiInterpreterProtocol.SetupProfile.FULL
        resumeHandle = null
        toolsDropped = false
        openSocket()
    }

    override fun stop(reason: String?) {
        active = false
        ready = false
        setupWatchdog?.cancel()
        setupWatchdog = null
        val current = socket
        socket = null
        runCatching { current?.close(1000, "user stop") }
        runCatching { current?.cancel() }
        audio?.release()
        audio = null
        setState(InterpreterSession.State.IDLE, reason.orEmpty())
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        audio?.muted = muted
    }

    override fun sendText(text: String) {
        if (!ready || text.isBlank()) return
        socket?.send(GeminiInterpreterProtocol.buildText(text))
    }

    // ── socket ───────────────────────────────────────────────────────────────

    private fun openSocket() {
        val key = prefs.geminiKey.trim()
        if (key.isBlank()) {
            fail("Gemini API 키가 없습니다. 설정에서 키를 입력해 주세요.")
            return
        }
        setState(InterpreterSession.State.CONNECTING, "Gemini Live 연결 중")
        val request: Request = runCatching { GeminiInterpreterProtocol.buildConnectRequest(key) }
            .getOrElse { error ->
                fail("연결 요청을 만들지 못했습니다: ${error.message ?: error::class.java.simpleName}")
                return
            }
        socket = http.newWebSocket(request, socketListener)
        startSetupWatchdog()
    }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (socket !== webSocket || !active) {
                runCatching { webSocket.close(1000, "stale") }
                return
            }
            Log.i(TAG, "socket open; setup profile=$profile model=$model listen=$listen mode=$mode")
            sendSetup(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (socket === webSocket) handleFrame(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            if (socket === webSocket) handleFrame(bytes.utf8())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(1000, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (socket !== webSocket) return
            socket = null
            if (active) reconnectOrFail("소켓이 닫혔습니다 (code=$code${if (reason.isBlank()) "" else ", $reason"})")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (socket !== webSocket) return
            socket = null
            val httpCode = response?.code
            val body = response?.body?.let { runCatching { it.string() }.getOrNull() }
            Log.w(TAG, "socket failure: ${t.message} http=$httpCode body=${body?.take(300)}")
            val detail = buildString {
                append(t.message ?: "연결 오류")
                if (httpCode != null) append(" (HTTP ").append(httpCode).append(')')
                if (!body.isNullOrBlank()) append(": ").append(body.take(200))
            }
            if (!ready && httpCode == null && profile != GeminiInterpreterProtocol.SetupProfile.MINIMAL) {
                // The handshake itself failed: one retry lower in the setup ladder.
                lowerProfile("연결 실패: $detail")
                return
            }
            if (!active) return
            if (!ready && httpCode != null) fail(detail) else reconnectOrFail(detail)
        }
    }

    private fun handleFrame(raw: String) {
        val events = GeminiInterpreterProtocol.parseServerMessage(raw) ?: run {
            Log.d(TAG, "non-JSON frame (${raw.length} chars)")
            return
        }
        for (event in events) {
            when (event) {
                is InterpreterEvent.Error -> onServerError(event)
                InterpreterEvent.SetupComplete -> onSetupComplete()
                is InterpreterEvent.Resumption -> resumeHandle = event.handle
                is InterpreterEvent.GoAway -> {
                    // Google is closing this socket soon. Open the next one now so the conversation
                    // continues instead of waiting for the close.
                    Log.i(TAG, "goAway timeLeft=${event.timeLeft}")
                    if (active) reconnectOrFail("세션이 곧 갱신됩니다", pauseMs = GO_AWAY_PAUSE_MS)
                }
                is InterpreterEvent.OriginalDelta -> {
                    audio?.noteOriginalDelta(event.text)
                    listener.onOriginalDelta(event.text)
                }
                is InterpreterEvent.TranslationDelta -> {
                    audio?.noteTranslationDelta(event.text)
                    listener.onTranslationDelta(event.text)
                }
                InterpreterEvent.Interrupted -> audio?.interrupt()
                is InterpreterEvent.Audio -> audio?.play(event.pcm)
                InterpreterEvent.TurnComplete -> {
                    // 1.0.4: in the dual-ear mode this releases the line still waiting for its ear.
                    audio?.finishUtterance()
                    listener.onTurnFinished()
                }
            }
        }
    }

    private fun onServerError(event: InterpreterEvent.Error) {
        val detail = event.message.ifBlank { event.raw.take(300) }
        if (!ready) {
            if (mode == AssistantMode.ASSISTANT && !toolsDropped) {
                retryWithoutTools("setup 거부: $detail")
            } else if (profile == GeminiInterpreterProtocol.SetupProfile.FULL) {
                lowerProfile("setup 거부: $detail")
            } else {
                fail(detail)
            }
            return
        }
        // A model that refuses one field mid-session must not close the interpreter: report it and
        // keep listening.
        listener.onError(detail)
    }

    private fun onSetupComplete() {
        if (state == InterpreterSession.State.LISTENING) return
        ready = true
        reconnects = 0
        setupWatchdog?.cancel()
        setupWatchdog = null
        Log.i(TAG, "setupComplete model=$model profile=$profile")
        val current = audio
        if (current == null) {
            audio = InterpreterAudioIo(
                context = appContext,
                onChunk = { chunk -> sendMic(chunk) },
                onError = { detail -> listener.onError(detail) },
                dualEar = dualEarRouter(),
            ).also {
                it.muted = muted
                it.startCapture()
            }
        } else {
            current.muted = muted
            current.startCapture()
        }
        setState(InterpreterSession.State.LISTENING, "듣고 있어요")
    }

    /** 👥 동시대화통역 gets a stereo router; the other two modes play into both ears as before. */
    private fun dualEarRouter(): DualEarRouter? =
        if (mode == AssistantMode.DUAL_EAR) DualEarRouter(left, right) else null

    private fun sendMic(chunk: ByteArray) {
        if (!ready || muted) return
        socket?.send(GeminiInterpreterProtocol.buildAudio(chunk))
    }

    private fun sendSetup(webSocket: WebSocket) {
        webSocket.send(
            GeminiInterpreterProtocol.buildSetup(
                model = model,
                listen = listen,
                voice = voice,
                profile = profile,
                resumeHandle = resumeHandle,
                mode = mode,
                searchTools = !toolsDropped,
                left = left,
                right = right,
            ),
        )
    }

    private fun startSetupWatchdog() {
        setupWatchdog?.cancel()
        setupWatchdog = scope.launch {
            delay(SETUP_TIMEOUT_MS)
            if (!ready && active) {
                if (mode == AssistantMode.ASSISTANT && !toolsDropped) {
                    retryWithoutTools("세션 설정 응답이 ${SETUP_TIMEOUT_MS / 1000}초 안에 오지 않았습니다")
                } else if (profile == GeminiInterpreterProtocol.SetupProfile.FULL) {
                    lowerProfile("세션 설정 응답이 ${SETUP_TIMEOUT_MS / 1000}초 안에 오지 않았습니다")
                } else {
                    fail("세션 설정에 실패했습니다: 서버가 setupComplete를 보내지 않았습니다")
                }
            }
        }
    }

    /**
     * A refused Search tool must not cost the user the assistant: the same setup is sent again
     * without tools, which is exactly the 1.0.2 session that already worked with this key.
     */
    private fun retryWithoutTools(reason: String) {
        Log.w(TAG, "assistant setup rejected ($reason); retrying without the search tool")
        toolsDropped = true
        setupWatchdog?.cancel()
        setupWatchdog = null
        val current = socket
        socket = null
        runCatching { current?.cancel() }
        if (!active) return
        scope.launch {
            delay(400)
            if (active) openSocket()
        }
    }

    /** FULL → MINIMAL: the next setup keeps the transcriptions and drops the tuning fields. */
    private fun lowerProfile(reason: String) {
        Log.w(TAG, "setup profile $profile rejected ($reason); retrying MINIMAL")
        profile = GeminiInterpreterProtocol.SetupProfile.MINIMAL
        setupWatchdog?.cancel()
        setupWatchdog = null
        val current = socket
        socket = null
        runCatching { current?.cancel() }
        if (!active) return
        scope.launch {
            delay(400)
            if (active) openSocket()
        }
    }

    private fun reconnectOrFail(reason: String, pauseMs: Long = 0L) {
        ready = false
        val current = socket
        socket = null
        runCatching { current?.cancel() }
        if (!active) return
        if (reconnects >= MAX_RECONNECTS) {
            fail(reason)
            return
        }
        reconnects++
        setState(InterpreterSession.State.CONNECTING, "다시 연결 중 (${reconnects}/$MAX_RECONNECTS)")
        scope.launch {
            delay(if (pauseMs > 0) pauseMs else 800L + reconnects * 400L)
            if (active) openSocket()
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
        setState(InterpreterSession.State.ERROR, message)
        listener.onError(message)
    }

    private fun setState(next: InterpreterSession.State, detail: String) {
        state = next
        listener.onState(next, detail)
    }
}
