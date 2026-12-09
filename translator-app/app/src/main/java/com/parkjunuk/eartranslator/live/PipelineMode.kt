package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AiEngine
import com.parkjunuk.eartranslator.prefs.AssistantMode

/**
 * 1.0.23: which kind of session a 👥 동시대화통역 run is, decided before anything is opened.
 *
 * The whole point of the 🧱 3단 mode is that no speech-to-speech session exists while it runs: the
 * audio never reaches a model that could answer it, so the "여자 목소리로 딴말" failure has nowhere
 * to happen. That is a property of this decision, not of a setting read in three places, so the
 * decision lives here and the controller, the start button and the tests all ask the same function.
 *
 * Pure Kotlin, so a JVM test can walk every combination ([PipelineModeTest]).
 */
object PipelineMode {
    /** What a run opens. [LIVE_*] are the 1.0.0–1.0.21 websocket sessions. */
    enum class SessionKind { LIVE_GEMINI, LIVE_OPENAI, PIPELINE }

    /**
     * The 3단 mode belongs to 👥 동시대화통역 only: 🎧 실시간 통역 and 🤖 AI 비서 are conversations
     * with a live model by definition, and the toggle is not even shown on their pages.
     */
    fun kindOf(mode: AssistantMode, engine: AiEngine, pipeline: Boolean): SessionKind = when {
        mode == AssistantMode.DUAL_EAR && pipeline -> SessionKind.PIPELINE
        engine == AiEngine.OPENAI -> SessionKind.LIVE_OPENAI
        else -> SessionKind.LIVE_GEMINI
    }

    /** False for [SessionKind.PIPELINE]: the run opens no websocket and sends no audio to a model. */
    fun opensLiveSession(kind: SessionKind): Boolean = kind != SessionKind.PIPELINE

    /** The word the status line uses, so the screen never leaves the mode ambiguous. */
    fun label(kind: SessionKind): String = when (kind) {
        SessionKind.PIPELINE -> "3단"
        SessionKind.LIVE_GEMINI, SessionKind.LIVE_OPENAI -> "실시간"
    }

    /**
     * How many failed sentences in a row turn into a notice on the screen.
     *
     * One failure is the network and belongs in one subtitle line; three in a row is a state the
     * user has to know about, because the conversation is now one-sided and no translation is
     * coming. Counted here so the rule is tested rather than buried in a callback.
     */
    const val FAILURES_BEFORE_NOTICE = 3

    /** The sentence shown once the third consecutive failure lands. */
    const val FAILURE_NOTICE = "번역이 계속 실패하고 있어요(네트워크·한도 확인)"

    /** True when [consecutiveFailures] is enough to tell the user, and only exactly on that one. */
    fun shouldWarn(consecutiveFailures: Int): Boolean = consecutiveFailures == FAILURES_BEFORE_NOTICE

    /** The one-line caption a single failed sentence leaves behind, e.g. `번역 실패: 네트워크 오류`. */
    fun failureLine(reason: String?): String {
        val clean = reason?.trim().orEmpty()
        return if (clean.isEmpty()) "번역 실패" else "번역 실패: ${clean.take(60)}"
    }
}
