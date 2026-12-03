package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.fersaiyan.cyanbridge.agent.DirectGeminiPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * Direct Gemini Live WebSocket client. The relay only issues the short-lived token.
 *
 * This client is instantiated only by the explicit Gemini Live flow. Being a Pro user does not
 * activate Live Mode or change routing for any other model/provider.
 *
 * It is the façade over [GeminiLiveProtocol] (wire format), [GeminiLiveAudioIo] (microphone,
 * playback, routing, focus), [GeminiLiveSessionState] (conversation state and metering),
 * [GeminiLiveVisualAudioHold] (turn-tail hold for fresh images) and [GeminiLiveRelayReporter]
 * (relay billing/diagnostics). It owns the socket, the timers and the lifecycle decisions.
 */
class GeminiLiveClient(
    context: Context,
    private val listener: Listener,
    private val tokenProvider: GeminiLiveTokenProvider? = null,
) {
    interface Listener {
        fun onStateChanged(state: GeminiLiveState, detail: String = "")
        fun onInterrupted()
        fun onNetworkChanged(available: Boolean)
        fun onUserSpeechActivity(active: Boolean) = Unit
        fun onTranscription(input: Boolean, text: String) = Unit
        fun onSetupComplete() = Unit
        fun onModelOutputStarted() = Unit
        fun onModelTurnComplete() = Unit
        fun onAnnouncement(kind: GeminiLiveAnnouncement) = Unit
        /** [GeminiLiveTools] names to request when a session (or a reconnect) is set up. */
        fun liveTools(): List<String> = emptyList()
        /** A Gemini function call; answer it with [sendToolResponse]. Called on a socket thread. */
        fun onToolCall(id: String, name: String, args: JSONObject) = Unit
        /**
         * The session could not be started at all (rejected setup, stalled handshake, HTTP refusal).
         * [report] carries the close code, the server's own error JSON and the setup that was sent,
         * so the failure can be spoken and shown instead of ending as a silent stop.
         */
        fun onSessionFailure(report: GeminiLiveFailureReport) = Unit
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        // Live video binds the process to the glasses' Wi-Fi Direct network (no internet): the
        // websocket, token and relay reports must still use the phone's internet network.
        .socketFactory(com.fersaiyan.cyanbridge.network.InternetRoute.socketFactory(context))
        // Bounded: OkHttp has no timeout around a DNS lookup and the Live socket reads with
        // readTimeout(0), so a resolver that never answers used to hang the handshake for ever.
        .dns(BoundedDns(com.fersaiyan.cyanbridge.network.InternetRoute.dns(context)))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val session = GeminiLiveSessionState()
    private val audio = GeminiLiveAudioIo(
        context = appContext,
        scope = scope,
        onFocusLost = { stop() },
        onFocusLostTransiently = { pauseCapture() },
        onFocusGained = { resumeCapture() },
        onRouteChanged = { notifyRouteChange() },
        onCaptureError = { detail -> setState(GeminiLiveState.ERROR, detail) },
    )
    private val relay = GeminiLiveRelayReporter(appContext, http, scope)
    private val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val visualAudioHold = GeminiLiveVisualAudioHold()
    private val imageTurns = GeminiLiveImageTurns()
    private val speechDetector = GeminiLiveSpeechActivityDetector { speaking ->
        // Always retain the local energy state. During Gemini playback we suppress the
        // vision callback to avoid speaker echo triggering a picture, but the state is
        // still used to confirm that a server-side interruption was backed by local speech.
        session.speechActive.set(speaking)
        if (session.modelSpeaking.get()) {
            Log.d(TAG, "Local speech energy during Gemini playback active=$speaking (callback suppressed)")
        } else {
            Log.d(TAG, "Local speech energy active=$speaking")
            listener.onUserSpeechActivity(speaking)
        }
    }

    private val effectiveTokenProvider: GeminiLiveTokenProvider by lazy {
        tokenProvider ?: DefaultGeminiLiveTokenProvider(appContext, http)
    }
    private var socket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var sessionResumptionJob: Job? = null
    private var meteredSessionLimitJob: Job? = null
    private var visionReportJob: Job? = null
    private var visualHoldTimeoutJob: Job? = null
    /** Fails a start that makes no progress (handshake or setup), so it cannot hang forever. */
    private var startWatchdogJob: Job? = null
    /** Tools requested for the current session; the client-built setup declares the same ones. */
    @Volatile private var sessionTools: List<String> = emptyList()

    // Why a start failed, kept for the failure report and the settings probe.
    @Volatile private var setupProfile = GeminiLiveProtocol.SetupProfile.FULL
    @Volatile private var setupFallbackTried = false
    @Volatile private var routeFallbackTried = false
    @Volatile private var preSetupFailures = 0
    @Volatile private var connectStage = "start"
    @Volatile private var lastSetupJson = ""
    @Volatile private var lastSetupError = ""
    /** The socket client whose traffic must not follow the glasses' Wi-Fi Direct binding. */
    private val internetHttp = http
    /** The retry client on the plain process route, used once when the first handshake stalls. */
    private val systemHttp: OkHttpClient by lazy {
        http.newBuilder()
            .socketFactory(SocketFactory.getDefault())
            .dns(Dns.SYSTEM)
            .build()
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            listener.onNetworkChanged(true)
            if (session.active.get() && socket == null) connectOrReconnect()
        }

        override fun onLost(network: Network) {
            if (!hasInternet()) {
                listener.onNetworkChanged(false)
                socket?.cancel()
            }
        }
    }

    init {
        connectivity.registerDefaultNetworkCallback(networkCallback)
        audio.registerDeviceCallback()
    }

    fun start(language: String, imagePrompt: String) {
        if (!session.active.compareAndSet(false, true)) return
        meteredSessionLimitJob?.cancel()
        meteredSessionLimitJob = null
        session.resetForStart()
        clearDelayedAudio()
        speechDetector.reset()
        // A new user-started session: every fallback (setup profile, network route) is available again.
        setupProfile = GeminiLiveProtocol.SetupProfile.FULL
        setupFallbackTried = false
        routeFallbackTried = false
        preSetupFailures = 0
        lastSetupError = ""
        lastSetupJson = ""
        connectStage = "token"
        // Store for setup to match token's bidiGenerateContentSetup
        val direct = DirectGeminiPrefs.isConfigured(appContext)
        session.language = if (direct) DirectGeminiPrefs.languageCode(appContext) else language.ifBlank { "en" }
        session.imagePrompt = imagePrompt
        session.systemPrompt = if (direct) {
            DirectGeminiPrefs.systemPrompt(appContext)
        } else {
            ProSubscriptionAiPrefs.getSystemPrompt(appContext)
        }
        setState(GeminiLiveState.REQUESTING_TOKEN, "Requesting secure Live session")
        Log.i(TAG, "Live start requested language=$language prompt_chars=${imagePrompt.length}")
        scope.launch {
            runCatching { requestToken(language, imagePrompt) }
                .onSuccess {
                    if (!session.active.get()) return@onSuccess
                    session.tokenConfig = it
                    session.visionReportConfig = it
                    Log.i(TAG, "Live token ok model=${it.model} reservation=${it.reservationId} url=${it.websocketUrl.take(80)} expires=${it.expiresAtMs} auth=${it.authorizationHeader?.take(20)} apiKey=${if (it.apiKey.isNullOrBlank()) "none" else "present"}")
                    connectStage = "handshake"
                    connectOrReconnect()
                }
                .onFailure {
                    if (!session.active.get()) return@onFailure
                    session.active.set(false)
                    Log.e(TAG, "Live token failed", it)
                    val rejection = it as? LiveTokenRequestException
                    val announcement = when (rejection?.errorCode) {
                        "live_concurrent_session" -> GeminiLiveAnnouncement.PRIVATE_SESSION_BUSY
                        "live_rate_limited" -> GeminiLiveAnnouncement.PRIVATE_RATE_LIMITED
                        else -> GeminiLiveAnnouncement.GENERIC_FAILURE
                    }
                    listener.onAnnouncement(announcement)
                    setState(GeminiLiveState.ERROR, it.message ?: "Unable to start Gemini Live")
                }
        }
    }

    fun stop() {
        reportVisionDiagnostics()
        session.active.set(false)
        session.setupComplete.set(false)
        session.modelSpeaking.set(false)
        clearDelayedAudio()
        startWatchdogJob?.cancel()
        startWatchdogJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        sessionResumptionJob?.cancel()
        sessionResumptionJob = null
        meteredSessionLimitJob?.cancel()
        meteredSessionLimitJob = null
        socket?.close(1000, "user_stopped")
        socket = null
        stopCapture()
        audio.stopPlayback()
        audio.endSession()
        session.sessionResumptionHandle = null
        session.tokenConfig?.reservationId?.takeUnless { it == "free-proxy" || it == "direct" }?.let { reservationId ->
            scope.launch {
                relay.releaseReservation(
                    reservationId = reservationId,
                    inputAudioMs = session.inputAudioMs,
                    outputAudioMs = session.outputAudioMs,
                    imageCount = session.visualInputCount,
                )
            }
        }
        session.tokenConfig = null
        setState(GeminiLiveState.STOPPED, "Stopped")
    }

    fun close() {
        stop()
        connectivity.unregisterNetworkCallback(networkCallback)
        audio.unregisterDeviceCallback()
    }

    fun pauseForBackground() = pauseCapture()

    fun resumeAfterForeground() {
        if (session.active.get() && session.setupComplete.get() && session.state == GeminiLiveState.LISTENING) resumeCapture()
    }

    /** Accepts raw glasses PCM if a device SDK exposes it. */
    fun offerGlassesPcm(pcm: ShortArray, sampleRateHz: Int) {
        if (!session.active.get() || !session.setupComplete.get() || !audio.captureEnabled.get()) return
        val normalized = PcmResampler.resampleMono16(pcm, sampleRateHz, GeminiLiveProtocol.INPUT_SAMPLE_RATE_HZ)
        val bytes = ByteArray(normalized.size * 2)
        normalized.forEachIndexed { index, sample ->
            bytes[index * 2] = (sample.toInt() and 0xff).toByte()
            bytes[index * 2 + 1] = ((sample.toInt() ushr 8) and 0xff).toByte()
        }
        sendPcm(bytes)
    }

    /** Direct 16 kHz mono signed little-endian PCM; no second AudioRecord. */
    fun offerMentraPcm(pcm: ByteArray) {
        if (audio.mentraMicActive && session.active.get() && session.setupComplete.get() &&
            audio.captureEnabled.get() && pcm.isNotEmpty() && pcm.size % 2 == 0
        ) sendPcm(pcm)
    }

    /** Backward-compatible name for explicit still images. */
    fun sendImage(jpegBytes: ByteArray) = sendVideoFrame(jpegBytes)

    fun sendTextTurn(text: String) {
        if (!session.active.get() || !session.setupComplete.get() || text.isBlank()) return
        socket?.send(GeminiLiveProtocol.buildClientTextTurn(text))
    }

    /**
     * A photo question. When the connected server announced that it accepts it
     * ([GeminiLiveImageTurns]: CyanBridge's Free/Economy proxy), the JPEG and its [prompt] go as
     * one ordered `clientContent` turn, so the model always has the image before the question.
     *
     * Otherwise (Private direct sessions, older proxies, or after a refusal) the JPEG goes as a
     * realtime video frame, then the prompt as a text turn after [IMAGE_INGEST_WAIT_MS]: the Live
     * API handles realtime video and text as concurrent streams with no ordering guarantee and
     * samples video at up to 1 frame/s, so a question sent right after the frame was answered
     * before the model had it. The prompt is sent even when the image is refused. Returns whether
     * the image was queued.
     */
    suspend fun sendImageQuestion(jpegBytes: ByteArray, prompt: String?): Boolean {
        val text = prompt?.takeIf { it.isNotBlank() }
        if (imageTurns.useSingleTurn(jpegBytes.size, hasPrompt = text != null) && text != null) {
            val accepted = queueImage(jpegBytes) {
                socket?.send(GeminiLiveProtocol.buildClientImageTurn(GeminiLiveProtocol.IMAGE_MIME_TYPE, jpegBytes, text)) == true
            }
            Log.i(TAG, "Live image question sent as one client turn=$accepted")
            if (accepted) imageTurns.onSingleTurnSent() else sendTextTurn(text)
            return accepted
        }
        val queued = sendVideoFrame(jpegBytes)
        text ?: return queued
        if (queued) delay(IMAGE_INGEST_WAIT_MS)
        Log.i(TAG, "Live image question: text turn after frameQueued=$queued")
        sendTextTurn(text)
        return queued
    }

    /** Sends one JPEG frame through the current realtimeInput.video field. */
    fun sendVideoFrame(jpegBytes: ByteArray): Boolean = queueImage(jpegBytes) {
        sendRealtimeBlob(GeminiLiveProtocol.REALTIME_VIDEO_FIELD, GeminiLiveProtocol.IMAGE_MIME_TYPE, jpegBytes)
    }

    /** Applies the per-session visual-input limit and diagnostics to one image send. */
    private fun queueImage(jpegBytes: ByteArray, enqueue: () -> Boolean): Boolean {
        val limit = visualInputLimit()
        if (session.visualInputCount >= limit) {
            setState(GeminiLiveState.LISTENING, "Live visual-input safety limit reached")
        }
        val accepted = session.visionDiagnostics.send(
            ready = session.active.get() && session.setupComplete.get(),
            bytes = jpegBytes,
            limit = limit,
            enqueue = enqueue,
        )
        Log.i(TAG, "Live image queued=$accepted diagnostics=${session.visionDiagnostics.snapshot()}")
        scheduleVisionDiagnosticsReport()
        return accepted
    }

    fun recordVisionCaptureStarted() {
        session.visionDiagnostics.captureStarted()
        scheduleVisionDiagnosticsReport()
    }

    fun recordVisionCaptureFinished(success: Boolean, error: Throwable? = null) {
        session.visionDiagnostics.captureFinished(success, error)
        Log.i(TAG, "Live capture success=$success diagnostics=${session.visionDiagnostics.snapshot()}")
        scheduleVisionDiagnosticsReport()
    }

    private fun scheduleVisionDiagnosticsReport() {
        synchronized(session.visionDiagnostics) {
            visionReportJob?.cancel()
            visionReportJob = scope.launch {
                delay(1_000)
                reportVisionDiagnostics()
            }
        }
    }

    private fun reportVisionDiagnostics() {
        val config = session.tokenConfig ?: session.visionReportConfig ?: return
        if (config.reservationId == "direct") return
        relay.reportVisionDiagnostics(config, session.visionReportId, session.visionDiagnostics.snapshot())
    }

    /** Prevents trailing silence from finalizing a turn before its fresh image is sent. */
    fun deferAudioForVisualContext() {
        visualAudioHold.defer(isLive = { session.isLive }) {
            Log.i(TAG, "Deferring Live turn completion until fresh visual context is ready")
            // A capture that stalls must not keep the user's turn from Gemini.
            visualHoldTimeoutJob?.cancel()
            visualHoldTimeoutJob = scope.launch {
                delay(VISUAL_HOLD_TIMEOUT_MS)
                Log.w(TAG, "Visual context took over ${VISUAL_HOLD_TIMEOUT_MS} ms; releasing the held turn")
                releaseAudioAfterVisualContext()
            }
        }
    }

    /** Sends the image first, then releases the held turn tail in socket order. */
    fun releaseAudioAfterVisualContext() {
        visualHoldTimeoutJob?.cancel()
        visualHoldTimeoutJob = null
        visualAudioHold.release(isLive = { session.isLive }, send = ::sendAudioPacket) { chunks ->
            Log.i(TAG, "Released deferred Live audio chunks=$chunks after visual context")
        }
    }

    fun cancelDeferredVisualContext() = clearDelayedAudio()

    private fun requestToken(language: String, imagePrompt: String): LiveTokenConfig {
        val tools = listener.liveTools()
        sessionTools = tools
        return kotlinx.coroutines.runBlocking { effectiveTokenProvider.requestToken(language, imagePrompt, tools) }
    }

    /** Answers a [Listener.onToolCall]; false when the socket is gone. */
    fun sendToolResponse(id: String, name: String, response: JSONObject): Boolean {
        val sent = socket?.send(GeminiLiveProtocol.buildToolResponse(id, name, response)) == true
        Log.i(TAG, "Live tool response name=$name sent=$sent")
        return sent
    }

    /** Images this session can still send before the relay's per-session limit. */
    fun remainingVisualInputs(): Int = visualInputLimit() - session.visualInputCount

    private fun visualInputLimit(): Int =
        if (session.tokenConfig?.let { it.freeTier || it.economy } == true) FREE_VISUAL_INPUTS_PER_SESSION else MAX_VISUAL_INPUTS_PER_SESSION

    private fun connectOrReconnect() {
        if (!session.active.get()) return
        val config = session.tokenConfig ?: return
        if (GeminiLiveSessionPolicy.requiresExplicitRestart(config.freeTier, config.economy) && session.meteredConnectionAttempted.get()) {
            Log.i(TAG, "Prevented repeat Free/Economy socket connection without new user request")
            return
        }
        if (System.currentTimeMillis() >= config.expiresAtMs) {
            session.active.set(false)
            listener.onAnnouncement(GeminiLiveAnnouncement.SESSION_ENDED)
            setState(GeminiLiveState.ERROR, "Live session expired. Start a new session.")
            return
        }
        if (!hasInternet()) {
            setState(GeminiLiveState.RECONNECTING, "Waiting for network")
            return
        }

        session.setupComplete.set(false)
        clearDelayedAudio()
        socket?.cancel()
        connectStage = STAGE_HANDSHAKE
        setState(
            if (session.reconnectAttempt == 0) GeminiLiveState.CONNECTING else GeminiLiveState.RECONNECTING,
            if (routeFallbackTried) "Connecting to Google (retry on the default network route)" else "Connecting to Google",
        )
        imageTurns.onConnecting()
        val request = GeminiLiveProtocol.buildConnectRequest(
            config,
            session.visionReportId,
            requestImageTurns = imageTurns.requestCapabilities,
        ) {
            com.fersaiyan.cyanbridge.ui.localization.AppLanguagePreferences.selected(appContext).languageTag
                .ifBlank { java.util.Locale.getDefault().toLanguageTag() }
        }
        if (GeminiLiveSessionPolicy.requiresExplicitRestart(config.freeTier, config.economy) &&
            !session.meteredConnectionAttempted.compareAndSet(false, true)
        ) {
            Log.i(TAG, "Blocked racing duplicate Free/Economy WebSocket attempt")
            return
        }
        // The glasses' Wi-Fi Direct link binds the whole process to a network without internet,
        // so the first attempt is opened on the internet network (InternetRoute). A stalled
        // attempt is retried once on the plain process route before giving up (see onStartStalled).
        val client = if (routeFallbackTried) systemHttp else internetHttp
        val webSocket = runCatching { client.newWebSocket(request, SocketListener(config)) }
            .getOrElse { error ->
                Log.e(TAG, "Live WebSocket could not be created", error)
                failStart(
                    GeminiLiveFailureReports.handshakeFailed(
                        model = config.model,
                        httpCode = null,
                        httpBody = null,
                        message = error.message ?: error::class.java.simpleName,
                        setupJson = lastSetupJson.takeIf { it.isNotBlank() },
                    ),
                )
                return
            }
        socket = webSocket
        armStartWatchdog(config, webSocket, STAGE_HANDSHAKE)
    }

    /**
     * Fails a start that makes no progress, so a stuck handshake or a silent server cannot leave the
     * notification on "Connecting to Google" forever. Stages: handshake (socket not open) and setup
     * (open, setup sent, no setupComplete).
     */
    private fun armStartWatchdog(config: LiveTokenConfig, webSocket: WebSocket, stage: String) {
        startWatchdogJob?.cancel()
        val timeoutMs = if (stage == STAGE_HANDSHAKE) HANDSHAKE_TIMEOUT_MS else SETUP_TIMEOUT_MS
        startWatchdogJob = scope.launch {
            delay(timeoutMs)
            if (socket === webSocket && session.active.get() && !session.setupComplete.get()) {
                onStartStalled(config, webSocket, stage, timeoutMs)
            }
        }
    }

    private fun onStartStalled(config: LiveTokenConfig, webSocket: WebSocket, stage: String, timeoutMs: Long) {
        Log.w(TAG, "Live start stalled stage=$stage after ${timeoutMs} ms model=${config.model} setup=${lastSetupJson.length} chars")
        runCatching { webSocket.cancel() }
        if (socket === webSocket) socket = null
        session.setupComplete.set(false)
        when {
            // Nothing opened: the route may be the problem (a bound glasses network with no internet).
            stage == STAGE_HANDSHAKE && !routeFallbackTried -> {
                routeFallbackTried = true
                Log.i(TAG, "Retrying the Live handshake on the process default route")
                connectOrReconnect()
            }
            // The socket opened but the server did not accept the setup: try the minimal setup once.
            setupProfile == GeminiLiveProtocol.SetupProfile.FULL && !setupFallbackTried -> {
                retryWithMinimalSetup("setup timeout after ${timeoutMs} ms")
            }
            else -> failStart(
                GeminiLiveFailureReports.setupTimeout(
                    model = config.model,
                    profile = setupProfile,
                    attempts = preSetupFailures + 1,
                    setupJson = lastSetupJson.takeIf { it.isNotBlank() },
                    timeoutMs = timeoutMs,
                    handshakeStage = stage == STAGE_HANDSHAKE,
                ),
            )
        }
    }

    /** One retry of the same session with only the fields every Live model accepts. */
    private fun retryWithMinimalSetup(reason: String) {
        if (!session.active.get()) return
        setupFallbackTried = true
        setupProfile = GeminiLiveProtocol.SetupProfile.MINIMAL
        preSetupFailures++
        Log.i(TAG, "Retrying the Live setup with the minimal profile: $reason")
        reconnectJob?.cancel()
        connectOrReconnect()
    }

    /** Ends the start with a report the service can show and speak. */
    private fun failStart(report: GeminiLiveFailureReport) {
        startWatchdogJob?.cancel()
        startWatchdogJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        session.setupComplete.set(false)
        session.active.set(false)
        GeminiLiveFailureReports.last = report
        Log.w(TAG, "Live start failed: ${report.headline}")
        listener.onSessionFailure(report)
        setState(GeminiLiveState.ERROR, report.headline)
    }

    private inner class SocketListener(private val config: LiveTokenConfig) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!session.active.get()) {
                webSocket.close(1000, "stopped")
                return
            }
            // A socket that a retry already replaced must not take the session back over (its setup
            // would then be sent on a cancelled socket and fail the start for nothing).
            val current = socket
            if (current != null && current !== webSocket) {
                Log.i(TAG, "Ignoring the open of a replaced Live socket")
                runCatching { webSocket.close(1000, "replaced") }
                return
            }
            socket = webSocket
            session.reconnectAttempt = 0
            connectStage = STAGE_SETUP
            sendSetup(webSocket, config)
            if (!GeminiLiveSessionPolicy.requiresExplicitRestart(config.freeTier, config.economy)) scheduleSessionResumption(webSocket)
            setState(GeminiLiveState.CONNECTING, "Connected; waiting for Gemini setup")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleServerMessage(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            // Google's direct endpoint can send UTF-8 JSON in binary frames.
            // The free proxy converts these to text, which hid this missing callback.
            handleServerMessage(bytes.utf8())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Log.w(TAG, "Gemini Live socket closing code=$code reason=$reason")
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            val wasSetupComplete = session.setupComplete.get()
            val listeningDurationMs = session.listeningDurationMs(System.currentTimeMillis())
            // A close of a socket that was already replaced by a retry must not decide the session.
            val isCurrentSocket = socket === webSocket
            Log.w(TAG, "Gemini Live socket closed code=$code reason=$reason active=${session.active.get()} setupComplete=$wasSetupComplete")
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.warn(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.LIVE, "socket closed",
                mapOf("code" to code.toString(), "reason" to reason.take(120), "setup_complete" to wasSetupComplete.toString(),
                    "listening_ms" to listeningDurationMs.toString()),
            )
            // A late close of a replaced socket must not reset the new connection's capabilities.
            if ((socket === webSocket || socket == null) && imageTurns.onSocketClosed(code, reason)) {
                Log.w(TAG, "Live server refused a photo+question turn; using frame + wait + text from now on")
            }
            if (socket === webSocket) socket = null
            // A socket that was already replaced by a retry must not decide the session, or the
            // reconnect it schedules would cancel the retry that is already running.
            if (!isCurrentSocket && socket != null) {
                Log.i(TAG, "Ignoring the close of a replaced Live socket code=$code")
                return
            }
            session.setupComplete.set(false)
            if (isCurrentSocket && !wasSetupComplete && onStartFailure(config, code, reason, httpCode = null, httpBody = null)) return
            if (failedBeforeSetup(config, wasSetupComplete, "Gemini Live connection failed ($code). Please try again.")) return
            if (session.active.get() && GeminiLiveSessionPolicy.requiresExplicitRestart(config.freeTier, config.economy)) {
                Log.i(TAG, "Metered Live socket closed; a new connection requires a user action")
                stop()
                return
            }
            reconnectAfterDrop(config, wasSetupComplete, listeningDurationMs, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val wasSetupComplete = session.setupComplete.get()
            val listeningDurationMs = session.listeningDurationMs(System.currentTimeMillis())
            val currentSocket = socket === webSocket || socket == null
            if (socket === webSocket) socket = null
            // A socket that was already replaced by a retry must not decide the session.
            if (!currentSocket && socket != null) {
                Log.i(TAG, "Ignoring the failure of a replaced Live socket err=${t.message}")
                return
            }
            session.setupComplete.set(false)
            Log.w(TAG, "Gemini Live socket failed code=${response?.code} msg=${response?.message} err=${t.message}", t)
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.warn(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.LIVE, "socket failed",
                mapOf("http" to (response?.code?.toString() ?: "none"), "setup_complete" to wasSetupComplete.toString()), t,
            )
            if (currentSocket) imageTurns.onSocketClosed(null, t.message)
            // An HTTP status instead of an upgrade (400/401/403/404…) names the cause exactly.
            val responseBody = if (GeminiLiveSocketFailurePolicy.shouldReadBody(response?.code)) {
                try { response?.body?.string().orEmpty() } catch (_: Exception) { "" }
            } else ""
            when (val outcome = GeminiLiveSocketFailurePolicy.classify(config, response?.code, responseBody, t.message)) {
                is GeminiLiveSocketFailurePolicy.Outcome.FreeDailyLimit -> {
                    listener.onAnnouncement(GeminiLiveAnnouncement.FREE_DAILY_LIMIT_REACHED)
                    session.active.set(false)
                    setState(GeminiLiveState.ERROR, outcome.detail)
                    return
                }
                is GeminiLiveSocketFailurePolicy.Outcome.EconomyRejected -> {
                    stop()
                    setState(GeminiLiveState.ERROR, outcome.detail)
                    return
                }
                is GeminiLiveSocketFailurePolicy.Outcome.FreeQueued -> {
                    val queuedDetail = outcome.detail ?: localizedFreeQueueMessage()
                    session.active.set(false)
                    listener.onAnnouncement(GeminiLiveAnnouncement.FREE_BUSY)
                    setState(GeminiLiveState.ERROR, queuedDetail)
                    return
                }
                GeminiLiveSocketFailurePolicy.Outcome.Retryable -> Unit
            }
            if (currentSocket && !wasSetupComplete && onStartFailure(
                    config, closeCode = null, closeReason = t.message, httpCode = response?.code, httpBody = responseBody,
                )
            ) return
            if (failedBeforeSetup(config, wasSetupComplete, "Gemini Live connection failed. Please try again.")) return
            if (session.active.get() && GeminiLiveSessionPolicy.requiresExplicitRestart(config.freeTier, config.economy)) {
                Log.i(TAG, "Metered Live socket failed; not automatically starting another session")
                stop()
                setState(GeminiLiveState.ERROR, "Live disconnected. Start a new session manually to continue.")
                return
            }
            reconnectAfterDrop(config, wasSetupComplete, listeningDurationMs, t.message.orEmpty())
        }
    }

    /**
     * Decides what an ended start does before `setupComplete`: retry the minimal setup once for a
     * rejected setup, retry once on the other network route for a handshake that never opened, and
     * otherwise end the start with a report after [MAX_PRE_SETUP_ATTEMPTS] failures. Returns true
     * when the start was handled here (retried or failed) and the generic reconnect must not run.
     */
    private fun onStartFailure(
        config: LiveTokenConfig,
        closeCode: Int?,
        closeReason: String?,
        httpCode: Int?,
        httpBody: String?,
    ): Boolean {
        if (!session.active.get()) return false
        // 1) An HTTP refusal names the cause (key, model, quota): no retry can fix it.
        if (httpCode != null && httpCode in 400..599) {
            failStart(
                GeminiLiveFailureReports.handshakeFailed(
                    model = config.model,
                    httpCode = httpCode,
                    httpBody = httpBody,
                    message = closeReason,
                    setupJson = lastSetupJson.takeIf { it.isNotBlank() },
                ),
            )
            return true
        }
        // 2) Google rejected the setup itself (1007 invalid JSON, 1008 unsupported message, or an
        //    error frame): retry once with only the fields every Live model accepts.
        if (isSetupRejection(closeCode, closeReason)) {
            handleSetupRejection(config, closeCode, closeReason)
            return true
        }
        // 3) A socket that never opened may be stuck on the bound glasses network.
        if (connectStage == STAGE_HANDSHAKE && !routeFallbackTried) {
            routeFallbackTried = true
            preSetupFailures++
            Log.i(TAG, "Live handshake failed before opening; retrying on the process default route")
            reconnectJob?.cancel()
            connectOrReconnect()
            return true
        }
        // 4) Anything else: retry with backoff as before, but a start that keeps failing ends with a
        //    report instead of reconnecting forever.
        preSetupFailures++
        if (preSetupFailures >= MAX_PRE_SETUP_ATTEMPTS) {
            failStart(
                GeminiLiveFailureReports.handshakeFailed(
                    model = config.model,
                    httpCode = null,
                    httpBody = null,
                    message = closeReason,
                    setupJson = lastSetupJson.takeIf { it.isNotBlank() },
                ),
            )
            return true
        }
        return false
    }

    private fun isSetupRejection(code: Int?, reason: String?): Boolean {
        val text = reason.orEmpty()
        return code == 1007 || code == 1008 || code == 1003 ||
            text.contains("Invalid JSON payload", ignoreCase = true) ||
            text.contains("Cannot find field", ignoreCase = true) ||
            text.contains("invalid argument", ignoreCase = true) ||
            text.contains("Invalid message", ignoreCase = true) ||
            lastSetupError.isNotBlank()
    }

    private fun handleSetupRejection(config: LiveTokenConfig, closeCode: Int?, closeReason: String?) {
        Log.w(
            TAG,
            "Live setup rejected code=$closeCode reason=${closeReason.orEmpty().take(200)} error=${lastSetupError.take(400)}",
        )
        if (setupProfile == GeminiLiveProtocol.SetupProfile.FULL && !setupFallbackTried) {
            retryWithMinimalSetup("setup rejected (${closeCode ?: "error frame"})")
            return
        }
        failStart(
            GeminiLiveFailureReports.setupRejected(
                model = config.model,
                profile = setupProfile,
                attempts = preSetupFailures + 1,
                closeCode = closeCode,
                closeReason = closeReason,
                serverError = lastSetupError.takeIf { it.isNotBlank() },
                httpCode = null,
                httpBody = null,
                setupJson = lastSetupJson.takeIf { it.isNotBlank() },
            ),
        )
    }

    /** A private reservation that never reached setupComplete is released and not retried. */
    private fun failedBeforeSetup(config: LiveTokenConfig, wasSetupComplete: Boolean, detail: String): Boolean {
        if (wasSetupComplete || !session.active.get() || config.reservationId == "free-proxy" || config.reservationId == "direct") {
            return false
        }
        session.active.set(false)
        scope.launch {
            relay.releaseReservation(
                reservationId = config.reservationId,
                inputAudioMs = session.inputAudioMs,
                outputAudioMs = session.outputAudioMs,
                imageCount = session.visualInputCount,
            )
        }
        session.tokenConfig = null
        setState(GeminiLiveState.ERROR, detail)
        return true
    }

    private fun reconnectAfterDrop(config: LiveTokenConfig, wasSetupComplete: Boolean, listeningDurationMs: Long, reason: String) {
        if (!session.active.get()) return
        // A retry started by the start watchdog or a route fallback already owns the next socket.
        if (socket != null) {
            Log.i(TAG, "Not scheduling a reconnect: a Live socket is already open")
            return
        }
        val announcement = GeminiLiveReconnectAnnouncementPolicy.resolve(
            proxySession = config.reservationId == "free-proxy",
            freeTier = config.freeTier,
            setupCompleted = wasSetupComplete,
            listeningDurationMs = listeningDurationMs,
            reason = reason,
        )
        announcement?.let(listener::onAnnouncement)
        scheduleReconnect(GeminiLiveReconnectAnnouncementPolicy.detail(announcement))
    }

    private fun localizedFreeQueueMessage(): String {
        val tag = runCatching {
            com.fersaiyan.cyanbridge.ui.localization.AppLanguagePreferences.selected(appContext).languageTag
                .ifBlank { java.util.Locale.getDefault().toLanguageTag() }
        }.getOrDefault("en")
        return GeminiLiveSocketFailurePolicy.freeQueueMessage(tag)
    }

    private fun sendSetup(webSocket: WebSocket, config: LiveTokenConfig) {
        val setup = GeminiLiveProtocol.buildSetup(
            config = config,
            sessionResumptionHandle = session.sessionResumptionHandle,
            language = session.language,
            imagePrompt = session.imagePrompt,
            systemPrompt = session.systemPrompt,
            profile = setupProfile,
            storedSystemPrompt = { ProSubscriptionAiPrefs.getSystemPrompt(appContext) },
            tools = sessionTools,
        )
        // Do not log the user-provided system instruction or session-resumption handle.
        Log.i(TAG, "Sending Live setup model=${config.model} serverProvided=${setup.serverProvided} profile=$setupProfile resuming=${!session.sessionResumptionHandle.isNullOrBlank()}")
        lastSetupJson = setup.json.take(GeminiLiveFailureReport.MAX_DETAIL_CHARS)
        // A setup that cannot be sent ends the start with a report; it used to throw on the socket
        // thread and take the process down with it.
        if (!webSocket.send(setup.json)) {
            failStart(
                GeminiLiveFailureReports.handshakeFailed(
                    model = config.model,
                    httpCode = null,
                    httpBody = null,
                    message = "setup could not be sent",
                    setupJson = lastSetupJson,
                ),
            )
            return
        }
        armStartWatchdog(config, webSocket, STAGE_SETUP)
    }

    private fun handleServerMessage(raw: String) {
        // Server messages carry transcripts and answers: log their size and top-level keys only.
        Log.d(TAG, "Live server message chars=${raw.length}")
        val events = GeminiLiveProtocol.parseServerMessage(raw) ?: run {
            Log.w(TAG, "Ignoring malformed Gemini Live message chars=${raw.length}")
            return
        }
        for (event in events) {
            when (event) {
                is GeminiLiveServerEvent.Error -> {
                    if (!session.setupComplete.get()) {
                        // The server rejected the setup before the session ever ran: keep its own
                        // words and let the start fallback decide (minimal setup, then a report).
                        lastSetupError = event.raw.ifBlank { event.message }
                        session.tokenConfig?.let { handleSetupRejection(it, closeCode = null, closeReason = event.message) }
                        return
                    }
                    if (!event.quotaExhausted) listener.onAnnouncement(GeminiLiveAnnouncement.GENERIC_FAILURE)
                    stop()
                    val detail = if (event.quotaExhausted)
                        "Live quota exhausted. Please wait for quota reset or upgrade."
                    else "Gemini Live session failed. Please try again."
                    setState(GeminiLiveState.ERROR, detail)
                }
                GeminiLiveServerEvent.SetupComplete -> if (session.setupComplete.compareAndSet(false, true)) onSetupComplete()
                is GeminiLiveServerEvent.SessionResumptionUpdate -> session.sessionResumptionHandle = event.newHandle
                is GeminiLiveServerEvent.GoAway -> Log.i(TAG, "Gemini Live goAway received; timeLeft=${event.timeLeft}")
                // Google-recommended metering: usageMetadata is the billed tokens for this turn
                // (includes re-billed sliding window). Forward it for server-side quota debit.
                is GeminiLiveServerEvent.UsageMetadata -> handleUsageMetadata(event.usage)
                is GeminiLiveServerEvent.Transcription -> {
                    if (!event.input) imageTurns.onModelResponse()
                    listener.onTranscription(event.input, event.text)
                }
                GeminiLiveServerEvent.Interrupted -> onServerInterrupted()
                is GeminiLiveServerEvent.ModelAudio -> {
                    imageTurns.onModelResponse()
                    playPcm(event.pcm)
                }
                is GeminiLiveServerEvent.ProxyCapabilities -> {
                    imageTurns.onCapabilities(event)
                    Log.i(TAG, "Live proxy accepts photo+question turns=${event.clientImageTurns} maxImageBytes=${event.maxImageBytes}")
                }
                is GeminiLiveServerEvent.ToolCall -> {
                    Log.i(TAG, "Live tool call name=${event.name}")
                    listener.onToolCall(event.id, event.name, event.args)
                }
                is GeminiLiveServerEvent.ToolCallCancellation -> Log.i(TAG, "Live tool calls cancelled count=${event.ids.size}")
                GeminiLiveServerEvent.TurnComplete -> if (session.active.get()) {
                    finishModelPlayback()
                    listener.onModelTurnComplete()
                    setState(GeminiLiveState.LISTENING, "Gemini Live is listening")
                    reportTurnUsageIfNeeded()
                }
            }
        }
        // If message had only usageMetadata and no serverContent, billing already happened via handleUsageMetadata
    }

    private fun onSetupComplete() {
        startWatchdogJob?.cancel()
        startWatchdogJob = null
        connectStage = STAGE_LIVE
        session.socketListeningStartedAtMs = System.currentTimeMillis()
        session.tokenConfig?.takeIf { it.freeTier || it.economy }?.let { config ->
            // The proxy/economy route can debit a daily allowance. Do not silently renew.
            if (meteredSessionLimitJob == null) {
                meteredSessionLimitJob = scope.launch {
                    delay(GeminiLiveSessionPolicy.METERED_SESSION_LIMIT_MS)
                    if (session.active.get()) {
                        Log.i(TAG, "Free/Economy Live reached five-minute limit; stopping without renewal")
                        listener.onAnnouncement(GeminiLiveAnnouncement.SESSION_ENDED)
                        stop()
                    }
                }
                Log.i(TAG, "Metered Live five-minute cap armed")
            }
        }
        startCapture()
        setState(GeminiLiveState.LISTENING, "Gemini Live is listening")
        listener.onSetupComplete()
    }

    private fun onServerInterrupted() {
        // A server interruption alone is not enough to refresh vision: it can be
        // caused by noise/echo. Require simultaneous local energy evidence so barge-in
        // speech still gets a fresh image without reintroducing spontaneous captures.
        val locallyConfirmedSpeech = session.speechActive.get()
        audio.interruptPlayback()
        finishModelPlayback()
        if (locallyConfirmedSpeech) listener.onUserSpeechActivity(true)
        listener.onInterrupted()
        // Interrupted still ends a turn — bill the partial turn via usageMetadata if present,
        // otherwise via audio ms delta.
        reportTurnUsageIfNeeded()
    }

    private fun handleUsageMetadata(usage: JSONObject) {
        if (!session.acceptUsageMetadata(usage)) return
        reportLiveUsage(usageMetadata = usage, deltaInputMs = 0, deltaOutputMs = 0, deltaImages = 0)
    }

    private fun reportTurnUsageIfNeeded() {
        val usage = session.pendingTurnUsage() ?: return
        // If we just billed via usageMetadata for this turn, lastUsageTotalTokens will have been updated
        // and delta will be small; we still report delta as fallback but server will deduplicate via max logic.
        reportLiveUsage(usageMetadata = null, deltaInputMs = usage.deltaInputMs, deltaOutputMs = usage.deltaOutputMs, deltaImages = usage.deltaImages)
        session.markTurnBilled()
    }

    private fun reportLiveUsage(usageMetadata: JSONObject?, deltaInputMs: Long, deltaOutputMs: Long, deltaImages: Int) {
        val cfg = session.tokenConfig ?: return
        if (cfg.reservationId == "free-proxy" || cfg.reservationId == "direct") return
        relay.reportUsage(cfg, usageMetadata, deltaInputMs, deltaOutputMs, deltaImages) {
            session.active.set(false)
            setState(GeminiLiveState.ERROR, "Live quota exhausted. Please wait for quota reset or upgrade.")
            stop()
        }
    }

    private fun startCapture() {
        if (!session.setupComplete.get()) return
        if (!audio.hasRecordPermission()) {
            setState(GeminiLiveState.ERROR, "Microphone permission is required")
            return
        }
        if (!audio.captureEnabled.compareAndSet(false, true)) return
        audio.requestAudioFocus()
        if (!audio.microphoneAvailable) {
            // A spoken prompt owns the microphone; capture starts when it hands it back.
            audio.captureEnabled.set(false)
            Log.i(TAG, "Live capture waiting for the microphone")
            return
        }
        if (audio.usesVendorPcmInput()) {
            audio.startMentraInput(::offerMentraPcm)
            return
        }
        audio.startPhoneInput(keepRunning = { session.active.get() && session.setupComplete.get() }, onPcm = ::sendPcm)
    }

    private fun pauseCapture() {
        val wasCapturing = audio.captureEnabled.getAndSet(false)
        audio.stopMentraInput()
        speechDetector.reset()
        session.speechActive.set(false)
        audio.stopPhoneInput()

        flushDelayedAudio()

        // With automatic VAD enabled, Gemini asks clients to explicitly flush cached audio when
        // a stream is actually paused (background/audio-focus). This is not used as per-turn VAD.
        if (wasCapturing && session.active.get() && session.setupComplete.get() && socket != null) {
            sendAudioStreamEnd()
        }
    }

    private fun resumeCapture() {
        if (session.active.get() && session.setupComplete.get() && socket != null && session.state == GeminiLiveState.LISTENING) {
            startCapture()
        }
    }

    private fun stopCapture() = pauseCapture()

    private fun sendAudioStreamEnd() {
        socket?.send(GeminiLiveProtocol.buildAudioStreamEnd())
    }

    private fun sendPcm(bytes: ByteArray) {
        if (!session.setupComplete.get() || bytes.isEmpty()) return
        // The local detector schedules visual refreshes only. Gemini's server-side VAD must
        // receive the continuous stream so quiet speech and natural pauses are not discarded.
        speechDetector.offerPcm16Le(bytes)
        visualAudioHold.offer(bytes, isSpeaking = { session.speechActive.get() }, send = ::sendAudioPacket)
    }

    private fun flushDelayedAudio() {
        visualAudioHold.flush(isLive = { session.isLive }, send = ::sendAudioPacket)
    }

    private fun clearDelayedAudio() {
        visualHoldTimeoutJob?.cancel()
        visualHoldTimeoutJob = null
        visualAudioHold.clear()
    }

    private fun sendAudioPacket(bytes: ByteArray) {
        if (sendRealtimeBlob(GeminiLiveProtocol.REALTIME_AUDIO_FIELD, GeminiLiveProtocol.INPUT_AUDIO_MIME_TYPE, bytes)) {
            session.addInputAudioBytes(bytes.size)
        }
    }

    private fun sendRealtimeBlob(field: String, mimeType: String, bytes: ByteArray): Boolean =
        socket?.send(GeminiLiveProtocol.buildRealtimeBlob(field, mimeType, bytes)) == true

    private fun playPcm(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (session.modelSpeaking.compareAndSet(false, true)) {
            listener.onModelOutputStarted()
            val wasUserSpeaking = session.speechActive.getAndSet(false)
            speechDetector.reset()
            if (wasUserSpeaking) listener.onUserSpeechActivity(false)
        }
        audio.play(bytes, onWritten = session::addOutputAudioBytes)
    }

    private fun finishModelPlayback() {
        if (!session.modelSpeaking.getAndSet(false)) return
        audio.setMentraOwnAudioPlaying(false)
        speechDetector.reset()
        session.speechActive.set(false)
    }

    private fun scheduleReconnect(detail: String? = null) {
        if (reconnectJob?.isActive == true) return
        pauseCapture()
        reconnectJob = scope.launch {
            session.reconnectAttempt++
            val delayMs = (1_000L shl (session.reconnectAttempt - 1).coerceAtMost(4)).coerceAtMost(15_000L)
            setState(GeminiLiveState.RECONNECTING, detail ?: "Reconnecting in ${delayMs / 1000}s")
            delay(delayMs)
            connectOrReconnect()
        }
    }

    /**
     * Ephemeral tokens are single-use for new sessions. Google permits reconnecting with the
     * same token only when the server-issued resumption handle is used before 10 minutes.
     */
    private fun scheduleSessionResumption(webSocket: WebSocket) {
        sessionResumptionJob?.cancel()
        sessionResumptionJob = scope.launch {
            delay(SESSION_RESUMPTION_RECONNECT_MS)
            if (!session.active.get() || socket !== webSocket) return@launch
            if (session.sessionResumptionHandle.isNullOrBlank()) {
                stop()
                setState(GeminiLiveState.ERROR, "Live session renewal was unavailable. Start a new session.")
                return@launch
            }
            webSocket.close(1000, "session_resumption")
        }
    }

    private fun hasInternet(): Boolean = connectivity.activeNetwork?.let { network ->
        connectivity.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } == true

    private fun notifyRouteChange() {
        if (session.active.get() && session.state == GeminiLiveState.LISTENING) {
            setState(GeminiLiveState.LISTENING, "Audio route changed")
        }
    }

    private fun setState(next: GeminiLiveState, detail: String) {
        session.state = next
        Log.i(TAG, "state=$next detail=$detail")
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.record(
            if (next == GeminiLiveState.ERROR) com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticLevel.ERROR
            else com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticLevel.INFO,
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.LIVE, "state $next", mapOf("detail" to detail.take(160)),
        )
        listener.onStateChanged(next, detail)
    }

    private companion object {
        const val TAG = "GeminiLiveClient"
        const val SESSION_RESUMPTION_RECONNECT_MS = 9 * 60 * 1000L

        /** Where a start currently is, for the watchdog and the failure report. */
        const val STAGE_HANDSHAKE = "handshake"
        const val STAGE_SETUP = "setup"
        const val STAGE_LIVE = "live"

        /** A WebSocket that has not opened in this long is stuck (bound network, dead route). */
        const val HANDSHAKE_TIMEOUT_MS = 20_000L

        /** A socket that opened but never answered the setup is not going to answer. */
        const val SETUP_TIMEOUT_MS = 25_000L

        /** Consecutive failures before the session ever ran: end the start with a report. */
        const val MAX_PRE_SETUP_ATTEMPTS = 3

        const val MAX_VISUAL_INPUTS_PER_SESSION = 540 // At most 1 FPS over the 9-minute resumption window.
        /** The Free/Economy proxy closes the session after its tenth image. */
        const val FREE_VISUAL_INPUTS_PER_SESSION = 10
        /** Longest a turn waits for its fresh image ([deferAudioForVisualContext]). */
        const val VISUAL_HOLD_TIMEOUT_MS = 6_000L
        /** Time for a realtime photo frame to reach the model before its question (video is sampled at <= 1 frame/s). */
        const val IMAGE_INGEST_WAIT_MS = 1_500L
    }
}
