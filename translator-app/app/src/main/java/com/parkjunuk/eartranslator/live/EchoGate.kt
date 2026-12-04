package com.parkjunuk.eartranslator.live

/**
 * The microphone gate that makes the speaker feedback loop impossible.
 *
 * While the app is playing a Korean translation, and for a short tail after the last chunk was
 * written, the phone microphone is still open and still hears the phone's own speaker. In 1.0.0
 * those samples went to the server, the server heard Korean, translated it again and played it
 * again — the endless loop the user recorded.
 *
 * The decision is kept here, free of Android types, so it can be tested on the JVM: the capture
 * loop asks [shouldMute] for every 100 ms chunk.
 */
object EchoGate {
    /**
     * How long the microphone stays gated after the translation stops playing. 450 ms covers the
     * AudioTrack's own queue plus the room's reverberation through the phone speaker (the case that
     * looped); through an earbud 120 ms is already generous and keeps the app responsive.
     */
    const val SPEAKER_TAIL_MS = 450L
    const val HEADSET_TAIL_MS = 120L

    /**
     * @param nowMillis elapsed realtime now
     * @param lastPlaybackEndMillis when the last chunk finished being written (0 = never played)
     * @param pendingChunks chunks queued or being written to the AudioTrack right now
     * @param tailMillis how long the room (or the earbud seal) keeps the last syllable audible
     */
    fun shouldMute(
        nowMillis: Long,
        lastPlaybackEndMillis: Long,
        pendingChunks: Int,
        tailMillis: Long,
    ): Boolean {
        if (pendingChunks > 0) return true
        if (lastPlaybackEndMillis <= 0L) return false
        return nowMillis - lastPlaybackEndMillis < tailMillis
    }
}
