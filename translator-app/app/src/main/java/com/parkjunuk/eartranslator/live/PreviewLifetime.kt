package com.parkjunuk.eartranslator.live

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.delay

/**
 * The lifetime of one open viewfinder: it stays open until [close], and the camera is let go
 * exactly once.
 *
 * This is the rule 1.0.14 broke. `PhotoPreviewSession.openLocked` bound the camera, called
 * `onStarted(hasFlash)` and then **returned** — nothing held the open session — so `open()`'s
 * `finally` reached `release()` (`unbindAll()`) within a few milliseconds of the bind. The screen
 * said "ready", the viewfinder was black, and a shutter press found the camera already unbound
 * ("사진을 찍지 못했습니다…"). [awaitClose] is the missing hold: it suspends on a cheap poll until
 * [close], so `release()` can only run when the user is really done.
 *
 * Kept as plain Kotlin (no CameraX, no Android) so a JVM unit test can pin both halves of the rule:
 * the hold, and the single release.
 */
internal class PreviewLifetime(private val pollMs: Long = CLOSE_POLL_MS) {

    companion object {
        /** How often the open session looks for [close]: short enough to feel instant, free idle. */
        const val CLOSE_POLL_MS = 100L
    }

    private val closed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    /** True once the viewfinder has been asked to close. */
    val isClosed: Boolean get() = closed.get()

    /** Ends the viewfinder: [awaitClose] returns and the opener's `finally` may release. */
    fun close() {
        closed.set(true)
    }

    /**
     * Holds the caller (the open camera session) until [close], and returns the number of polls it
     * waited. Called right after the camera reported itself ready, inside the session's own
     * coroutine, so the `finally` that unbinds runs on the close — not on the bind.
     */
    suspend fun awaitClose(): Long {
        var polls = 0L
        while (!closed.get()) {
            delay(pollMs)
            polls++
        }
        return polls
    }

    /**
     * True for exactly one caller and false for every other, however the viewfinder ends:
     * `close()` from the screen, the opener's `finally`, or both in either order. One unbind, never
     * two — and never none while a camera is still bound.
     */
    fun releaseOnce(): Boolean = released.compareAndSet(false, true)
}
