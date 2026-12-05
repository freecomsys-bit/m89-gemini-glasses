package com.parkjunuk.eartranslator.live

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The lifetime rules of 1.0.15's viewfinder, on the JVM.
 *
 * The 1.0.14 bug was a missing hold: `openLocked` bound the camera, reported "ready" and returned,
 * so `open()`'s `finally` unbound it a few milliseconds later — a black preview and a shutter that
 * could not find a camera. These tests pin both halves of the rule that replaced it: the session
 * stays bound until `close()`, and the camera is unbound exactly once however it ends.
 */
class PreviewLifetimeTest {

    /** Milliseconds since [startedAt], for the timing bounds below. */
    private fun since(startedAt: Long): Long = (System.nanoTime() - startedAt) / 1_000_000

    /**
     * The regression itself: an open viewfinder is still bound a moment after it opened.
     *
     * `awaitClose()` stands where `openLocked` now waits, and the `finally` where `release()` runs.
     * With the 1.0.14 code the finally ran at once, so `released` would already be set by the time
     * the first assertion looks, 150 ms into the session.
     */
    @Test
    fun `the camera stays bound while the viewfinder is open`() = runBlocking {
        val lifetime = PreviewLifetime(pollMs = 20)
        val releasedAt = AtomicLong(-1)
        val startedAt = System.nanoTime()

        // openLocked: bind → onStarted → hold. The finally is open()'s one unbind.
        val opener = launch(Dispatchers.Default) {
            try {
                lifetime.awaitClose()
            } finally {
                if (lifetime.releaseOnce()) releasedAt.set(since(startedAt))
            }
        }

        delay(150)
        assertFalse(
            "the camera was released while the viewfinder was still open (released at " +
                "${releasedAt.get()} ms)",
            releasedAt.get() >= 0,
        )
        assertTrue("the open session ended by itself", opener.isActive)

        lifetime.close()
        opener.join()

        val released = releasedAt.get()
        assertTrue("released before the close: $released ms", released >= 150)
        assertTrue("released only after the test's patience ran out: $released ms", released < 1_000)
    }

    /** A viewfinder closed before its camera finished opening holds nothing and releases at once. */
    @Test
    fun `a viewfinder closed before opening returns without waiting`() = runBlocking {
        val lifetime = PreviewLifetime(pollMs = 5_000)
        lifetime.close()
        val startedAt = System.nanoTime()

        val polls = lifetime.awaitClose()

        assertEquals("an already-closed viewfinder must not poll", 0L, polls)
        assertTrue("awaitClose waited ${since(startedAt)} ms", since(startedAt) < 500)
    }

    /** 닫기, 취소, the overlay leaving, and open()'s finally may all arrive: one unbind, never two. */
    @Test
    fun `close and the opener's finally unbind exactly once`() = runBlocking {
        val lifetime = PreviewLifetime(pollMs = 10)
        val unbinds = AtomicInteger(0)

        fun release() {
            if (lifetime.releaseOnce()) unbinds.incrementAndGet()
        }

        val opener = launch(Dispatchers.Default) {
            try {
                lifetime.awaitClose()
            } finally {
                release()
            }
        }

        delay(50)
        release() // close() while the viewfinder is open
        lifetime.close()
        opener.join()
        release() // the same close() arriving a second time
        release()

        assertEquals("the camera was unbound a number of times other than once", 1, unbinds.get())
    }

    /** The hold notices a close within one poll — the delay between 취소 and the camera letting go. */
    @Test
    fun `the hold ends within a poll of the close`() = runBlocking {
        val lifetime = PreviewLifetime(pollMs = 20)
        val endedAt = AtomicLong(-1)

        val opener = launch(Dispatchers.Default) {
            lifetime.awaitClose()
            endedAt.set(1)
        }

        delay(60)
        val closedAt = System.nanoTime()
        lifetime.close()
        opener.join()

        assertEquals(1L, endedAt.get())
        assertTrue("the hold overslept a poll", since(closedAt) < 200)
    }
}
