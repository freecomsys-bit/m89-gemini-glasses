package com.parkjunuk.eartranslator.live

import android.content.Context
import android.media.AudioManager
import android.util.Log
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.parkjunuk.eartranslator.lens.LensEngineKind
import com.parkjunuk.eartranslator.lens.LensFrame
import com.parkjunuk.eartranslator.lens.LensModelState
import com.parkjunuk.eartranslator.lens.LensSession
import com.parkjunuk.eartranslator.lens.LensSource
import com.parkjunuk.eartranslator.prefs.AiEngine
import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.EarPrefs
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import com.parkjunuk.eartranslator.prefs.OneTouchMode
import com.parkjunuk.eartranslator.prefs.PartnerLanguage
import com.parkjunuk.eartranslator.prefs.SituationPreset

/**
 * The single screen's whole state: the continuous interpreter, the subtitle history, and the
 * push-to-talk translation of my own Korean.
 *
 * 1.0.2 adds the AI 비서 mode: the same session, key, engine and voice, with the assistant
 * instruction instead of the interpreter one and the Korean-echo caption filter switched off.
 * Switching mode restarts the live session, because the instruction is part of it.
 *
 * 1.0.4 adds 👥 동시대화통역: two people, one earbud each, so the state carries the language of
 * each ear ([UiState.leftLanguage], [UiState.rightLanguage]) and a change of either restarts the session
 * for the same reason — the two languages are half of the session's instruction.
 *
 * One live session exists at a time ([GeminiInterpreterSession] or [OpenAiInterpreterSession],
 * chosen by the settings). Changing the language pair restarts it, because the language is part of
 * the session's instruction; changing the voice does the same. Nothing here posts, speaks in the
 * user's name, or spends money beyond the API calls the user started.
 */
object InterpreterController : InterpreterSession.Listener {
    data class Caption(val original: String, val translation: String, val at: Long)

    enum class Phase { IDLE, CONNECTING, LISTENING, ERROR }

    data class UiState(
        val phase: Phase = Phase.IDLE,
        val status: String = "꺼짐",
        val running: Boolean = false,
        val engine: AiEngine = AiEngine.GEMINI,
        val mode: AssistantMode = AssistantMode.INTERPRET,
        val listen: ListenLanguage = ListenLanguage.AUTO,
        val myTarget: PartnerLanguage = PartnerLanguage.JAPANESE,
        /** 👥 동시대화통역: the language of the person wearing the LEFT earbud. */
        val leftLanguage: ConversationLanguage = ConversationLanguage.KOREAN,
        /** 👥 동시대화통역: the language of the person wearing the RIGHT earbud. */
        val rightLanguage: ConversationLanguage = ConversationLanguage.ENGLISH,
        /** 1.0.23: 👥 동시대화통역 runs the 🧱 3단 mode (true, the default) or the live session. */
        val pipeline: Boolean = true,
        /** 1.0.12: where the conversation is happening — 여행·공항 / 식당·카페 / 쇼핑·면세. */
        val situation: SituationPreset = SituationPreset.GENERAL,
        val original: String = "",
        val translation: String = "",
        val history: List<Caption> = emptyList(),
        val error: String? = null,
        val pttRecording: Boolean = false,
        val pttBusy: Boolean = false,
        val pttOriginal: String? = null,
        val pttTranslation: String? = null,
        val micLevel: Float = 0f,
        /** Which microphone "내 말 통역하기" will use: 이어폰 마이크 / 스마트폰 마이크. */
        val pttMicLabel: String = "스마트폰 마이크",
        val outputLabel: String = "폰 스피커",
        val outputBluetooth: Boolean = false,
        /** False when only an earbud's call route is up: the sound really comes from the speaker. */
        val outputHeadset: Boolean = false,

        // ── 1.0.5: the 🤖 AI 비서 photo cards ─────────────────────────────────
        /** Which one-touch mode the photo prompts follow: 일반 · 일본어 · 메뉴·가격. */
        val oneTouch: OneTouchMode = OneTouchMode.GENERAL,
        /** True while the phone camera is taking a picture (📸, 🔍 or the AI's take_photo). */
        val capturingPhoto: Boolean = false,
        /** The last phone photo, shown small in the "최근 사진" card. */
        val photoJpeg: ByteArray? = null,
        val photoWidth: Int = 0,
        val photoHeight: Int = 0,
        val photoAt: Long = 0L,
        /** True while the precise REST vision model is reading the last photo. */
        val analyzing: Boolean = false,
        val analysis: String? = null,
        val analysisModel: String? = null,
        val analysisError: String? = null,

        // ── 1.0.13: the viewfinder in front of 📸 and 🔍 ──────────────
        /** Which flow an open viewfinder runs when its shutter is pressed; null when it is closed. */
        val photoPreview: PhotoAction? = null,
        /** False until the live camera picture is really on screen. */
        val photoPreviewReady: Boolean = false,
        /** True while the shutter's still is being taken. */
        val photoPreviewShooting: Boolean = false,
        /** Why the viewfinder could not be opened, shown inside it. */
        val photoPreviewError: String? = null,
        /** True when the phone has a torch the viewfinder can switch on for a dark label. */
        val photoPreviewHasFlash: Boolean = false,
        /** True while that torch is on. */
        val photoPreviewTorch: Boolean = false,
        /** Changes whenever a fresh viewfinder opens, so the screen builds a new camera surface. */
        val photoPreviewToken: Long = 0L,

        // ── 1.0.17: 🔤 렌즈 모드 — 카메라에 비친 글자 위에 한국어가 겹쳐 나오는 화면 ────────
        /** True while the lens is open (it covers the whole window). */
        val lens: Boolean = false,
        /** False until the live picture is on screen. */
        val lensReady: Boolean = false,
        /** Why the lens could not open, shown over the picture. */
        val lensError: String? = null,
        val lensHasFlash: Boolean = false,
        val lensTorch: Boolean = false,
        /** ⏸ 정지: analysis stopped, the last frame's translation stays up. */
        val lensPaused: Boolean = false,
        /** True while 📷 이 장면 물어보기 is taking its still. */
        val lensShooting: Boolean = false,
        /** Changes whenever a fresh lens opens, so the screen builds a new camera surface. */
        val lensToken: Long = 0L,
        /** 🇯🇵 · 🇺🇸 · 🇵🇭 · 🌐 — what the lens reads. Persisted in the preferences. */
        val lensSource: LensSource = LensSource.JAPANESE,
        /** false = 번역 (Korean), true = 원문 (as read). */
        val lensShowOriginal: Boolean = false,
        /** The translation model download, or the paused note. */
        val lensStatus: String? = null,
        /** 🌐: the badge of the language ML Kit identified for the current frame. */
        val lensDetected: String? = null,
        /** The blocks of the last analyzed frame, in the upright picture's coordinates. */
        val lensFrame: LensFrame? = null,
        /** 1.0.19: 🤖 Gemini · ⚡ 빠른 번역 · 🌐 구글 번역 (아직 선택 불가). */
        val lensEngine: LensEngineKind = LensEngineKind.DEFAULT,
        /** The ⚡ model's download state, drawn as a card while it is not idle. */
        val lensModel: LensModelState = LensModelState.IDLE,
        /** One line about the cloud engine (fallback, quota, a missing key) — not the model card. */
        val lensNotice: String? = null,
        /** Whether the ~30 MB model waits for Wi-Fi. */
        val lensWifiOnly: Boolean = false,
        /** True when a 🌐 Cloud Translation key is stored (kept for the next step). */
        val lensGoogleKeyPresent: Boolean = false,
    )

    /** The two things a photo can be for: 📸 a spoken answer, 🔍 a precise read-aloud analysis. */
    enum class PhotoAction { ASK, ANALYZE }

    private const val TAG = "InterpreterController"
    private const val MAX_HISTORY = 40
    private const val PTT_MAX_MS = 20_000L
    /** How long 📸 waits for a session that was just started to finish connecting. */
    private const val SESSION_WAIT_MS = 8_000L

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    @Volatile
    private var appContext: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recorder = SpeechRecorder()
    private var session: InterpreterSession? = null
    private var levelJob: Job? = null
    private var autoStopJob: Job? = null
    /** Safety net for the muted microphone while 🔍 reads a photo out loud. */
    private var unmuteJob: Job? = null
    private var deviceWatch: (() -> Unit)? = null

    /** A typed question held until the session that will carry it finishes its setup. */
    private var pendingQuestion: String? = null

    /**
     * 1.0.23: bumped by every start/stop/restart, so a restart that is still waiting out its short
     * pause cannot bring a session back after the user already stopped it (or started another one).
     */
    private var sessionToken = 0

    /** The open viewfinder, if any. One at a time: a phone has one camera. */
    private var previewSession: PhotoPreviewSession? = null

    /** The open 🔤 lens, if any. Also one at a time, for the same reason. */
    private var lensSession: LensSession? = null

    /** True while the last history row is a typed question waiting for its answer. */
    private var typedQuestionOpen = false

    private val original = StringBuilder()
    private val translation = StringBuilder()

    /**
     * 1.0.21: how a failing 👥 turn is repaired — the echo of the sentence just heard is never put
     * on the screen, at most one re-translation is requested for a burst of violations, and the
     * live model is told which direction it broke every second time. Reset with the session.
     */
    private val dualEarRecovery = ViolationRecovery()

    fun init(context: Context) {
        runCatching {
            if (appContext != null) return
            val app = context.applicationContext
            appContext = app
            val prefs = EarPrefs.get(app)
            _state.update {
                it.copy(
                    engine = prefs.engine,
                    mode = prefs.mode,
                    listen = prefs.listen,
                    myTarget = prefs.myTarget,
                    leftLanguage = prefs.leftLanguage,
                    rightLanguage = prefs.rightLanguage,
                    pipeline = prefs.dualEarPipeline,
                    oneTouch = prefs.oneTouchMode,
                    situation = prefs.situation,
                )
            }
            refreshOutput()
            // The speech engine starts here, not on the first translation: its start-up was part of
            // the delay the user felt after pressing the button.
            runCatching { TtsSpeaker.prepare(app) }
            deviceWatch = AudioRouting.watchDevices(app) { refreshOutput() }
        }
    }

    fun refreshOutput() {
        val app = appContext ?: return
        runCatching {
            val output = AudioRouting.output(app)
            val mic = AudioRouting.micInput(app)
            _state.update {
                it.copy(
                    outputLabel = output.label + if (output.bluetooth) " (블루투스)" else "",
                    outputBluetooth = output.bluetooth,
                    outputHeadset = output.headset,
                    // While recording the label belongs to the running capture, not to a new guess.
                    pttMicLabel = if (it.pttRecording) it.pttMicLabel else mic.label,
                )
            }
        }
    }

    fun toggle() {
        if (_state.value.running) stop() else start()
    }

    fun start() {
        val app = appContext ?: return
        if (_state.value.running) return
        val prefs = EarPrefs.get(app)
        if (!prefs.hasActiveKey()) {
            _state.update {
                it.copy(
                    error = if (prefs.engine == AiEngine.OPENAI) {
                        "OpenAI API 키가 없습니다. ⚙️ 설정에서 키를 입력해 주세요."
                    } else {
                        "Gemini API 키가 없습니다. ⚙️ 설정에서 키를 입력해 주세요."
                    },
                )
            }
            return
        }
        clearBuffers()
        dualEarRecovery.reset()
        sessionToken++
        val created = newSession(prefs)
        session = created
        _state.update {
            it.copy(
                running = true,
                phase = Phase.CONNECTING,
                status = if (prefs.mode == AssistantMode.DUAL_EAR && prefs.dualEarPipeline) {
                    PipelineInterpreterSession.STATUS_SETTING_UP
                } else {
                    "연결 중"
                },
                engine = prefs.engine,
                mode = prefs.mode,
                listen = prefs.listen,
                myTarget = prefs.myTarget,
                leftLanguage = prefs.leftLanguage,
                rightLanguage = prefs.rightLanguage,
                pipeline = prefs.dualEarPipeline,
                situation = prefs.situation,
                error = null,
                original = "",
                translation = "",
                history = emptyList(),
            )
        }
        typedQuestionOpen = false
        InterpreterService.start(app)
        created.start()
    }

    /**
     * 1.0.23: which run the settings ask for — the 🧱 3단 pipeline, or one of the two live sessions.
     *
     * [PipelineMode] owns the decision (and the JVM test walks it): 👥 동시대화통역 in 3단 mode
     * opens no websocket, so no model hears the audio and none can talk back.
     */
    private fun newSession(prefs: EarPrefs): InterpreterSession {
        val app = appContext ?: error("controller is not initialised")
        return when (PipelineMode.kindOf(prefs.mode, prefs.engine, prefs.dualEarPipeline)) {
            PipelineMode.SessionKind.PIPELINE -> PipelineInterpreterSession(app, prefs, this)
            PipelineMode.SessionKind.LIVE_OPENAI -> OpenAiInterpreterSession(app, prefs, this)
            PipelineMode.SessionKind.LIVE_GEMINI -> GeminiInterpreterSession(app, prefs, this)
        }
    }

    fun stop(reason: String? = null) {
        val app = appContext
        val current = session
        session = null
        sessionToken++
        pendingQuestion = null
        typedQuestionOpen = false
        runCatching { current?.stop(reason) }
        runCatching { recorder.cancel() }
        levelJob?.cancel()
        autoStopJob?.cancel()
        unmuteJob?.cancel()
        unmuteJob = null
        TtsSpeaker.stop()
        app?.let { AudioRouting.restore(it) }
        app?.let { InterpreterService.stop(it) }
        clearBuffers()
        _state.update {
            it.copy(
                running = false,
                phase = Phase.IDLE,
                status = "꺼짐",
                original = "",
                translation = "",
                pttRecording = false,
                pttBusy = false,
                micLevel = 0f,
            )
        }
    }

    fun setListen(language: ListenLanguage) {
        val app = appContext ?: return
        EarPrefs.get(app).listen = language
        _state.update { it.copy(listen = language) }
        if (_state.value.running) restartSession()
    }

    /**
     * The 👥 동시대화통역 languages. They live in the session instruction, so a running session is
     * replaced; with nothing running only the screen changes.
     */
    fun setLeftLanguage(language: ConversationLanguage) {
        val app = appContext ?: return
        if (_state.value.leftLanguage == language) return
        EarPrefs.get(app).leftLanguage = language
        _state.update { it.copy(leftLanguage = language) }
        if (_state.value.running && _state.value.mode == AssistantMode.DUAL_EAR) restartSession()
    }

    fun setRightLanguage(language: ConversationLanguage) {
        val app = appContext ?: return
        if (_state.value.rightLanguage == language) return
        EarPrefs.get(app).rightLanguage = language
        _state.update { it.copy(rightLanguage = language) }
        if (_state.value.running && _state.value.mode == AssistantMode.DUAL_EAR) restartSession()
    }

    /**
     * 1.0.23: 🧱 3단 ↔ 👥 실시간. The choice is part of what a run is, not of what it says, so a
     * running one is replaced — and turning 3단 on closes the live socket with it.
     */
    fun setPipeline(enabled: Boolean) {
        val app = appContext ?: return
        if (_state.value.pipeline == enabled) return
        EarPrefs.get(app).dualEarPipeline = enabled
        _state.update { it.copy(pipeline = enabled) }
        if (_state.value.running && _state.value.mode == AssistantMode.DUAL_EAR) {
            restartSession(if (enabled) PipelineInterpreterSession.STATUS_SETTING_UP else "연결 중")
        }
    }

    /**
     * Switches between 🎧 실시간 통역 and 🤖 AI 비서. The instruction belongs to the session, so a
     * running one is replaced; with nothing running only the screen changes.
     */
    fun setMode(mode: AssistantMode) {
        val app = appContext ?: return
        if (_state.value.mode == mode) return
        EarPrefs.get(app).mode = mode
        _state.update {
            it.copy(
                mode = mode,
                history = emptyList(),
                original = "",
                translation = "",
                pttOriginal = null,
                pttTranslation = null,
            )
        }
        if (_state.value.running) restartSession()
    }

    /**
     * A typed question in the AI 비서 mode. It goes into the history as my line straight away and
     * is handed to the live session, which answers with speech and a transcript; starting the
     * session first is fine, the question waits for it to finish connecting.
     */
    fun askText(text: String) {
        val app = appContext ?: return
        val question = text.trim()
        if (question.isBlank()) return
        val prefs = EarPrefs.get(app)
        if (!prefs.hasActiveKey()) {
            _state.update {
                it.copy(
                    error = if (prefs.engine == AiEngine.OPENAI) {
                        "OpenAI API 키가 없습니다. ⚙️ 설정에서 키를 입력해 주세요."
                    } else {
                        "Gemini API 키가 없습니다. ⚙️ 설정에서 키를 입력해 주세요."
                    },
                )
            }
            return
        }
        val wasRunning = _state.value.running
        if (!wasRunning) start()
        _state.update {
            it.copy(
                error = null,
                history = (it.history + Caption(question, "", System.currentTimeMillis()))
                    .takeLast(MAX_HISTORY),
            )
        }
        typedQuestionOpen = true
        if (_state.value.phase == Phase.LISTENING) {
            session?.sendText(question)
        } else {
            pendingQuestion = question
        }
    }

    fun setMyTarget(language: PartnerLanguage) {
        val app = appContext ?: return
        EarPrefs.get(app).myTarget = language
        _state.update { it.copy(myTarget = language) }
    }

    /**
     * 1.0.12: the situation chips above the transcript. The sentence it adds is part of the
     * session's instruction, so a running session is replaced — the same as a language change.
     */
    fun setSituation(preset: SituationPreset) {
        val app = appContext ?: return
        if (_state.value.situation == preset) return
        EarPrefs.get(app).situation = preset
        _state.update { it.copy(situation = preset) }
        if (_state.value.running) restartSession("상황 바꾸는 중")
    }

    // ── 1.0.5: 🤖 AI 비서 phone camera, precise analysis, one-touch modes ─────

    /** The 💬 일반 · 🇯🇵 일본어 · 📖 메뉴·가격 chips above the photo buttons. */
    fun setOneTouch(mode: OneTouchMode) {
        val app = appContext ?: return
        if (_state.value.oneTouch == mode) return
        EarPrefs.get(app).oneTouchMode = mode
        _state.update { it.copy(oneTouch = mode) }
    }

    /**
     * 📸 지금 보는 것 물어보기: opens the viewfinder, then asks the AI 비서 by voice about the picture
     * framed in it.
     *
     * 1.0.13 no longer shoots blind. Up to 1.0.12 the button opened the camera off screen, waited
     * for auto-exposure and took whatever part of the scene the phone happened to be pointing at —
     * the user's report was a medicine bottle half out of frame. Now the camera comes up as a live
     * picture, the user puts the bottle, the menu or the sign in it, and the shutter takes exactly
     * that. The AI 비서 session is started (or kept) while the user aims, so the answer follows the
     * shutter within a second.
     */
    fun askPhoto() = openLens()

    /**
     * 🔍 정밀 사진 분석: the same viewfinder, then the full vision model over REST and read aloud in
     * Korean. The live session keeps its socket but stops sending the microphone while the answer
     * is spoken, so the phone cannot hear its own reading and translate it back.
     */
    fun analyzePhoto() = openPhotoPreview(PhotoAction.ANALYZE)

    /**
     * Opens the viewfinder for [action], unless one is already open, a capture is running, or the
     * app lacks a key or the camera permission. Nothing is photographed here: the shutter does that
     * ([shootPhotoPreview]) once the user has seen the picture.
     */
    private fun openPhotoPreview(action: PhotoAction) {
        val app = appContext ?: return
        val current = _state.value
        if (current.photoPreview != null || current.capturingPhoto || current.analyzing) return
        val prefs = EarPrefs.get(app)
        if (!prefs.hasActiveKey()) {
            _state.update { it.copy(error = missingKeyMessage(prefs)) }
            return
        }
        if (!SmartPhoneCamera.hasPermission(app)) {
            _state.update {
                it.copy(error = "카메라 권한이 없습니다. 위의 '권한 허용'을 눌러 주세요.")
            }
            return
        }
        if (action == PhotoAction.ANALYZE) {
            TtsSpeaker.stop()
        } else if (!current.running) {
            // Connect while the user aims, so the spoken answer starts right after the shutter.
            start()
        }
        previewSession?.close()
        previewSession = newPreviewSession(app)
        _state.update {
            it.copy(
                photoPreview = action,
                photoPreviewReady = false,
                photoPreviewShooting = false,
                photoPreviewError = null,
                photoPreviewHasFlash = false,
                photoPreviewTorch = false,
                photoPreviewToken = it.photoPreviewToken + 1,
                error = null,
            )
        }
    }

    // ── 1.0.17: 🔤 렌즈 모드 ────────────────────────────────────────────────────────────────

    /**
     * 📸 지금 보는 것 물어보기 opens the lens: the camera's live picture with the Korean translation
     * of every sign, menu and label drawn over the words themselves. It needs no API key — ML Kit
     * translates on the phone — so the lens works even when the Gemini/OpenAI key is missing or its
     * quota is spent; only `📷 이 장면 물어보기` inside it needs the AI 비서.
     */
    fun openLens() {
        val app = appContext ?: return
        val current = _state.value
        if (current.lens || current.photoPreview != null || current.capturingPhoto || current.analyzing) return
        if (!SmartPhoneCamera.hasPermission(app)) {
            _state.update {
                it.copy(error = "카메라 권한이 없습니다. 위의 '권한 허용'을 눌러 주세요.")
            }
            return
        }
        val prefs = EarPrefs.get(app)
        val stored = prefs.lensEngine
        // A stored engine that cannot work right now starts on the on-device one and says why;
        // the choice itself is kept, so entering the Gemini key makes the next open use it.
        val effective = when {
            !stored.selectable -> LensEngineKind.FAST
            stored == LensEngineKind.GEMINI && prefs.geminiKey.isBlank() -> LensEngineKind.FAST
            else -> stored
        }
        val notice = when {
            !stored.selectable -> "🌐 구글 번역은 결제 계정 연결 뒤에 쓸 수 있습니다 — 빠른 번역으로 시작합니다"
            stored == LensEngineKind.GEMINI && prefs.geminiKey.isBlank() ->
                "Gemini 키가 없어 빠른 번역으로 시작합니다 — 설정에서 Gemini API 키를 입력해 주세요"
            else -> null
        }
        lensSession?.close()
        lensSession = newLensSession(app)
        _state.update {
            it.copy(
                lens = true,
                lensReady = false,
                lensError = null,
                lensHasFlash = false,
                lensTorch = false,
                lensPaused = false,
                lensShooting = false,
                lensSource = prefs.lensSource,
                lensShowOriginal = false,
                lensStatus = null,
                lensDetected = null,
                lensFrame = null,
                lensEngine = effective,
                lensModel = LensModelState.IDLE,
                lensNotice = notice,
                lensWifiOnly = prefs.lensWifiOnly,
                lensGoogleKeyPresent = prefs.googleTranslateKey.isNotBlank(),
                lensToken = it.lensToken + 1,
                error = null,
            )
        }
    }

    private fun newLensSession(app: Context): LensSession = LensSession(
        context = app,
        // Read live: choosing another chip takes effect on the next frame of the running lens.
        source = { _state.value.lensSource },
        engineKind = { _state.value.lensEngine },
        geminiKey = { EarPrefs.get(app).geminiKey },
        wifiOnly = { _state.value.lensWifiOnly },
        onReady = { hasFlash ->
            _state.update { it.copy(lensReady = true, lensHasFlash = hasFlash) }
        },
        onFailed = { message ->
            _state.update {
                it.copy(lensError = message, lensReady = false, lensTorch = false)
            }
        },
        onStatus = { status ->
            _state.update { it.copy(lensStatus = status) }
        },
        onModel = { model ->
            _state.update { it.copy(lensModel = model) }
        },
        onNotice = { message ->
            _state.update { it.copy(lensNotice = message) }
        },
        onFrame = { frame ->
            _state.update { it.copy(lensFrame = frame) }
        },
        onDetected = { detected ->
            _state.update { it.copy(lensDetected = detected?.badge) }
        },
    )

    /** ✕ or Back: closes the lens without taking anything. */
    fun closeLens() {
        lensSession?.close()
        lensSession = null
        _state.update {
            it.copy(
                lens = false,
                lensReady = false,
                lensError = null,
                lensTorch = false,
                lensPaused = false,
                lensShooting = false,
                lensStatus = null,
                lensDetected = null,
                lensFrame = null,
                lensModel = LensModelState.IDLE,
                lensNotice = null,
            )
        }
    }

    /** 다시 시도: a fresh camera and a fresh surface, with the lens still open. */
    fun retryLens() {
        val app = appContext ?: return
        if (!_state.value.lens) return
        if (!SmartPhoneCamera.hasPermission(app)) {
            _state.update {
                it.copy(lensError = "카메라 권한이 없습니다. 앱을 다시 열고 '권한 허용'을 눌러 주세요.")
            }
            return
        }
        lensSession?.close()
        lensSession = newLensSession(app)
        _state.update {
            it.copy(
                lensReady = false,
                lensError = null,
                lensHasFlash = false,
                lensTorch = false,
                lensPaused = false,
                lensShooting = false,
                lensStatus = null,
                lensDetected = null,
                lensFrame = null,
                lensModel = LensModelState.IDLE,
                lensNotice = null,
                lensToken = it.lensToken + 1,
            )
        }
    }

    /**
     * ⚙ 렌즈 번역 설정 → engine chip. Gemini is stored even when its key is still missing (the next
     * open will use it once the key is entered); the icon is a live read by the running lens.
     */
    fun setLensEngine(kind: LensEngineKind) {
        val app = appContext ?: return
        if (!kind.selectable) {
            _state.update {
                it.copy(lensNotice = "🌐 구글 번역은 결제 계정 연결 뒤에 쓸 수 있습니다 — Gemini 또는 빠른 번역을 써 주세요")
            }
            return
        }
        EarPrefs.get(app).lensEngine = kind
        val missingKey = kind == LensEngineKind.GEMINI && EarPrefs.get(app).geminiKey.isBlank()
        _state.update {
            it.copy(
                lensEngine = kind,
                lensModel = LensModelState.IDLE,
                lensNotice = if (missingKey) {
                    "Gemini 키가 없습니다 — 설정에서 Gemini API 키를 입력하면 바로 바뀝니다"
                } else {
                    null
                },
            )
        }
    }

    /** 다시 시도 on the model card: asks for the failed language's model again. */
    fun retryLensModel() {
        lensSession?.retryModel()
    }

    /** Wi-Fi에서만 받기. Kept for the next lens, and applied to the running one at once. */
    fun setLensWifiOnly(value: Boolean) {
        val app = appContext ?: return
        EarPrefs.get(app).lensWifiOnly = value
        _state.update { it.copy(lensWifiOnly = value) }
        lensSession?.setWifiOnly(value)
    }

    /** The 🌐 Cloud Translation key, stored encrypted for the next step. Not called yet. */
    fun saveGoogleTranslateKey(value: String) {
        val app = appContext ?: return
        EarPrefs.get(app).googleTranslateKey = value
        _state.update { it.copy(lensGoogleKeyPresent = value.isNotBlank()) }
    }

    /** The phone was turned: CameraX re-aims the analyzed frames at the new display rotation. */
    fun updateLensRotation() {
        lensSession?.updateRotation()
    }

    /** Hands the lens's [PreviewView] to CameraX, exactly as the viewfinder does. */
    fun attachLens(view: PreviewView, owner: LifecycleOwner) {
        lensSession?.open(view, owner)
    }

    /** A tap on the live picture: focus that spot (fractions of the view's size). */
    fun focusLens(xFraction: Float, yFraction: Float) {
        lensSession?.focusAt(xFraction, yFraction)
    }

    fun toggleLensTorch() {
        val session = lensSession ?: return
        if (!_state.value.lensReady) return
        val on = !_state.value.lensTorch
        session.setTorch(on)
        _state.update { it.copy(lensTorch = on) }
    }

    /** ⏸ 정지 / ▶ 재개: analysis stops, the last frame stays readable on screen. */
    fun toggleLensPause() {
        val session = lensSession ?: return
        val paused = !_state.value.lensPaused
        session.setPaused(paused)
        _state.update {
            it.copy(
                lensPaused = paused,
                lensStatus = if (paused) "일시 정지 — 화면의 번역이 마지막 프레임 그대로입니다" else null,
            )
        }
    }

    /** One of the four chips. Saved, so the lens opens in the same language next time. */
    fun setLensSource(source: LensSource) {
        val app = appContext ?: return
        if (_state.value.lensSource == source) return
        EarPrefs.get(app).lensSource = source
        _state.update {
            // The frame on screen belongs to the old language; drop it rather than mislabel it.
            it.copy(lensSource = source, lensFrame = null, lensDetected = null, lensStatus = null)
        }
    }

    /** 원문 / 번역: what the boxes show. */
    fun toggleLensText() {
        _state.update { it.copy(lensShowOriginal = !it.lensShowOriginal) }
    }

    /**
     * 📷 이 장면 물어보기: one still of what the lens is looking at, then the AI 비서's spoken answer
     * in the existing result card — the 1.0.5 flow, kept inside the lens. The lens closes first so
     * the phone camera is free and the answer is read without the live picture in the way.
     */
    fun askLensScene() {
        val app = appContext ?: return
        val session = lensSession ?: return
        val current = _state.value
        if (!current.lensReady || current.lensShooting) return
        val prefs = EarPrefs.get(app)
        if (!prefs.hasActiveKey()) {
            // The lens itself needs no key (ML Kit runs on the phone); only this button does.
            _state.update {
                it.copy(lensStatus = "이 버튼은 AI 비서를 씁니다. ⚙️ 설정에서 API 키를 입력해 주세요.")
            }
            return
        }
        _state.update { it.copy(lensShooting = true) }
        scope.launch {
            val photo = session.captureStill()
            session.close()
            if (lensSession === session) lensSession = null
            _state.update {
                it.copy(
                    lens = false,
                    lensReady = false,
                    lensShooting = false,
                    lensError = null,
                    lensTorch = false,
                    lensPaused = false,
                    lensStatus = null,
                    lensDetected = null,
                    lensFrame = null,
                )
            }
            if (photo == null) {
                _state.update {
                    it.copy(
                        error = "사진을 찍지 못했습니다. 카메라 권한과 다른 앱의 사용 여부를 확인해 주세요.",
                    )
                }
                return@launch
            }
            showPhoto(photo)
            askAbout(photo)
        }
    }

    private fun newPreviewSession(app: Context): PhotoPreviewSession = PhotoPreviewSession(
        context = app,
        onStarted = { hasFlash ->
            _state.update {
                it.copy(photoPreviewReady = true, photoPreviewHasFlash = hasFlash)
            }
        },
        onFailed = { message ->
            _state.update {
                it.copy(
                    photoPreviewError = message,
                    photoPreviewReady = false,
                    photoPreviewTorch = false,
                )
            }
        },
    )

    /** Hands the viewfinder's [PreviewView] to CameraX, from the moment the screen has made one.
     *
     * [owner] is the life cycle the overlay was drawn in (the activity's), passed down from
     * `LocalLifecycleOwner` rather than searched for behind the view's context: CameraX binds the
     * camera to exactly that owner, so the camera can neither outlive the window nor lag it.
     */
    fun attachPhotoPreview(view: PreviewView, owner: LifecycleOwner) {
        previewSession?.open(view, owner)
    }

    /** A tap on the live picture: focus that spot, given as fractions of the viewfinder's size. */
    fun focusPhotoPreview(xFraction: Float, yFraction: Float) {
        previewSession?.focusAt(xFraction, yFraction)
    }

    /** The viewfinder's 🔦 button: the phone's LED on or off for as long as it is open. */
    fun togglePhotoTorch() {
        val session = previewSession ?: return
        if (!_state.value.photoPreviewReady) return
        val on = !_state.value.photoPreviewTorch
        session.setTorch(on)
        _state.update { it.copy(photoPreviewTorch = on) }
    }

    /**
     * The shutter: one still of the picture the user is looking at, then the flow the button stands
     * for. The camera is closed before the answer starts, so the phone is free again — and so the
     * AI's own `take_photo` can go back to shooting off screen.
     */
    fun shootPhotoPreview() {
        val action = _state.value.photoPreview ?: return
        val shooting = previewSession ?: return
        if (!_state.value.photoPreviewReady || _state.value.photoPreviewShooting) return
        if (action == PhotoAction.ANALYZE) session?.setMuted(true)
        _state.update { it.copy(photoPreviewShooting = true, photoPreviewError = null) }
        scope.launch {
            val photo = shooting.captureStill()
            shooting.close()
            if (previewSession === shooting) previewSession = null
            _state.update {
                it.copy(
                    photoPreview = null,
                    photoPreviewReady = false,
                    photoPreviewShooting = false,
                    photoPreviewTorch = false,
                )
            }
            if (photo == null) {
                if (action == PhotoAction.ANALYZE) {
                    session?.setMuted(false)
                    _state.update {
                        it.copy(
                            analyzing = false,
                            analysisError = "사진을 찍지 못했습니다. 카메라 권한과 다른 앱의 사용 여부를 확인해 주세요.",
                        )
                    }
                } else {
                    _state.update {
                        it.copy(error = "사진을 찍지 못했습니다. 카메라 권한과 다른 앱의 사용 여부를 확인해 주세요.")
                    }
                }
                return@launch
            }
            showPhoto(photo)
            when (action) {
                PhotoAction.ASK -> askAbout(photo)
                PhotoAction.ANALYZE -> analyzeAbout(photo)
            }
        }
    }

    /** 취소: closes the viewfinder without taking anything. */
    fun cancelPhotoPreview() {
        previewSession?.close()
        previewSession = null
        _state.update {
            it.copy(
                photoPreview = null,
                photoPreviewReady = false,
                photoPreviewShooting = false,
                photoPreviewError = null,
                photoPreviewTorch = false,
            )
        }
    }

    /** 다시 시도: a fresh camera and a fresh surface, still for the same button. */
    fun retryPhotoPreview() {
        val action = _state.value.photoPreview ?: return
        val app = appContext ?: return
        if (!SmartPhoneCamera.hasPermission(app)) {
            _state.update {
                it.copy(error = "카메라 권한이 없습니다. 위의 '권한 허용'을 눌러 주세요.")
            }
            return
        }
        previewSession?.close()
        previewSession = newPreviewSession(app)
        _state.update {
            it.copy(
                photoPreview = action,
                photoPreviewReady = false,
                photoPreviewShooting = false,
                photoPreviewError = null,
                photoPreviewHasFlash = false,
                photoPreviewTorch = false,
                photoPreviewToken = it.photoPreviewToken + 1,
            )
        }
    }

    /** 📸 with the picture already in hand: into the running AI 비서 session, answered by voice. */
    private suspend fun askAbout(photo: SmartPhoneCamera.Photo) {
        if (!_state.value.running) start()
        val question = _state.value.oneTouch.imagePrompt()
        _state.update { current ->
            current.copy(
                history = (current.history + Caption(question, "", System.currentTimeMillis()))
                    .takeLast(MAX_HISTORY),
            )
        }
        typedQuestionOpen = true
        // The session may still be connecting: give it the same patience a typed question gets.
        var waited = 0
        while (_state.value.running && _state.value.phase != Phase.LISTENING && waited < SESSION_WAIT_MS) {
            delay(250)
            waited += 250
        }
        val current = session
        if (!_state.value.running || _state.value.phase != Phase.LISTENING || current == null) {
            typedQuestionOpen = false
            _state.update { it.copy(error = "AI 비서 연결이 끊겼습니다. 사진은 '최근 사진'에 있습니다.") }
            return
        }
        current.askAboutPhoto(SmartPhoneCamera.shrinkForLive(photo.jpeg), question)
    }

    /** 🔍 with the picture already in hand: the precise vision model, read aloud in Korean. */
    private suspend fun analyzeAbout(photo: SmartPhoneCamera.Photo) {
        val app = appContext ?: return
        val prefs = EarPrefs.get(app)
        session?.setMuted(true)
        _state.update {
            it.copy(
                analyzing = true,
                capturingPhoto = false,
                analysis = null,
                analysisModel = null,
                analysisError = null,
            )
        }
        val result = VisionAnalyzer.analyze(prefs, photo.jpeg, _state.value.oneTouch.analysisPrompt())
        if (!result.ok) {
            session?.setMuted(false)
            _state.update {
                it.copy(
                    analyzing = false,
                    analysisError = result.error ?: "사진 분석에 실패했습니다.",
                )
            }
            return
        }
        _state.update { it.copy(analyzing = false, analysis = result.text, analysisModel = result.model) }
        // The reading goes to the earbuds (or the speaker) in Korean; the microphone opens again
        // only after it finished, so the live session never hears it.
        TtsSpeaker.speak(
            context = app,
            text = result.text,
            languageTags = listOf("ko-KR"),
            stream = AudioManager.STREAM_MUSIC,
        ) { warning ->
            unmuteNow()
            if (warning != null) _state.update { it.copy(error = warning) }
        }
        scheduleUnmute()
    }

    /** Reads the last 🔍 answer again. */
    fun repeatAnalysis() {
        val app = appContext ?: return
        val text = _state.value.analysis ?: return
        session?.setMuted(true)
        TtsSpeaker.speak(
            context = app,
            text = text,
            languageTags = listOf("ko-KR"),
            stream = AudioManager.STREAM_MUSIC,
        ) { _ -> unmuteNow() }
        scheduleUnmute()
    }

    fun dismissAnalysis() {
        TtsSpeaker.stop()
        unmuteNow()
        _state.update { it.copy(analysis = null, analysisModel = null, analysisError = null) }
    }

    /**
     * The live session's microphone stays closed while the 🔍 answer is read out, so the phone
     * cannot hear its own voice. This re-opens it even when the speech engine never reports back.
     */
    private fun scheduleUnmute(timeoutMs: Long = 25_000L) {
        unmuteJob?.cancel()
        unmuteJob = scope.launch {
            delay(timeoutMs)
            session?.setMuted(false)
        }
    }

    private fun unmuteNow() {
        unmuteJob?.cancel()
        unmuteJob = null
        session?.setMuted(false)
    }

    /** The AI's `take_photo` tool: the same capture path as 📸, so the preview updates too. */
    override fun onTakePhotoRequested(onPhoto: (ByteArray?) -> Unit) {
        val app = appContext
        if (app == null) {
            onPhoto(null)
            return
        }
        scope.launch {
            val photo = if (SmartPhoneCamera.hasPermission(app)) {
                SmartPhoneCamera.capture(app)
            } else {
                null
            }
            if (photo == null) {
                onPhoto(null)
                return@launch
            }
            showPhoto(photo)
            onPhoto(photo.jpeg)
        }
    }

    private fun showPhoto(photo: SmartPhoneCamera.Photo) {
        _state.update {
            it.copy(
                capturingPhoto = false,
                photoJpeg = photo.jpeg,
                photoWidth = photo.width,
                photoHeight = photo.height,
                photoAt = System.currentTimeMillis(),
            )
        }
    }

    private fun missingKeyMessage(prefs: EarPrefs): String =
        if (prefs.engine == AiEngine.OPENAI) {
            "OpenAI API 키가 없습니다. ⚙️ 설정에서 키를 입력해 주세요."
        } else {
            "Gemini API 키가 없습니다. ⚙️ 설정에서 키를 입력해 주세요."
        }

    /** Re-reads the settings after the sheet saved them (engine/model/voice changes). */
    fun reloadSettings() {
        val app = appContext ?: return
        val prefs = EarPrefs.get(app)
        val sessionChanged = prefs.engine != _state.value.engine || prefs.mode != _state.value.mode
        _state.update {
            it.copy(
                engine = prefs.engine,
                mode = prefs.mode,
                listen = prefs.listen,
                myTarget = prefs.myTarget,
                leftLanguage = prefs.leftLanguage,
                rightLanguage = prefs.rightLanguage,
                pipeline = prefs.dualEarPipeline,
                oneTouch = prefs.oneTouchMode,
                situation = prefs.situation,
            )
        }
        if (_state.value.running && sessionChanged) restartSession()
    }

    /**
     * A language/engine change takes effect immediately: the old session is replaced.
     */
    private fun restartSession(statusLabel: String = "언어 바꾸는 중") {
        val app = appContext ?: return
        val current = session
        session = null
        runCatching { current?.stop("언어 변경") }
        clearBuffers()
        dualEarRecovery.reset()
        val token = ++sessionToken
        // The old session just announced its own stop, which took `running` down with it; the
        // replacement is already on its way, so the button must not fall back to 시작 for 250 ms.
        _state.update {
            it.copy(
                phase = Phase.CONNECTING,
                status = statusLabel,
                running = true,
                original = "",
                translation = "",
            )
        }
        scope.launch {
            delay(250)
            if (token != sessionToken || !_state.value.running) return@launch
            val prefs = EarPrefs.get(app)
            val created = newSession(prefs)
            session = created
            created.start()
        }
    }

    // ── push to talk ─────────────────────────────────────────────────────────

    /** First tap starts recording my Korean, the next tap translates it and speaks it out loud. */
    fun togglePtt() {
        val app = appContext ?: return
        if (_state.value.pttBusy) return
        if (_state.value.pttRecording) {
            finishPtt()
            return
        }
        val prefs = EarPrefs.get(app)
        if (!prefs.hasActiveKey()) {
            _state.update { it.copy(error = "API 키가 없습니다. ⚙️ 설정에서 키를 입력해 주세요.") }
            return
        }
        TtsSpeaker.stop()
        AudioRouting.restore(app)
        // Warm the speech engine while the person is still speaking.
        TtsSpeaker.prepare(app)
        // My own Korean must not be translated into my earbud by the live session at the same time.
        session?.setMuted(true)
        if (!recorder.start(app)) {
            session?.setMuted(false)
            _state.update { it.copy(error = "마이크를 열지 못했습니다. 권한을 확인해 주세요.") }
            return
        }
        _state.update {
            it.copy(
                pttRecording = true,
                pttOriginal = null,
                pttTranslation = null,
                error = null,
                micLevel = 0f,
                pttMicLabel = recorder.mic?.label ?: _state.value.pttMicLabel,
            )
        }
        levelJob?.cancel()
        levelJob = scope.launch {
            while (_state.value.pttRecording) {
                _state.update { it.copy(micLevel = recorder.level) }
                delay(120)
            }
            _state.update { it.copy(micLevel = 0f) }
        }
        autoStopJob?.cancel()
        autoStopJob = scope.launch {
            delay(PTT_MAX_MS)
            if (_state.value.pttRecording) finishPtt()
        }
    }

    private fun finishPtt() {
        val app = appContext ?: return
        levelJob?.cancel()
        autoStopJob?.cancel()
        val wav = recorder.stop()
        _state.update { it.copy(pttRecording = false, micLevel = 0f) }
        // The capture route is closed now; the label goes back to what the next press would use.
        refreshOutput()
        if (wav == null) {
            session?.setMuted(false)
            _state.update { it.copy(error = "녹음이 너무 짧습니다. 다시 말해 주세요.") }
            return
        }
        val target = _state.value.myTarget
        val prefs = EarPrefs.get(app)
        _state.update { it.copy(pttBusy = true) }
        scope.launch {
            val result = Translator.translateAudio(prefs, wav, target)
            if (!result.ok) {
                session?.setMuted(false)
                _state.update {
                    it.copy(pttBusy = false, error = result.error ?: "번역에 실패했습니다")
                }
                return@launch
            }
            _state.update {
                it.copy(
                    pttBusy = false,
                    pttOriginal = result.transcript.ifBlank { null },
                    pttTranslation = result.translation,
                )
            }
            speakToPartner(app, result.translation, target)
        }
    }

    /** The translated Korean-side sentence goes to the phone's loudspeaker, for the person in front. */
    private fun speakToPartner(context: Context, text: String, target: PartnerLanguage) {
        AudioRouting.toPhoneSpeaker(context)
        TtsSpeaker.speak(
            context = context,
            text = text,
            languageTags = target.ttsTags,
            stream = AudioManager.STREAM_VOICE_CALL,
        ) { warning ->
            AudioRouting.restore(context)
            session?.setMuted(false)
            if (warning != null) _state.update { it.copy(error = warning) }
        }
    }

    fun replayPtt() {
        val app = appContext ?: return
        val text = _state.value.pttTranslation ?: return
        session?.setMuted(true)
        speakToPartner(app, text, _state.value.myTarget)
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    // ── session callbacks ────────────────────────────────────────────────────

    override fun onState(state: InterpreterSession.State, detail: String) {
        val phase = when (state) {
            InterpreterSession.State.IDLE -> Phase.IDLE
            InterpreterSession.State.CONNECTING -> Phase.CONNECTING
            InterpreterSession.State.LISTENING -> Phase.LISTENING
            InterpreterSession.State.ERROR -> Phase.ERROR
        }
        _state.update {
            it.copy(
                phase = phase,
                status = detail.ifBlank { it.status },
                // A failed session is no longer running: the big button goes back to 시작.
                running = phase == Phase.CONNECTING || phase == Phase.LISTENING,
            )
        }
        if (phase == Phase.LISTENING) {
            // A question typed before the session was ready goes out now.
            pendingQuestion?.let { question ->
                pendingQuestion = null
                session?.sendText(question)
            }
        }
        if (phase == Phase.ERROR) {
            session = null
            pendingQuestion = null
            appContext?.let { InterpreterService.stop(it) }
        }
    }

    override fun onOriginalDelta(text: String) {
        original.append(text)
        val shown = original.toString().trimStart()
        _state.update {
            // In the interpreter a Korean "original" is the phone microphone hearing the app's
            // own translation; in the assistant it is simply what I said.
            it.copy(original = if (CaptionFilter.hideOriginal(shown, it.mode)) "" else shown)
        }
    }

    override fun onTranslationDelta(text: String) {
        translation.append(text)
        val shown = translation.toString().trimStart()
        _state.update {
            val wrongDirection = it.mode == AssistantMode.DUAL_EAR &&
                DirectionGuard.check(
                    original.toString(),
                    shown,
                    it.leftLanguage,
                    it.rightLanguage,
                ).violated
            // 1.0.21: the echo of what was just said never reaches the translation column, not even
            // for the moment the model is streaming it.
            it.copy(
                translation = if (wrongDirection || CaptionFilter.hideTranslation(shown, it.mode)) "" else shown,
            )
        }
    }

    override fun onTurnFinished() {
        finishCurrent()
    }

    override fun onError(message: String) {
        _state.update { it.copy(error = message) }
    }

    private fun finishCurrent() {
        val spoken = original.toString().trim()
        val korean = translation.toString().trim()
        clearBuffers()
        if (spoken.isBlank() && korean.isBlank()) {
            _state.update { it.copy(original = "", translation = "") }
            return
        }
        val mode = _state.value.mode
        // 1.0.21: in 👥 동시대화통역 the model sometimes hands the sentence back instead of
        // translating it. That line is never shown; the turn is repaired instead.
        if (mode == AssistantMode.DUAL_EAR) {
            val verdict = DirectionGuard.check(
                spoken,
                korean,
                _state.value.leftLanguage,
                _state.value.rightLanguage,
            )
            if (verdict.violated) {
                repairDirectionViolation(spoken, verdict)
                return
            }
        }
        if (CaptionFilter.shouldDrop(spoken, korean, mode)) {
            // The loop of 1.0.0 showed up here as "대기 중입니다" or the user's own Korean repeated
            // back; keep it out of the history entirely.
            _state.update { it.copy(original = "", translation = "") }
            return
        }
        val caption = Caption(spoken, korean, System.currentTimeMillis())
        _state.update { current ->
            val answeredQuestion = typedQuestionOpen &&
                current.history.lastOrNull()?.let { it.translation.isBlank() && it.original.isNotBlank() } == true
            typedQuestionOpen = false
            val history = when {
                // A typed question gets its answer on the same row: 내 말 / AI 답변.
                answeredQuestion -> current.history.dropLast(1) +
                    Caption(current.history.last().original, korean, caption.at)
                else -> current.history + caption
            }
            current.copy(original = "", translation = "", history = history.takeLast(MAX_HISTORY))
        }
    }

    /**
     * 1.0.21: one 👥 turn the model handed back instead of translating.
     *
     * The echo is kept off the screen (the turn's own sentence stays, its translation column is
     * empty until a real translation exists), the same sentence is translated once more in the app
     * through the one-shot REST path, and every second violation in the session also tells the live
     * model which direction it broke. Nothing is reported to the user as an error: they simply see
     * the right translation, which is what they asked for. The whole event is logged so it can be
     * read back from logcat afterwards.
     */
    private fun repairDirectionViolation(spoken: String, verdict: DirectionVerdict) {
        val app = appContext
        val plan = dualEarRecovery.record(android.os.SystemClock.elapsedRealtime())
        Log.i(
            TAG,
            "dual-ear direction violation #${plan.strike}: heard=${verdict.heard?.name} " +
                "expected=${verdict.expected?.name} reTranslate=${plan.fallback} " +
                "correctSession=${plan.correct} sentence=${spoken.take(120)}",
        )
        // The wrong line never becomes a subtitle. The speaker's own sentence is real and stays;
        // only the translation column waits for the repair.
        val at = System.currentTimeMillis()
        _state.update { current ->
            current.copy(
                original = "",
                translation = "",
                history = (current.history + Caption(spoken, "", at)).takeLast(MAX_HISTORY),
            )
        }
        val heard = verdict.heard
        val expected = verdict.expected ?: return
        if (plan.correct && heard != null) {
            // One short text turn in the running session, naming the two languages of this pair.
            session?.sendText(DirectionGuard.correctionMessage(heard, expected))
            Log.i(TAG, "dual-ear correction turn sent: ${heard.spoken} -> ${expected.spoken}")
        }
        if (!plan.fallback || app == null) return
        val left = _state.value.leftLanguage
        val right = _state.value.rightLanguage
        scope.launch {
            val result = Translator.translateText(EarPrefs.get(app), spoken, expected)
            val corrected = result.translation.trim()
            if (!result.ok || corrected.isBlank()) {
                Log.w(TAG, "dual-ear re-translation failed: ${result.error}")
                return@launch
            }
            if (DirectionGuard.check(spoken, corrected, left, right).violated) {
                Log.w(TAG, "dual-ear re-translation repeated the input language, dropped")
                return@launch
            }
            Log.i(TAG, "dual-ear re-translation ok (model=${result.model}): ${corrected.take(120)}")
            fillCaptionTranslation(at, corrected)
            speakCorrectedTranslation(app, corrected, expected)
        }
    }

    /** Puts the repaired sentence into the row that was waiting for it. */
    private fun fillCaptionTranslation(at: Long, corrected: String) {
        _state.update { current ->
            val index = current.history.indexOfLast { it.at == at && it.translation.isBlank() }
            if (index < 0) return@update current
            val history = current.history.toMutableList()
            history[index] = history[index].copy(translation = corrected)
            current.copy(history = history)
        }
    }

    /**
     * The repaired line is also said out loud, for the person whose ear the live session never
     * reached. It goes over the same media output the session plays on, and the microphone closes
     * while it plays so the model cannot hear the repair and translate it back.
     *
     * The phone's speech engine has one output, not one per earbud, so both people hear this line —
     * which is still better than the partner hearing nothing at all.
     */
    private fun speakCorrectedTranslation(context: Context, text: String, target: ConversationLanguage) {
        session?.setMuted(true)
        TtsSpeaker.speak(
            context = context,
            text = text,
            languageTags = target.ttsTags,
            stream = AudioManager.STREAM_MUSIC,
        ) { warning ->
            session?.setMuted(false)
            if (warning != null) Log.w(TAG, "the repaired line could not be spoken: $warning")
        }
        scheduleUnmute(15_000L)
    }

    private fun clearBuffers() {
        original.setLength(0)
        translation.setLength(0)
    }
}
