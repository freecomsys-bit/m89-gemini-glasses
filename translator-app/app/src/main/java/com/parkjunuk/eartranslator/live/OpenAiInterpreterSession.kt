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

/**
 * The continuous interpreter on OpenAI Realtime (GA `/v1/realtime`).
 *
 * The microphone streams continuously; the server's VAD ends a turn 350 ms after the speaker stops
 * and the model answers with Korean speech plus a Korean transcript for the subtitle.
 *
 * 1.0.3 gave the AI 비서 a `web_search` function. 1.0.5 adds `take_photo`: the model can look
 * through the phone's back camera when the question is about what is in front of the user, and the
 * app answers the call with the photo as its own `input_image` item.
 *
 * If the account cannot open the chosen model the next GA model is tried once, and if the server
 * rejects a session field the same session is sent again in its minimal shape before giving up.
 */
class OpenAiInterpreterSession(
    context: Context,
    private val prefs: EarPrefs,
    private val listener: InterpreterSession.Listener,
) : InterpreterSession {
    companion object {
        private const val TAG = "OpenAiInterpreter"
        private const val SETUP_TIMEOUT_MS = 20_000L
        private const val MAX_RECONNECTS = 6

        /**
         * 1.0.9: how often the running estimate is written to the saved total while listening, so
         * an app that is killed mid-session still shows what it spent.
         */
        private const val USAGE_FLUSH_MS = 30_000L
    }

    private val appContext: Context = context.applicationContext

    @Volatile
    override var state: InterpreterSession.State = InterpreterSession.State.IDLE
        private set

    @Volatile
    private var ready = false
    private var active = false
    private var reconnects = 0
    private var shapeRetried = false
    /**
     * 1.0.5: which tools the session declares. A refusal steps down search+camera → camera →
     * search → none, so the phone camera survives as long as any tool does.
     */
    private var toolProfile = ToolProfile.SEARCH_AND_CAMERA
    private var shape = OpenAiInterpreterProtocol.SessionShape.FULL
    private var modelIndex = 0
    private var muted = false
    private var setupWatchdog: Job? = null

    // ── 1.0.9: what this session spent ──────────────────────────────────────
    /** Microphone seconds in, model speech seconds out, measured by the session itself. */
    private val usageMeter = LiveUsageMeter()
    /** True once a `response.done` reported `usage`: its token prices replace the estimate. */
    private var sawTokenUsage = false
    private var usageFlusher: Job? = null
    /** Tool calls already being answered, so a repeated call is not photographed twice. */
    private val photoCallsInFlight: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    private val modelChain: List<String> = OpenAiInterpreterProtocol.modelChain(prefs.openAiModel)
    private val model: String get() = modelChain.getOrElse(modelIndex) { modelChain.last() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val resampler = PcmResampler(16_000, 24_000)

    private var socket: WebSocket? = null
    private var audio: InterpreterAudioIo? = null
    /** True once the current utterance already reached the subtitle through a delta. */
    private var originalSeen = false

    override fun start() {
        if (active) return
        active = true
        ready = false
        reconnects = 0
        shapeRetried = false
        toolProfile = ToolProfile.SEARCH_AND_CAMERA
        shape = OpenAiInterpreterProtocol.SessionShape.FULL
        modelIndex = 0
        photoCallsInFlight.clear()
        resampler.reset()
        openSocket()
    }

    override fun stop(reason: String?) {
        active = false
        ready = false
        setupWatchdog?.cancel()
        setupWatchdog = null
        stopUsageTracking()
        resampler.reset()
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
        val socket = socket ?: return
        OpenAiInterpreterProtocol.buildTextMessages(text).forEach { frame -> socket.send(frame) }
    }

    override fun askAboutPhoto(jpeg: ByteArray, question: String) {
        val current = socket
        if (!ready || current == null || jpeg.isEmpty()) {
            listener.onError("사진을 보낼 AI 세션이 아직 준비되지 않았습니다. 잠시 뒤 다시 시도해 주세요.")
            return
        }
        current.send(OpenAiInterpreterProtocol.buildImageTurn(jpeg, question))
        current.send(OpenAiInterpreterProtocol.buildResponseCreate())
    }

    private fun openSocket() {
        val key = prefs.openAiKey.trim()
        if (key.isBlank()) {
            fail("OpenAI API 키가 없습니다. 설정에서 키를 입력해 주세요.")
            return
        }
        setState(InterpreterSession.State.CONNECTING, "OpenAI 실시간 연결 중")
        val request: Request = runCatching {
            OpenAiInterpreterProtocol.buildConnectRequest(key, model)
        }.getOrElse { error ->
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
            Log.i(TAG, "socket open; session.update model=$model shape=$shape")
            sendSessionUpdate()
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
            Log.w(TAG, "failure: ${t.message} http=$httpCode body=${body?.take(300)}")
            if (!active) return
            val detail = buildString {
                append(t.message ?: "연결 오류")
                if (httpCode != null) append(" (HTTP ").append(httpCode).append(')')
                if (!body.isNullOrBlank()) append(": ").append(body.take(200))
            }
            val probe = "${t.message.orEmpty()} ${body.orEmpty()}".lowercase()
            if (!ready && isModelProblem(probe) && retryWithNextModel(probe)) return
            if (!ready && httpCode != null) fail(friendly(detail)) else reconnectOrFail(detail)
        }
    }

    private fun handleFrame(raw: String) {
        val events = OpenAiInterpreterProtocol.parseServerMessage(raw) ?: run {
            Log.d(TAG, "non-JSON frame (${raw.length} chars)")
            return
        }
        for (event in events) {
            when (event) {
                OpenAiInterpreterEvent.SessionCreated -> Unit
                OpenAiInterpreterEvent.SessionUpdated -> onSetupComplete()
                OpenAiInterpreterEvent.SpeechStarted -> {
                    originalSeen = false
                    // The other person started again: stop the previous Korean line instead of
                    // talking over them.
                    audio?.interrupt()
                }
                is OpenAiInterpreterEvent.OriginalDelta -> {
                    originalSeen = true
                    audio?.noteOriginalDelta(event.text)
                    listener.onOriginalDelta(event.text)
                }
                is OpenAiInterpreterEvent.OriginalDone -> {
                    if (!originalSeen) {
                        audio?.noteOriginalDelta(event.text)
                        listener.onOriginalDelta(event.text)
                    }
                    originalSeen = true
                }
                is OpenAiInterpreterEvent.TranslationDelta -> {
                    audio?.noteTranslationDelta(event.text)
                    listener.onTranslationDelta(event.text)
                }
                is OpenAiInterpreterEvent.Audio -> {
                    usageMeter.addOutputPcm(event.pcm.size)
                    audio?.play(event.pcm)
                }
                is OpenAiInterpreterEvent.FunctionCall -> runToolCall(event)
                is OpenAiInterpreterEvent.Usage -> onTokenUsage(event.usage)
                OpenAiInterpreterEvent.ResponseDone -> {
                    // 1.0.4: in the dual-ear mode this releases the line still waiting for its ear.
                    audio?.finishUtterance()
                    listener.onTurnFinished()
                }
                is OpenAiInterpreterEvent.ServerError -> handleServerError(event)
            }
        }
    }

    /**
     * The AI 비서 asked for a tool. `web_search` is run here, on the IO scope, and its answer goes
     * back into the conversation so the model can speak it; `take_photo` goes to the screen's own
     * capture path and the picture travels as its own `input_image` item right after the tool
     * result, because `function_call_output.output` is text only.
     */
    private fun runToolCall(call: OpenAiInterpreterEvent.FunctionCall) {
        Log.i(TAG, "tool call ${call.name} args=${call.arguments.take(200)}")
        if (call.name == GeminiInterpreterProtocol.TAKE_PHOTO) {
            if (!photoCallsInFlight.add(call.callId)) return
            listener.onTakePhotoRequested { jpeg -> answerPhotoCall(call, jpeg) }
            return
        }
        val query = if (call.name == WebSearchTool.FUNCTION_NAME) {
            WebSearchTool.extractQuery(call.arguments)
        } else {
            ""
        }
        scope.launch {
            val answer = if (query.isBlank()) {
                "이 도구는 이 앱에서 실행할 수 없습니다."
            } else {
                WebSearchTool.search(prefs.openAiKey, query)
            }
            val current = socket ?: return@launch
            OpenAiInterpreterProtocol.buildFunctionCallOutput(call.callId, answer)
                .forEach { frame -> current.send(frame) }
        }
    }

    /**
     * Answers one `take_photo` call: the tool result, then the photo as its own user item, then one
     * `response.create` asking for the spoken answer.
     */
    private fun answerPhotoCall(call: OpenAiInterpreterEvent.FunctionCall, jpeg: ByteArray?) {
        photoCallsInFlight.remove(call.callId)
        val current = socket ?: return
        if (jpeg == null) {
            current.send(
                OpenAiInterpreterProtocol.buildFunctionCallOutputItem(
                    call.callId,
                    "{\"status\":\"error\",\"message\":\"스마트폰 카메라로 사진을 찍지 못했다. 사진 없이 짧게 답하고, " +
                        "다시 보려면 📸 버튼을 눌러 달라고 안내한다.\"}",
                ),
            )
            current.send(OpenAiInterpreterProtocol.buildResponseCreate())
            return
        }
        current.send(
            OpenAiInterpreterProtocol.buildFunctionCallOutputItem(
                call.callId,
                "{\"status\":\"ok\",\"note\":\"방금 스마트폰 후면 카메라로 찍은 사진 한 장을 함께 보낸다.\"}",
            ),
        )
        current.send(
            OpenAiInterpreterProtocol.buildImageTurn(
                jpeg,
                "방금 스마트폰 후면 카메라로 찍은 사진이다. 이 사진에 실제로 보이는 것만 근거로, " +
                    "사용자가 물은 것부터 짧게 답한다.",
            ),
        )
        current.send(OpenAiInterpreterProtocol.buildResponseCreate())
    }

    private fun handleServerError(event: OpenAiInterpreterEvent.ServerError) {
        val message = event.message.ifBlank { "OpenAI 오류" }
        val text = "${event.param.orEmpty()} ${event.code.orEmpty()} $message".lowercase()
        Log.w(TAG, "error code=${event.code} param=${event.param} message=$message")
        if (!ready) {
            if (isModelProblem(text) && retryWithNextModel(message)) return
            // A refused tool must not cost the user the assistant: step down to the next tool set,
            // keeping the phone camera as long as any tool survives.
            if (isToolProblem(text) && stepDownTools(text)) return
            if (isShapeProblem(text) && !shapeRetried) {
                shapeRetried = true
                shape = OpenAiInterpreterProtocol.SessionShape.MINIMAL
                Log.i(TAG, "session.update refused; retrying with the minimal GA shape")
                sendSessionUpdate()
                return
            }
            fail(friendly(message))
            return
        }
        // A rejected turn must not close the interpreter: report it and keep listening.
        listener.onError(message)
    }

    private fun sendSessionUpdate() {
        socket?.send(
            OpenAiInterpreterProtocol.buildSessionUpdate(
                listen = prefs.listen,
                voice = prefs.openAiVoice,
                transcribeModel = prefs.openAiTranscribeModel,
                shape = shape,
                mode = prefs.mode,
                toolProfile = toolProfile,
                left = prefs.leftLanguage,
                right = prefs.rightLanguage,
            ),
        )
    }

    /**
     * The account or model refused a tool: the same session is sent again one step down, ending at
     * no tools, which is the 1.0.2 session that already worked with this key.
     */
    private fun stepDownTools(reason: String): Boolean {
        val next = when (toolProfile) {
            ToolProfile.SEARCH_AND_CAMERA -> ToolProfile.CAMERA_ONLY
            ToolProfile.CAMERA_ONLY -> ToolProfile.SEARCH_ONLY
            ToolProfile.SEARCH_ONLY -> ToolProfile.NONE
            ToolProfile.NONE -> return false
        }
        toolProfile = next
        Log.i(TAG, "session.update refused ($reason); retrying tools=$toolProfile")
        sendSessionUpdate()
        return true
    }

    private fun isToolProblem(text: String): Boolean = listOf(
        "tool",
        "function",
        "take_photo",
        "web_search",
        "tool_choice",
    ).any { text.contains(it) }

    private fun onSetupComplete() {
        if (state == InterpreterSession.State.LISTENING) return
        ready = true
        reconnects = 0
        setupWatchdog?.cancel()
        setupWatchdog = null
        Log.i(TAG, "session ready model=$model voice=${prefs.openAiVoice} shape=$shape")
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
        if (prefs.mode == AssistantMode.DUAL_EAR) {
            DualEarRouter(prefs.leftLanguage, prefs.rightLanguage)
        } else {
            null
        }

    /** 16 kHz mic chunk → 24 kHz PCM16 → `input_audio_buffer.append`. */
    private fun sendMic(chunk: ByteArray) {
        if (!ready || muted) return
        val pcm24 = resampler.resample(chunk)
        if (pcm24.isEmpty()) return
        socket?.send(OpenAiInterpreterProtocol.buildAudioAppend(pcm24))
    }

    private fun startSetupWatchdog() {
        setupWatchdog?.cancel()
        setupWatchdog = scope.launch {
            delay(SETUP_TIMEOUT_MS)
            if (!ready && active) {
                fail("세션 설정 응답이 ${SETUP_TIMEOUT_MS / 1000}초 안에 오지 않았습니다")
            }
        }
    }

    private fun reconnectOrFail(reason: String) {
        ready = false
        // The microphone stops with the socket: the running estimate is settled and the segment
        // stays closed until the next session completes.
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
            delay(800L + reconnects * 400L)
            if (active) openSocket()
        }
    }

    private fun isModelProblem(text: String): Boolean {
        if (!text.contains("model")) return false
        return listOf(
            "not found",
            "does not exist",
            "no access",
            "not have access",
            "not available",
            "unsupported model",
            "invalid model",
        ).any { text.contains(it) }
    }

    private fun isShapeProblem(text: String): Boolean = listOf(
        "unknown parameter",
        "unknown_parameter",
        "unrecognized request argument",
        "unsupported parameter",
        "invalid_parameter",
        "invalid parameter",
        "additional properties",
    ).any { text.contains(it) }

    private fun retryWithNextModel(reason: String): Boolean {
        if (modelIndex >= modelChain.lastIndex) return false
        modelIndex++
        ready = false
        usageMeter.pauseSegment(SystemClock.elapsedRealtime())
        settleUsage()
        val current = socket
        socket = null
        runCatching { current?.close(1000, "model retry") }
        Log.i(TAG, "model refused ($reason); retrying model=$model")
        setState(InterpreterSession.State.CONNECTING, "모델 $model 로 다시 연결 중")
        scope.launch {
            delay(400)
            if (active) openSocket()
        }
        return true
    }

    private fun friendly(message: String): String {
        val lower = message.lowercase()
        return when {
            lower.contains("beta api is no longer supported") ->
                "OpenAI가 베타 실시간 API를 종료했습니다. 이 앱은 GA 방식으로 연결합니다. " +
                    "계속 뜨면 앱을 최신 버전으로 다시 설치해 주세요."
            isModelProblem(lower) ->
                "$message\n(설정에서 실시간 모델을 gpt-realtime 으로 바꿔 보세요. " +
                    "이 키로 쓸 수 있는 모델이 아닐 수 있습니다.)"
            else -> message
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
     * One turn the server priced itself. Its tokens are added to the saved total and from then on
     * the session is billed by what it reports, not by the per-second guess, so the two are never
     * added for the same audio.
     */
    private fun onTokenUsage(usage: UsageTracker.TokenUsage) {
        sawTokenUsage = true
        val usd = UsageTracker.openAiRealtimeCostUsd(usage)
        if (usd > 0.0) prefs.addUsage(AiEngine.OPENAI, usd)
    }

    /**
     * Writes what the microphone and the model's audio have cost since the previous flush. Every
     * 30 s while listening, and once more when the session ends.
     */
    private fun settleUsage() {
        val sample = usageMeter.sample(SystemClock.elapsedRealtime())
        if (sawTokenUsage || sample.isEmpty) return
        val usd = UsageTracker.liveSecondsCostUsd(
            AiEngine.OPENAI,
            sample.inputSeconds,
            sample.outputSeconds,
        )
        if (usd > 0.0) prefs.addUsage(AiEngine.OPENAI, usd)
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
