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

        /**
         * The AI 비서's `take_photo` tool asked for one look through the phone camera. The listener
         * takes the photo on its own IO thread and hands it back — or `null` when the camera is not
         * available — so the session can answer the tool call either way instead of leaving the
         * model waiting forever.
         */
        fun onTakePhotoRequested(onPhoto: (ByteArray?) -> Unit)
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

    /**
     * 1.0.5: one phone photo plus the question about it, for 📸 지금 보는 것 물어보기. The answer
     * comes back as speech and transcript like a spoken question. The question follows the picture
     * in the same turn, so the model cannot answer before it has seen the photo.
     */
    fun askAboutPhoto(jpeg: ByteArray, question: String)
}
