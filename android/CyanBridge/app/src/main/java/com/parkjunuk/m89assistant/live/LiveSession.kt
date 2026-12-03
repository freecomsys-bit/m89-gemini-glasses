package com.parkjunuk.m89assistant.live

/**
 * One realtime voice session, whichever engine backs it — Gemini Live or OpenAI Realtime.
 *
 * [LiveController] talks to this interface only, so the screen, the foreground service and the
 * auto-photo path do not care which provider is configured in the settings.
 */
interface LiveSession {
    enum class State { IDLE, CONNECTING, READY, ERROR }

    interface Listener {
        fun onState(state: State, detail: String)
        fun onTranscript(input: Boolean, text: String)
        fun onSpeechStart()
        fun onError(message: String)
        fun onSetupComplete()
    }

    val state: State

    fun start()

    fun stop(reason: String? = null)

    /** One glasses photo plus the question it answers. Starts the session when it is not running. */
    fun askAboutPhoto(jpeg: ByteArray, question: String)

    /** A typed text turn, also used for mode changes. */
    fun sendText(text: String)

    fun interruptPlayback()
}
