package com.parkjunuk.eartranslator.live

/** One continuous interpreter session, whichever engine backs it. */
interface InterpreterSession {
    enum class State { IDLE, CONNECTING, LISTENING, ERROR }

    interface Listener {
        fun onState(state: State, detail: String)

        /** A fragment of what the other person said, in their language. */
        fun onOriginalDelta(text: String)

        /** A fragment of the Korean translation. */
        fun onTranslationDelta(text: String)

        /** One utterance finished: the pair can go into the subtitle history. */
        fun onTurnFinished()

        fun onError(message: String)
    }

    val state: State

    fun start()

    fun stop(reason: String? = null)

    /** While true the microphone is not sent: my own push-to-talk speech stays out of the session. */
    fun setMuted(muted: Boolean)

    /**
     * A typed question, for the AI 비서 mode. The answer arrives through the normal
     * [Listener.onTranslationDelta] / [Listener.onTurnFinished] path, as speech and transcript.
     */
    fun sendText(text: String)
}
