package com.parkjunuk.m89assistant.live

import android.content.Context
import android.media.AudioManager
import android.util.Log
import com.parkjunuk.m89assistant.prefs.AppPrefs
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

/**
 * The interpreter tab: push-to-talk in either direction, one Gemini audio translation, and TTS
 * routed to the person who needs to hear it (speaker for the partner, private/bluetooth for the
 * wearer).
 */
object TranslateController {
    enum class Direction { MINE, PARTNER }

    data class UiState(
        val target: TranslateLanguage = TranslateLanguage.JAPANESE,
        val recording: Direction? = null,
        val busy: Boolean = false,
        val myTranscript: String? = null,
        val myTranslation: String? = null,
        val partnerTranscript: String? = null,
        val partnerTranslation: String? = null,
        val error: String? = null,
        val micLevel: Float = 0f,
        val privateRoute: Boolean = false,
        val myModel: String? = null,
        val partnerModel: String? = null,
    )

    private const val TAG = "TranslateController"
    private const val MAX_RECORD_MS = 15_000L

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var appContext: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recorder = SpeechRecorder()
    private var autoStopJob: Job? = null
    private var levelJob: Job? = null
    private var lastDirection: Direction? = null

    fun init(context: Context) {
        runCatching {
            if (appContext == null) {
                appContext = context.applicationContext
                _state.update { it.copy(target = AppPrefs.get(context.applicationContext).translateLanguage) }
            }
        }.onFailure { Log.w(TAG, "init failed: ${it.message}") }
    }

    fun setTarget(language: TranslateLanguage) {
        runCatching {
            appContext?.let { AppPrefs.get(it).translateLanguage = language }
            _state.update { it.copy(target = language) }
        }.onFailure { Log.w(TAG, "setTarget failed: ${it.message}") }
    }

    /** Starts recording, or stops and translates when that direction is already recording. */
    fun toggle(direction: Direction) {
        runCatching { toggleInternal(direction) }.onFailure { error ->
            Log.w(TAG, "toggle failed: ${error.message}")
            runCatching { recorder.cancel() }
            _state.update {
                it.copy(recording = null, busy = false, micLevel = 0f, error = "통역을 시작하지 못했습니다: ${error.message}")
            }
        }
    }

    private fun toggleInternal(direction: Direction) {
        val app = appContext ?: return
        if (_state.value.busy) return
        if (_state.value.recording == direction) {
            stopAndTranslate()
            return
        }
        if (_state.value.recording != null) return
        TtsSpeaker.stop()
        AudioRouting.release(app)
        if (!recorder.start()) {
            _state.update { it.copy(error = "마이크를 열지 못했습니다. 권한을 확인하세요.") }
            return
        }
        lastDirection = direction
        _state.update { it.copy(recording = direction, error = null, micLevel = 0f) }
        autoStopJob?.cancel()
        autoStopJob = scope.launch {
            delay(MAX_RECORD_MS)
            if (_state.value.recording == direction) stopAndTranslate()
        }
        levelJob?.cancel()
        levelJob = scope.launch {
            while (_state.value.recording != null) {
                _state.update { it.copy(micLevel = recorder.level) }
                delay(120)
            }
            _state.update { it.copy(micLevel = 0f) }
        }
    }

    private fun stopAndTranslate() {
        val app = appContext ?: return
        val direction = _state.value.recording ?: return
        autoStopJob?.cancel()
        autoStopJob = null
        val wav = recorder.stop()
        _state.update { it.copy(recording = null, busy = true, micLevel = 0f) }
        if (wav == null) {
            _state.update { it.copy(busy = false, error = "녹음이 너무 짧습니다. 다시 말해 주세요.") }
            return
        }
        val target = _state.value.target
        val apiKey = AppPrefs.get(app).apiKey
        scope.launch {
            val result = Translator.translateAudio(
                apiKey = apiKey,
                wav = wav,
                target = target,
                fromKorean = direction == Direction.MINE,
            )
            if (!result.ok) {
                _state.update { it.copy(busy = false, error = result.error ?: "번역에 실패했습니다") }
                return@launch
            }
            if (direction == Direction.MINE) {
                _state.update {
                    it.copy(
                        busy = false,
                        myTranscript = result.transcript.ifBlank { null },
                        myTranslation = result.translation,
                        myModel = result.model,
                    )
                }
                speakMyTranslation(app, result.translation, target)
            } else {
                _state.update {
                    it.copy(
                        busy = false,
                        partnerTranscript = result.transcript.ifBlank { null },
                        partnerTranslation = result.translation,
                        partnerModel = result.model,
                        privateRoute = false,
                    )
                }
                speakPartnerTranslation(app, result.translation)
            }
        }
    }

    /** My sentence, translated: the phone speaker so the person in front can hear it. */
    private fun speakMyTranslation(context: Context, text: String, target: TranslateLanguage) {
        AudioRouting.speaker(context)
        TtsSpeaker.speak(
            context = context,
            text = text,
            languageTag = target.code,
            stream = AudioManager.STREAM_MUSIC,
        )
    }

    /** The partner's sentence in Korean: private route (glasses / bluetooth / earpiece). */
    private fun speakPartnerTranslation(context: Context, text: String) {
        val bluetooth = AudioRouting.glasses(context)
        _state.update { it.copy(privateRoute = bluetooth) }
        TtsSpeaker.speak(
            context = context,
            text = text,
            languageTag = "ko-KR",
            stream = AudioManager.STREAM_VOICE_CALL,
        ) {
            AudioRouting.release(context)
            _state.update { state -> state.copy(privateRoute = false) }
        }
    }

    fun replay(direction: Direction) {
        runCatching {
            val app = appContext ?: return
            val current = _state.value
            when (direction) {
                Direction.MINE -> current.myTranslation?.let { speakMyTranslation(app, it, current.target) }
                Direction.PARTNER -> current.partnerTranslation?.let { speakPartnerTranslation(app, it) }
            }
        }.onFailure { Log.w(TAG, "replay failed: ${it.message}") }
    }

    fun stopEverything() {
        runCatching {
            autoStopJob?.cancel()
            autoStopJob = null
            levelJob?.cancel()
            levelJob = null
            recorder.cancel()
            TtsSpeaker.stop()
            appContext?.let { AudioRouting.release(it) }
            _state.update { it.copy(recording = null, busy = false, micLevel = 0f, privateRoute = false) }
        }.onFailure { Log.w(TAG, "stopEverything failed: ${it.message}") }
    }

    fun clearError() {
        runCatching { _state.update { it.copy(error = null) } }
    }

    fun clearAll() {
        stopEverything()
        runCatching {
            _state.update {
                it.copy(
                    myTranscript = null,
                    myTranslation = null,
                    partnerTranscript = null,
                    partnerTranslation = null,
                    error = null,
                )
            }
        }
    }
}
