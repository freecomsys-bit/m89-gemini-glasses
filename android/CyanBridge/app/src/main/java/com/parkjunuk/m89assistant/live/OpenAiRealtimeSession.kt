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
 * Realtime voice session against OpenAI (ChatGPT) instead of Gemini.
 *
 * Mic audio arrives at 16 kHz and is resampled to the 24 kHz PCM16 OpenAI expects; model audio
 * comes back at 24 kHz and plays through the same [LiveAudioIo] the Gemini path uses. Photos go in
 * as an `input_image` conversation item; when the realtime model refuses images, the photo is
 * analysed with the full `gpt-4o` vision model and the answer is handed to the session as text.
 *
 * The connection is the GA Realtime interface (`/v1/realtime` without the retired Beta header). If
 * the account cannot open the chosen model, the next GA model is tried once; if the server rejects
 * a session field, the same session is sent again in its minimal shape before giving up.
 */
class OpenAiRealtimeSession(
    context: Context,
    private val prefs: AppPrefs,
    private val listener: LiveSession.Listener,
) : LiveSession {
    companion object {
        private const val TAG = "OpenAiRealtimeSession"
        private const val SETUP_TIMEOUT_MS = 20_000L
        private const val MAX_RECONNECTS = 1
        private const val IMAGE_INGEST_WAIT_MS = 600L
    }

    override var state: LiveSession.State = LiveSession.State.IDLE
        private set

    @Volatile
    private var ready = false
    private var active = false
    private var reconnects = 0
    private var shapeRetried = false
    private var shape = OpenAiRealtimeProtocol.SessionShape.FULL
    private var modelIndex = 0
    private var imageSupported = true

    private val appContext: Context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val resampler = PcmResampler(16_000, 24_000)

    private var socket: WebSocket? = null
    private var audio: LiveAudioIo? = null
    private var setupWatchdog: Job? = null
    private var pendingPhoto: Pair<ByteArray, String>? = null
    private var pendingText: String? = null
    private var photoInFlight: Pair<ByteArray, String>? = null
    private val inputTranscript = StringBuilder()
    private val outputTranscript = StringBuilder()

    /** The GA model to try first, then its fallbacks, without duplicates. */
    private val modelChain: List<String> = OpenAiRealtimeProtocol.modelChain(prefs.openAiLiveModel)
    private val model: String get() = modelChain.getOrElse(modelIndex) { modelChain.last() }
    private val voice: String get() = prefs.openAiVoice
    private val transcribeModel: String
        get() = prefs.openAiTranscribeModel

    private val instructions: String
        get() = buildString {
            append(prefs.systemPrompt().trim())
            append("\n\n")
            append("You are the voice assistant inside the user's M89-S smart glasses. ")
            append("Answer in Korean by default, unless the user speaks another language or asks to switch. ")
            append("Keep spoken answers short (usually one to three sentences) and put the most useful point first. ")
            append("When a photo arrives, look at it first and describe what is most relevant to the question. ")
            append("Do not guess when unsure; say it is unclear.")
        }

    override fun start() {
        if (active) return
        active = true
        ready = false
        reconnects = 0
        shapeRetried = false
        shape = OpenAiRealtimeProtocol.SessionShape.FULL
        modelIndex = 0
        openSocket()
    }

    override fun stop(reason: String?) {
        active = false
        ready = false
        setupWatchdog?.cancel()
        setupWatchdog = null
        pendingPhoto = null
        pendingText = null
        photoInFlight = null
        inputTranscript.setLength(0)
        outputTranscript.setLength(0)
        resampler.reset()
        val current = socket
        socket = null
        runCatching { current?.close(1000, "user stop") }
        runCatching { current?.cancel() }
        audio?.release()
        audio = null
        setState(LiveSession.State.IDLE, reason.orEmpty())
    }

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
        if (!imageSupported) {
            fallbackToRestVision(jpeg, text)
            return
        }
        photoInFlight = jpeg to text
        val sent = socket?.send(OpenAiRealtimeProtocol.buildImageTurn(jpeg, text)) == true
        if (!sent) {
            photoInFlight = null
            fallbackToRestVision(jpeg, text)
            return
        }
        socket?.send(OpenAiRealtimeProtocol.buildResponseCreate())
    }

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
        socket?.send(OpenAiRealtimeProtocol.buildTextTurn(trimmed))
        socket?.send(OpenAiRealtimeProtocol.buildResponseCreate())
    }

    override fun interruptPlayback() {
        audio?.interrupt()
    }

    // ── socket ───────────────────────────────────────────────────────────────

    private fun openSocket() {
        val key = prefs.openAiApiKey.trim()
        if (key.isBlank()) {
            fail("OpenAI API 키가 없습니다. 설정에서 키를 입력해 주세요.")
            return
        }
        setState(LiveSession.State.CONNECTING, "OpenAI 실시간 연결 중")
        val request: Request = runCatching { OpenAiRealtimeProtocol.buildConnectRequest(key, model) }
            .getOrElse { error ->
                fail("연결 요청을 만들지 못했습니다: ${error.message ?: error::class.java.simpleName}")
                return
            }
        socket = http.newWebSocket(request, socketListener)
        startSetupWatchdog()
    }

    private val socketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // A socket we already replaced (model retry / reconnect) must not take over the session.
            if (socket !== webSocket) {
                runCatching { webSocket.close(1000, "stale") }
                return
            }
            if (!active) {
                runCatching { webSocket.close(1000, "idle") }
                return
            }
            Log.i(TAG, "OpenAI realtime socket open; sending GA session.update model=$model shape=$shape")
            webSocket.send(
                OpenAiRealtimeProtocol.buildSessionUpdate(
                    instructions = instructions,
                    voice = voice,
                    transcribeModel = transcribeModel,
                    shape = shape,
                ),
            )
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
            // Only the current socket decides the session's fate; a socket replaced by a model
            // retry closing on purpose must not start another reconnect.
            if (socket !== webSocket) return
            socket = null
            if (active) handleDisconnect("소켓이 닫혔습니다 (code=$code${if (reason.isBlank()) "" else ", $reason"})")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (socket !== webSocket) {
                Log.w(TAG, "ignore failure of a replaced socket: ${t.message} http=${response?.code}")
                return
            }
            socket = null
            val httpCode = response?.code
            val body = response?.body?.let { runCatching { it.string() }.getOrNull() }
            Log.w(TAG, "OpenAI realtime failure: ${t.message} http=$httpCode body=${body?.take(300)}")
            if (active) {
                val detail = buildString {
                    append(t.message ?: "연결 오류")
                    if (httpCode != null) append(" (HTTP ").append(httpCode).append(')')
                    if (!body.isNullOrBlank()) append(": ").append(body.take(200))
                }
                // A handshake refused for the model name is worth one reconnect on another model.
                val probe = "${t.message.orEmpty()} ${body.orEmpty()}".lowercase()
                if (isModelProblem(probe) && retryWithNextModel(probe)) return
                fail(friendly(detail))
            }
        }
    }

    private fun handleFrame(raw: String) {
        val events = OpenAiRealtimeProtocol.parseServerMessage(raw) ?: run {
            Log.d(TAG, "non-JSON realtime frame (${raw.length} chars)")
            return
        }
        for (event in events) {
            when (event) {
                OpenAiEvent.SessionCreated -> Unit
                OpenAiEvent.SessionUpdated -> onSetupComplete()
                OpenAiEvent.SpeechStarted -> {
                    outputTranscript.setLength(0)
                    listener.onSpeechStart()
                    audio?.interrupt()
                }
                is OpenAiEvent.Audio -> audio?.play(event.pcm)
                is OpenAiEvent.InputDelta -> inputTranscript.append(event.text)
                is OpenAiEvent.InputDone -> {
                    val text = event.text.ifBlank { inputTranscript.toString() }
                    inputTranscript.setLength(0)
                    if (text.isNotBlank()) listener.onTranscript(input = true, text = text.trim())
                }
                is OpenAiEvent.OutputDelta -> outputTranscript.append(event.text)
                is OpenAiEvent.OutputDone -> {
                    val text = event.text.ifBlank { outputTranscript.toString() }
                    outputTranscript.setLength(0)
                    if (text.isNotBlank()) listener.onTranscript(input = false, text = text.trim())
                }
                OpenAiEvent.ResponseDone -> {
                    if (outputTranscript.isNotBlank()) {
                        listener.onTranscript(input = false, text = outputTranscript.toString().trim())
                        outputTranscript.setLength(0)
                    }
                    if (inputTranscript.isNotBlank()) {
                        listener.onTranscript(input = true, text = inputTranscript.toString().trim())
                        inputTranscript.setLength(0)
                    }
                    photoInFlight = null
                }
                is OpenAiEvent.ServerError -> handleServerError(event)
            }
        }
    }

    private fun handleServerError(event: OpenAiEvent.ServerError) {
        val message = event.message.ifBlank { "OpenAI 오류" }
        val param = event.param.orEmpty()
        val text = "$param ${event.code.orEmpty()} $message".lowercase()
        Log.w(TAG, "realtime error code=${event.code} param=$param message=$message")
        if (!ready) {
            // The model itself may not be open to this key; the next GA model is worth one try.
            if (isModelProblem(text) && retryWithNextModel(message)) return
            // A field the server does not know yet: send the session again without the optional ones.
            if (isShapeProblem(text) && !shapeRetried) {
                shapeRetried = true
                shape = OpenAiRealtimeProtocol.SessionShape.MINIMAL
                Log.i(TAG, "session.update refused; retrying with the minimal GA shape")
                socket?.send(
                    OpenAiRealtimeProtocol.buildSessionUpdate(
                        instructions = instructions,
                        voice = voice,
                        transcribeModel = transcribeModel,
                        shape = shape,
                    ),
                )
                return
            }
            fail(friendly(message))
            return
        }
        val imageProblem = text.contains("image") || text.contains("input_image")
        if (imageProblem) {
            imageSupported = false
            photoInFlight?.let { (jpeg, question) ->
                photoInFlight = null
                fallbackToRestVision(jpeg, question)
            } ?: listener.onError("이 모델은 사진을 직접 볼 수 없습니다. 정밀 분석으로 대신합니다.")
            return
        }
        listener.onError(message)
    }

    /** True when the error is about the model name or this key's access to it. */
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

    /** True when the server refused a field of `session.update` rather than the whole request. */
    private fun isShapeProblem(text: String): Boolean = listOf(
        "unknown parameter",
        "unknown_parameter",
        "unrecognized request argument",
        "unsupported parameter",
        "invalid_parameter",
        "invalid parameter",
        "additional properties",
    ).any { text.contains(it) }

    /** Reconnects on the next GA model; false when the chain is exhausted. */
    private fun retryWithNextModel(reason: String): Boolean {
        if (modelIndex >= modelChain.lastIndex) return false
        modelIndex++
        ready = false
        val current = socket
        socket = null
        runCatching { current?.close(1000, "model retry") }
        Log.i(TAG, "realtime model refused ($reason); retrying model=$model")
        setState(LiveSession.State.CONNECTING, "모델 $model 로 다시 연결 중")
        scope.launch {
            delay(400)
            if (active) openSocket()
        }
        return true
    }

    /** Turns a raw server sentence into something the screen can act on. */
    private fun friendly(message: String): String {
        val lower = message.lowercase()
        return when {
            lower.contains("beta api is no longer supported") ->
                "OpenAI가 베타 실시간 API를 종료했습니다. 이 버전은 GA 방식으로 연결합니다. " +
                    "계속 뜨면 앱을 최신 버전(1.0.4-m89)으로 다시 설치해 주세요."
            isModelProblem(lower) ->
                "$message\n(설정에서 실시간 모델을 gpt-realtime 으로 바꿔 보세요. " +
                    "이 키로 쓸 수 있는 모델이 아닐 수 있습니다.)"
            else -> message
        }
    }

    /** The realtime model refused the photo: analyse it with the full vision model, send as text. */
    private fun fallbackToRestVision(jpeg: ByteArray, question: String) {
        scope.launch {
            val result = VisionAnalyzer.analyze(prefs, jpeg, question)
            if (!result.ok) {
                listener.onError("사진 분석에 실패했습니다: ${result.error ?: "알 수 없는 오류"}")
                return@launch
            }
            val message = buildString {
                append("사진을 직접 볼 수 없어 정밀 분석한 결과다. 아래 내용을 사용자에게 자연스러운 한국어로 짧게 설명해 줘.\n")
                append("[사진 분석]\n")
                append(result.text)
                append("\n[사용자 질문]\n")
                append(question)
            }
            socket?.send(OpenAiRealtimeProtocol.buildTextTurn(message))
            socket?.send(OpenAiRealtimeProtocol.buildResponseCreate())
        }
    }

    private fun onSetupComplete() {
        if (state == LiveSession.State.READY) return
        ready = true
        setupWatchdog?.cancel()
        setupWatchdog = null
        Log.i(TAG, "OpenAI session ready model=$model voice=$voice shape=$shape")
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
            scope.launch {
                delay(IMAGE_INGEST_WAIT_MS)
                askAboutPhoto(jpeg, text)
            }
        }
        pendingText?.let { text ->
            pendingText = null
            socket?.send(OpenAiRealtimeProtocol.buildTextTurn(text))
            socket?.send(OpenAiRealtimeProtocol.buildResponseCreate())
        }
    }

    /** 16 kHz mic chunk → 24 kHz PCM16 → `input_audio_buffer.append`. */
    private fun sendMic(chunk: ByteArray) {
        if (!ready) return
        val pcm24 = resampler.resample(chunk)
        if (pcm24.isEmpty()) return
        socket?.send(OpenAiRealtimeProtocol.buildAudioAppend(pcm24))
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
