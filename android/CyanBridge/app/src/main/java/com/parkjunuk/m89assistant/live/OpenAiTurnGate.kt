package com.parkjunuk.m89assistant.live

/**
 * Decides when a user turn may be answered, and when the glasses photo still has to be waited for.
 *
 * The Realtime session no longer lets server VAD answer by itself (`create_response = false`).
 * Instead it asks this gate at `input_audio_buffer.speech_stopped`. A photo that the glasses started
 * taking when the user began to speak needs about four seconds, so a turn that is waiting for one
 * must not be answered before the photo is in: answering early is exactly what produced
 * "전송되는 사진이 없다".
 *
 * Pure state, no Android and no socket, so the timing rules can be tested on the JVM.
 */
class OpenAiTurnGate {
    enum class Answer {
        /** There is nothing to wait for: create the response now. */
        NOW,

        /** The glasses are taking a photo for this turn: answer once it is in. */
        AFTER_PHOTO,
    }

    var speechActive: Boolean = false
        private set

    /** True while the current turn is still waiting for its photo. */
    var awaitingPhoto: Boolean = false
        private set

    fun onSpeechStarted() {
        speechActive = true
    }

    /** The user's turn ended: answer now, or wait for the photo that is being taken. */
    fun onSpeechStopped(photoPending: Boolean): Answer {
        speechActive = false
        if (!photoPending) return Answer.NOW
        awaitingPhoto = true
        return Answer.AFTER_PHOTO
    }

    /**
     * A photo is ready. True when it goes into the conversation now; false while the user is still
     * talking, because their turn is not committed yet and the photo has to wait for it.
     */
    fun onPhotoReady(): Boolean = !speechActive

    /** The turn was answered (with or without the photo); it is no longer waiting. */
    fun onTurnAnswered() {
        awaitingPhoto = false
    }

    /** The photo wait ran out: true when this turn still had no photo and must be answered without it. */
    fun onPhotoTimeout(): Boolean {
        if (!awaitingPhoto) return false
        awaitingPhoto = false
        return true
    }

    /** True when a server-made response must be cancelled because the photo is still on its way. */
    fun shouldCancelServerResponse(): Boolean = awaitingPhoto

    fun reset() {
        speechActive = false
        awaitingPhoto = false
    }
}
