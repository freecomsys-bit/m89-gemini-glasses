package com.parkjunuk.m89assistant.live

import android.content.Context
import android.util.Log
import com.parkjunuk.m89assistant.ble.GlassesManager
import com.parkjunuk.m89assistant.prefs.AppPrefs
import com.parkjunuk.m89assistant.prefs.AssistantMode
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One place that ties the Live session, the glasses and what the screen shows.
 *
 * The Activity, the foreground service and the auto-photo path all go through here, so a session
 * started for "지금 보는 것 물어보기" is the same session the mic button later stops.
 */
object LiveController : LiveSession.Listener {
    data class TranscriptLine(val input: Boolean, val text: String, val atMillis: Long)

    data class UiState(
        val live: LiveSession.State = LiveSession.State.IDLE,
        val detail: String = "",
        val error: String? = null,
        val transcript: List<TranscriptLine> = emptyList(),
        val speaking: Boolean = false,
        val capturingPhoto: Boolean = false,
        val lastPhotoPath: String? = null,
        val lastPhotoAtMillis: Long = 0L,
        val mode: AssistantMode = AssistantMode.GENERAL,
        /** True while the precise REST vision model is working on the last photo. */
        val analyzing: Boolean = false,
        val analysis: String? = null,
        val analysisModel: String? = null,
        val analysisError: String? = null,
    )

    private const val TAG = "LiveController"
    private const val MAX_TRANSCRIPT_LINES = 40
    private const val AUTO_PHOTO_MIN_INTERVAL_MS = 8_000L

    /** A photo younger than this is handed to a new session as context; older is not trusted. */
    private const val PRIME_PHOTO_MAX_AGE_MS = 120_000L

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var appContext: Context? = null
    private var session: LiveSession? = null
    private var lastAutoPhotoAt = 0L
    /** The photo already handed to the running session as context, so it is not sent twice. */
    private var primedPhotoPath: String? = null
    /** The glasses take one photo at a time: 📸, 정밀 분석 and the AI's take_photo all queue here. */
    private val captureLock = Mutex()

    fun init(context: Context) {
        runCatching {
            if (appContext == null) {
                val app = context.applicationContext
                appContext = app
                _state.update { it.copy(mode = AppPrefs.get(app).mode, lastPhotoPath = AppPrefs.get(app).lastPhotoPath) }
            }
        }.onFailure { Log.w(TAG, "init failed: ${it.message}") }
    }

    private fun context(): Context? = appContext

    private fun prefs(): AppPrefs? = appContext?.let(AppPrefs::get)

    /** Starts (or keeps) the session; the caller has already put the foreground service up. */
    fun beginSession() {
        val app = context() ?: return
        val current = session
        if (current != null &&
            current.state != LiveSession.State.ERROR &&
            current.state != LiveSession.State.IDLE
        ) {
            return
        }
        current?.stop()
        val prefs = AppPrefs.get(app)
        val newSession: LiveSession = when (prefs.aiEngine) {
            com.parkjunuk.m89assistant.prefs.AiEngine.OPENAI ->
                OpenAiRealtimeSession(app, prefs, this)
            com.parkjunuk.m89assistant.prefs.AiEngine.GEMINI ->
                GeminiLiveSession(app, prefs, this)
        }
        session = newSession
        newSession.start()
    }

    fun endSession() {
        session?.stop()
        session = null
        primedPhotoPath = null
        _state.update { it.copy(live = LiveSession.State.IDLE, detail = "", speaking = false) }
    }

    fun requestStop() {
        context()?.let(LiveService::stop)
        endSession()
    }

    /** The mic button: start listening, or stop everything. */
    fun toggle() {
        runCatching {
            if (state.value.live == LiveSession.State.IDLE || state.value.live == LiveSession.State.ERROR) {
                context()?.let(LiveService::start)
            } else {
                requestStop()
            }
        }.onFailure { error ->
            Log.w(TAG, "toggle failed: ${error.message}")
            _state.update { state -> state.copy(error = "실시간 대화를 시작하지 못했습니다: ${error.message}") }
        }
    }

    /** 📸: take one glasses photo and ask the model about it. */
    fun askPhoto(question: String? = null) {
        runCatching { askPhotoInternal(question) }.onFailure { error ->
            Log.w(TAG, "askPhoto failed: ${error.message}")
            _state.update { state ->
                state.copy(capturingPhoto = false, error = "사진 촬영을 시작하지 못했습니다: ${error.message}")
            }
        }
    }

    private fun askPhotoInternal(question: String?) {
        val app = context() ?: return
        if (state.value.capturingPhoto) return
        if (session == null) {
            // The photo needs a session to answer in; start it while the shutter runs.
            LiveService.start(app)
        }
        scope.launch {
            try {
                val jpeg = captureAndSave(app)
                val mode = prefs()?.mode ?: AssistantMode.GENERAL
                var target = session
                if (target == null) {
                    // The foreground service may not have opened the session yet; give it a moment
                    // instead of dropping the photo that was just taken.
                    LiveService.start(app)
                    repeat(6) {
                        if (session == null) delay(500)
                    }
                    target = session
                }
                target?.askAboutPhoto(jpeg, question ?: mode.imagePrompt())
                    ?: run {
                        _state.update { it.copy(error = "Live 세션이 준비되지 않았습니다. AI 대화를 다시 시작해 주세요.") }
                    }
            } catch (error: Exception) {
                Log.w(TAG, "photo question failed: ${error.message}")
                _state.update {
                    it.copy(capturingPhoto = false, error = error.message ?: "사진 촬영에 실패했습니다")
                }
            }
        }
    }

    /**
     * The AI's `take_photo` tool call: one glasses photo, shown in the preview as usual and handed
     * to the session, which answers the call with it. A failed capture hands back `null` so the
     * model can say it could not see instead of describing a picture it never got.
     */
    override fun onPhotoRequested(onPhoto: (ByteArray?) -> Unit) {
        val app = context()
        if (app == null) {
            onPhoto(null)
            return
        }
        scope.launch {
            val jpeg = runCatching { captureAndSave(app) }
                .onFailure { error -> Log.w(TAG, "AI photo request failed: ${error.message}") }
                .getOrNull()
            onPhoto(jpeg)
        }
    }

    /**
     * Takes one glasses photo and saves it, so every capture path (📸, the AI tool call) updates the
     * same "최근 안경 사진" preview and the same 촬영 중 flag.
     */
    private suspend fun captureAndSave(app: Context): ByteArray = captureLock.withLock {
        _state.update { it.copy(capturingPhoto = true, error = null) }
        try {
            val jpeg = GlassesManager.get(app).capturePhotoForAi()
            val path = savePhoto(app, jpeg)
            _state.update {
                it.copy(
                    capturingPhoto = false,
                    lastPhotoPath = path,
                    lastPhotoAtMillis = System.currentTimeMillis(),
                )
            }
            jpeg
        } finally {
            _state.update { it.copy(capturingPhoto = false) }
        }
    }

    /**
     * 🔍 정밀 사진 분석: one glasses photo to a full vision model over REST, shown large and read
     * aloud. It is deliberately separate from the realtime session, so a running Live session is
     * stopped first — the TTS answer would otherwise be picked up by the Live microphone.
     */
    fun analyzePhoto() {
        runCatching { analyzePhotoInternal() }.onFailure { error ->
            Log.w(TAG, "analyzePhoto failed: ${error.message}")
            _state.update { state ->
                state.copy(capturingPhoto = false, analyzing = false, analysisError = "분석을 시작하지 못했습니다: ${error.message}")
            }
        }
    }

    private fun analyzePhotoInternal() {
        val app = context() ?: return
        if (state.value.capturingPhoto || state.value.analyzing) return
        if (state.value.live != LiveSession.State.IDLE) requestStop()
        TtsSpeaker.stop()
        _state.update {
            it.copy(
                capturingPhoto = true,
                analyzing = true,
                analysis = null,
                analysisModel = null,
                analysisError = null,
                error = null,
            )
        }
        scope.launch {
            try {
                val jpeg = captureLock.withLock { GlassesManager.get(app).capturePhotoForAi() }
                val path = savePhoto(app, jpeg)
                _state.update {
                    it.copy(capturingPhoto = false, lastPhotoPath = path, lastPhotoAtMillis = System.currentTimeMillis())
                }
                val mode = prefs()?.mode ?: AssistantMode.GENERAL
                val current = prefs() ?: return@launch
                val result = VisionAnalyzer.analyze(current, jpeg, mode.analysisPrompt())
                if (result.ok) {
                    _state.update {
                        it.copy(analyzing = false, analysis = result.text, analysisModel = result.model)
                    }
                    TtsSpeaker.speak(app, result.text)
                } else {
                    _state.update { it.copy(analyzing = false, analysisError = result.error ?: "분석에 실패했습니다") }
                }
            } catch (error: Exception) {
                Log.w(TAG, "precise analysis failed: ${error.message}")
                _state.update {
                    it.copy(
                        capturingPhoto = false,
                        analyzing = false,
                        analysisError = error.message ?: "사진 촬영에 실패했습니다",
                    )
                }
            }
        }
    }

    /** Reads the last analysis again. */
    fun repeatAnalysis() {
        runCatching {
            val app = context() ?: return
            state.value.analysis?.let { TtsSpeaker.speak(app, it) }
        }.onFailure { Log.w(TAG, "repeatAnalysis failed: ${it.message}") }
    }

    fun dismissAnalysis() {
        runCatching {
            TtsSpeaker.stop()
            _state.update { it.copy(analysis = null, analysisModel = null, analysisError = null) }
        }
    }

    fun switchMode(mode: AssistantMode) {
        runCatching {
            appContext?.let { AppPrefs.get(it).mode = mode }
            _state.update { it.copy(mode = mode) }
            if (state.value.live == LiveSession.State.READY) {
                session?.sendText("[모드 변경] ${mode.instruction()}")
            }
        }.onFailure { error ->
            Log.w(TAG, "switchMode failed: ${error.message}")
            _state.update { state -> state.copy(mode = mode) }
        }
    }

    fun sendTyped(text: String) {
        session?.sendText(text) ?: run {
            context()?.let(LiveService::start)
            _state.update { it.copy(error = "세션을 여는 중입니다. 잠시 뒤 다시 시도하세요.") }
        }
    }

    fun clearError() = _state.update { it.copy(error = null) }

    fun refreshMode() {
        val mode = prefs()?.mode ?: return
        _state.update { it.copy(mode = mode) }
    }

    // ── GeminiLiveSession.Listener ───────────────────────────────────────────

    override fun onState(state: LiveSession.State, detail: String) {
        _state.update { it.copy(live = state, detail = detail) }
    }

    override fun onTranscript(input: Boolean, text: String) {
        val line = TranscriptLine(input, text, System.currentTimeMillis())
        _state.update { it.copy(transcript = (it.transcript + line).takeLast(MAX_TRANSCRIPT_LINES)) }
    }

    override fun onSpeechStart() {
        val app = context() ?: return
        val prefs = AppPrefs.get(app)
        if (!prefs.autoPhotoOnSpeech) return
        val now = System.currentTimeMillis()
        if (now - lastAutoPhotoAt < AUTO_PHOTO_MIN_INTERVAL_MS) return
        if (state.value.capturingPhoto) return
        if (!GlassesManager.get(app).isConnected()) return
        lastAutoPhotoAt = now
        askPhoto()
    }

    /** The session asks this before answering, to wait for a photo that is still being taken. */
    override fun isPhotoPending(): Boolean = state.value.capturingPhoto

    override fun onError(message: String) {
        _state.update { it.copy(error = message, speaking = false) }
    }

    override fun onSetupComplete() {
        _state.update { it.copy(error = null) }
        primeRecentPhoto()
    }

    /**
     * Hands the photo that was just taken to a session that has only now become ready.
     *
     * "📸 → AI 대화" otherwise starts a second four-second capture while the picture the user meant
     * is already on disk. The photo goes in as context only, so nothing is spoken until they ask.
     */
    private fun primeRecentPhoto() {
        val app = context() ?: return
        val path = state.value.lastPhotoPath ?: return
        if (path == primedPhotoPath) return
        val file = File(path)
        if (!file.exists()) return
        val age = System.currentTimeMillis() - file.lastModified()
        if (age !in 1_000L..PRIME_PHOTO_MAX_AGE_MS) return
        val target = session ?: return
        primedPhotoPath = path
        scope.launch {
            val jpeg = runCatching { file.readBytes() }.getOrNull() ?: return@launch
            target.primePhoto(
                jpeg,
                "사용자가 방금 안경으로 찍은 사진이다(질문이 아직 없다). 사진에 대해 물으면 이것을 먼저 본다. " +
                    "지금 화면과 조금 다를 수 있다는 점은 감안한다.",
            )
        }
    }

    private fun savePhoto(context: Context, jpeg: ByteArray): String {
        val dir = File(context.filesDir, "photos").apply { mkdirs() }
        val file = File(dir, "glasses-${System.currentTimeMillis()}.jpg")
        runCatching { file.writeBytes(jpeg) }
        // Keep only the last dozen photos so the app stays small.
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(12)?.forEach { it.delete() }
        AppPrefs.get(context).lastPhotoPath = file.absolutePath
        return file.absolutePath
    }
}
