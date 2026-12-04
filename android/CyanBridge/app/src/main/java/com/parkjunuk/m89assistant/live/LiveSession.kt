package com.parkjunuk.m89assistant.live

/**
 * The one function both realtime engines declare: the glasses take a photo the model can look at.
 * The name is shared so the Gemini and OpenAI declarations cannot drift apart.
 */
const val TAKE_PHOTO_TOOL = "take_photo"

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

        /**
         * True while the glasses are taking a photo for the current turn.
         *
         * A session that would otherwise answer as soon as the user stops talking asks this before
         * it answers, so the answer can wait for the picture instead of saying none was sent.
         */
        fun isPhotoPending(): Boolean = false

        /**
         * The model called the camera tool and needs one fresh glasses photo.
         *
         * The screen takes the picture (the "최근 안경 사진" preview and the 촬영 중 indicator update
         * as for the 📸 button) and hands the JPEG back through [onPhoto]. This is called from a
         * background thread, and [onPhoto] may be called with `null` when the capture failed.
         */
        fun onPhotoRequested(onPhoto: (ByteArray?) -> Unit) {
            onPhoto(null)
        }
    }

    val state: State

    fun start()

    fun stop(reason: String? = null)

    /** One glasses photo plus the question it answers. Starts the session when it is not running. */
    fun askAboutPhoto(jpeg: ByteArray, question: String)

    /**
     * Adds a photo the user just took to the conversation as context, without asking for an answer.
     * A session that opens right after a photo can then answer about it without taking another.
     */
    fun primePhoto(jpeg: ByteArray, note: String) {}

    /** A typed text turn, also used for mode changes. */
    fun sendText(text: String)

    fun interruptPlayback()
}
