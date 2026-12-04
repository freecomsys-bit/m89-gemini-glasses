package com.parkjunuk.eartranslator.live

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.parkjunuk.eartranslator.prefs.AiEngine
import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.EarPrefs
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
        /** How long a video frame gets to be ingested before the text-only tool result follows. */
        private const val IMAGE_FRAME_INGEST_WAIT_MS = 1_200L

        /**
         * 1.0.9: how often the running estimate is written to the saved total while listening, so
         * an app that is killed mid-session still shows what it spent.
         */
        private const val USAGE_FLUSH_MS = 30_000L

        /**
         * The setup shapes tried in order. The interpreter is tool-free; the AI 비서 keeps the camera
         * as long as any tool survives, because the phone photo is the feature 1.0.5 adds.
         */
        fun attemptLadder(
            mode: AssistantMode,
        ): List<Pair<GeminiInterpreterProtocol.SetupProfile, ToolProfile>> =
            if (mode == AssistantMode.ASSISTANT) {
                listOf(
                    GeminiInterpreterProtocol.SetupProfile.FULL to ToolProfile.SEARCH_AND_CAMERA,
                    GeminiInterpreterProtocol.SetupProfile.MINIMAL to ToolProfile.SEARCH_AND_CAMERA,
                    GeminiInterpreterProtocol.SetupProfile.FULL to ToolProfile.CAMERA_ONLY,
                    GeminiInterpreterProtocol.SetupProfile.MINIMAL to ToolProfile.CAMERA_ONLY,
                    GeminiInterpreterProtocol.SetupProfile.FULL to ToolProfile.SEARCH_ONLY,
                    GeminiInterpreterProtocol.SetupProfile.MINIMAL to ToolProfile.NONE,
                )
            } else {
                listOf(
                    GeminiInterpreterProtocol.SetupProfile.FULL to ToolProfile.NONE,
                    GeminiInterpreterProtocol.SetupProfile.MINIMAL to ToolProfile.NONE,
                )
            }
    }

    private val appContext: Context = context.applicationContext

    @Volatile
    override var state: InterpreterSession.State = InterpreterSession.State.IDLE
        private set

    @Volatile
    private var ready = false
    private var active = false
    /**
     * 1.0.5: which setup shape is being tried. The order is FULL with both tools, then the camera
     * alone, then the search alone, then neither — so a key or model that refuses one tool still
     * gets an assistant, and the camera feature this update is about is the last thing dropped.
     */
    private var attempt = 0
    private val attempts: List<Pair<GeminiInterpreterProtocol.SetupProfile, ToolProfile>> =
        attemptLadder(prefs.mode)
    private val profile: GeminiInterpreterProtocol.SetupProfile
        get() = attempts.getOrElse(attempt) { attempts.last() }.first
    private val toolProfile: ToolProfile
        get() = attempts.getOrElse(attempt) { attempts.last() }.second
    private var resumeHandle: String? = null
    private var reconnects = 0
    private var muted = false
    private var setupWatchdog: Job? = null

    // ── 1.0.9: what this session spent ──────────────────────────────────────
    /** Microphone seconds in, model speech seconds out, measured by the session itself. */
    private val usageMeter = LiveUsageMeter()
    /** True once the server reported `usageMetadata`: its token prices replace the estimate. */
    private var sawTokenUsage = false
    private var usageFlusher: Job? = null

    /** Tool calls the model withdrew before the photo was ready. */
    private val cancelledCalls: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    /** Tool calls already being answered, so a repeated call is not photographed twice. */
    private val callsInFlight: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    /**
     * False once a model refused the picture inside a function response: the next photo then goes
     * down the realtime stream and the tool result stays text.
     */
    private var toolImageInResponse = true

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
        attempt = 0
        resumeHandle = null
        cancelledCalls.clear()
        callsInFlight.clear()
        toolImageInResponse = true
        openSocket()
    }

    override fun stop(reason: String?) {
        active = false
        ready = false
        setupWatchdog?.cancel()
        setupWatchdog = null
        stopUsageTracking()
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
        // A muted microphone sends nothing, so it is not billed: close or reopen the segment.
        if (muted) usageMeter.pauseSegment(SystemClock.elapsedRealtime()) else if (ready) {
            usageMeter.startSegment(SystemClock.elapsedRealtime())
        }
    }

    override fun sendText(text: String) {
        if (!ready || text.isBlank()) return
        socket?.send(GeminiInterpreterProtocol.buildText(text))
    }

    override fun askAboutPhoto(jpeg: ByteArray, question: String) {
        val current = socket
        if (!ready || current == null || jpeg.isEmpty()) {
            listener.onError("사진을 보낼 AI 세션이 아직 준비되지 않았습니다. 잠시 뒤 다시 시도해 주세요.")
            return
        }
        current.send(
            GeminiInterpreterProtocol.buildClientImageTurn(
                mimeType = GeminiInterpreterProtocol.IMAGE_MIME_TYPE,
                bytes = jpeg,
                text = question,
            ),
        )
    }

    // ── the take_photo tool ──────────────────────────────────────────────────

    /**
     * The AI 비서 asked for a look through the phone camera. The photo is taken by the screen's own
     * capture path ([Listener.onTakePhotoRequested]), so the "최근 사진" preview and the 촬영 중
     * state update exactly as they do for the 📸 button.
     */
    private fun onToolCall(event: InterpreterEvent.ToolCall) {
        for (call in event.calls) {
            if (call.name != GeminiInterpreterProtocol.TAKE_PHOTO) {
                socket?.send(
                    GeminiInterpreterProtocol.buildToolResponse(
                        call.id,
                        call.name,
                        JSONObject().put("error", "지원하지 않는 도구다: ${call.name}"),
                    ),
                )
                continue
            }
            if (!callsInFlight.add(call.id)) continue
            listener.onTakePhotoRequested { jpeg -> answerPhotoCall(call, jpeg) }
        }
    }

    private fun answerPhotoCall(call: LiveFunctionCall, jpeg: ByteArray?) {
        callsInFlight.remove(call.id)
        val current = socket ?: return
        if (cancelledCalls.remove(call.id)) return
        if (jpeg == null) {
            current.send(
                GeminiInterpreterProtocol.buildToolResponse(
                    call.id,
                    call.name,
                    JSONObject()
                        .put("status", "error")
                        .put(
                            "message",
                            "스마트폰 카메라로 사진을 찍지 못했다. 사진 없이 아는 만큼만 짧게 답하고, " +
                                "다시 보려면 📸 버튼을 눌러 달라고 안내한다.",
                        ),
                ),
            )
            return
        }
        if (!toolImageInResponse) {
            // This model refused the inline image in a function response: give it the frame on the
            // realtime stream first, then the plain result once it has had a moment to take it in.
            current.send(
                GeminiInterpreterProtocol.buildRealtimeBlob(
                    "video",
                    GeminiInterpreterProtocol.IMAGE_MIME_TYPE,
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
        socket?.send(
            GeminiInterpreterProtocol.buildToolResponse(
                call.id,
                call.name,
                JSONObject()
                    .put("status", "ok")
                    .put(
                        "note",
                        "방금 스마트폰 후면 카메라로 찍은 사진 한 장이다. 이 사진에 실제로 보이는 것만 " +
                            "근거로, 사용자가 물은 것부터 짧게 답한다.",
                    ),
                image = if (includeImage) jpeg else null,
            ),
        )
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
            if (!ready && httpCode == null) {
                // The handshake itself failed: one retry lower in the setup ladder.
                advanceAttempt("연결 실패: $detail")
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
                is InterpreterEvent.ToolCall -> onToolCall(event)
                is InterpreterEvent.Usage -> onTokenUsage(event.usage)
                is InterpreterEvent.ToolCallCancellation -> event.ids.forEach { id ->
                    cancelledCalls += id
                    callsInFlight.remove(id)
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
                is InterpreterEvent.Audio -> {
                    usageMeter.addOutputPcm(event.pcm.size)
                    audio?.play(event.pcm)
                }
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
            // The setup was refused: try the next shape (both tools, camera alone, search alone,
            // neither) instead of losing the assistant.
            advanceAttempt("setup 거부: $detail")
            return
        }
        val lower = detail.lowercase()
        if (toolImageInResponse &&
            listOf("image", "inline", "parts", "function response").any { lower.contains(it) }
        ) {
            // The next look goes down the realtime stream instead of inside the tool result.
            toolImageInResponse = false
            Log.w(TAG, "model refused the inline photo in a tool response: $detail")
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
        usageMeter.startSegment(SystemClock.elapsedRealtime())
        startUsageFlush()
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
                toolProfile = toolProfile,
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
                advanceAttempt("세션 설정 응답이 ${SETUP_TIMEOUT_MS / 1000}초 안에 오지 않았습니다")
            }
        }
    }

    /**
     * One rejected setup does not cost the user the assistant: the next shape is sent (FULL with
     * both tools → minimal → camera alone → search alone → no tools), which is how 1.0.3 already
     * survived a key that refused Search.
     */
    private fun advanceAttempt(reason: String) {
        val next = attempt + 1
        if (next >= attempts.size) {
            Log.w(TAG, "no setup shape left ($reason)")
            fail(reason)
            return
        }
        attempt = next
        usageMeter.pauseSegment(SystemClock.elapsedRealtime())
        settleUsage()
        Log.w(TAG, "setup refused ($reason); retrying profile=$profile tools=$toolProfile")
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
        // The microphone stops with the socket: the running estimate is settled and the segment
        // stays closed until the next setup completes.
        usageMeter.pauseSegment(SystemClock.elapsedRealtime())
        settleUsage()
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
        stopUsageTracking()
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

    // ── 1.0.9: usage and its estimate ────────────────────────────────────────

    /**
     * The server priced this turn itself (audio and text tokens apart). From here on the session
     * is billed by what it reports and not by the per-second guess, so the two are never added.
     */
    private fun onTokenUsage(usage: UsageTracker.TokenUsage) {
        sawTokenUsage = true
        val usd = UsageTracker.geminiLiveCostUsd(usage)
        if (usd > 0.0) prefs.addUsage(AiEngine.GEMINI, usd)
    }

    /**
     * Writes what the microphone and the model's audio have cost since the previous flush. Every
     * 30 s while listening, and once more when the session ends.
     */
    private fun settleUsage() {
        val sample = usageMeter.sample(SystemClock.elapsedRealtime())
        if (sawTokenUsage || sample.isEmpty) return
        val usd = UsageTracker.liveSecondsCostUsd(
            AiEngine.GEMINI,
            sample.inputSeconds,
            sample.outputSeconds,
        )
        if (usd > 0.0) prefs.addUsage(AiEngine.GEMINI, usd)
    }

    private fun startUsageFlush() {
        usageFlusher?.cancel()
        usageFlusher = scope.launch {
            while (true) {
                delay(USAGE_FLUSH_MS)
                settleUsage()
            }
        }
    }

    /** Closes the listening segment, saves what it cost, and stops the periodic flush. */
    private fun stopUsageTracking() {
        usageMeter.pauseSegment(SystemClock.elapsedRealtime())
        settleUsage()
        usageFlusher?.cancel()
        usageFlusher = null
    }
}
