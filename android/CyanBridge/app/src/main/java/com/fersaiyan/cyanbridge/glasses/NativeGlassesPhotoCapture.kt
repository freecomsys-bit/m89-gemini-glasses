package com.fersaiyan.cyanbridge.glasses

import android.os.SystemClock
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** One waiter per capture. Native push streams cannot retry a read without another shutter. */
internal class NativeGlassesPhotoCapture(
    private val device: DeviceClass,
    private val connected: () -> Boolean,
    private val trigger: suspend () -> Unit,
    private val resetStream: () -> Unit,
    decode: (ByteArray) -> Boolean = GlassesPhotoValidation::isCompleteJpeg,
    private val quietMs: Long = 750,
    private val drainLimitMs: Long = 2_000,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val manualScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /**
     * After the first image packet, fail when the stream stays silent this long (0 = off).
     * The vendor's file channel aborts a transfer after 6 s without a chunk.
     */
    private val chunkGapMs: Long = 0,
    /** Turns the raw assembled stream into the JPEG handed to callers, or null when unusable. */
    private val normalizeImage: (ByteArray) -> ByteArray? = { if (decode(it)) it else null },
    /** Extra state appended to failure messages (vendor channel counters). */
    private val diagnostics: (() -> String)? = null,
) {
    private class Attempt(val lease: GlassesPhotoCapture.Lease) {
        val result = CompletableDeferred<ByteArray>()
    }
    private val lock = Any()
    private var active: Attempt? = null
    private var lastPacketAt = 0L
    private var packetCount = 0L
    private var draining = false

    fun onPacket() = synchronized(lock) {
        lastPacketAt = clock()
        packetCount++
    }

    /** Reserve camera ownership at a native stream START, before its first image chunk. */
    fun onManualStreamStart(timeoutMs: Long, started: (Deferred<ByteArray>) -> Unit) {
        synchronized(lock) {
            if (active != null || draining || !GlassesSessionCoordinator.canRunBackgroundCommand()) return
            val acquisition = manualScope.async(start = CoroutineStart.UNDISPATCHED) {
                receive(timeoutMs, requestShutter = false)
            }
            started(acquisition)
        }
    }

    /** True means this frame was consumed/dropped by an owner, so it must not become manual input. */
    fun onPhoto(image: ByteArray): Boolean = synchronized(lock) {
        lastPacketAt = clock()
        val attempt = active
        if (attempt != null) {
            runCatching { attempt.lease.ensureActive() }
                .onSuccess { attempt.result.complete(image.copyOf()) }
                .onFailure { attempt.result.completeExceptionally(it) }
            true
        } else draining || GlassesPhotoCapture.isCapturing(device)
    }

    fun onFailure(message: String) = synchronized(lock) {
        active?.result?.completeExceptionally(GlassesPhotoTransferException(message))
    }

    suspend fun capture(timeoutMs: Long): ByteArray = receive(timeoutMs, requestShutter = true)

    private suspend fun receive(timeoutMs: Long, requestShutter: Boolean): ByteArray = GlassesPhotoCapture.withCapture(device) { lease ->
        check(connected()) { "$device glasses are not connected" }
        val attempt = Attempt(lease)
        try {
            resetStream()
            val packetsBefore = synchronized(lock) {
                lastPacketAt = clock()
                active = attempt
                packetCount
            }
            val raw = withTimeoutOrNull(timeoutMs) {
                lease.ensureActive()
                if (requestShutter) trigger() // The write/ack shares the SAME bounded capture deadline.
                awaitImage(attempt, packetsBefore)
            } ?: throw GlassesPhotoTransferException("$device photo transfer timed out" + stateSuffix())
            lease.ensureActive()
            normalizeImage(raw) ?: throw GlassesPhotoTransferException("$device returned an invalid photo" + stateSuffix())
        } catch (error: TimeoutCancellationException) {
            throw GlassesPhotoTransferException("$device photo command timed out" + stateSuffix(), error)
        } catch (error: CancellationException) {
            throw error
        } catch (error: GlassesPhotoTransferException) {
            throw error
        } catch (error: Exception) {
            throw GlassesPhotoTransferException("$device photo capture failed: ${error.message}" + stateSuffix(), error)
        } finally {
            synchronized(lock) { active = null; draining = true }
            withContext(NonCancellable) {
                try {
                    val started = clock()
                    while (clock() - synchronized(lock) { maxOf(started, lastPacketAt) } < quietMs &&
                        clock() - started < drainLimitMs
                    ) delay(minOf(quietMs, 50))
                } finally {
                    resetStream()
                    synchronized(lock) { draining = false }
                }
            }
        }
    }

    /**
     * Waits for the assembled image. Before the first packet the shutter/retry ladder owns the
     * deadline; afterwards a silence longer than [chunkGapMs] fails the transfer with the
     * counters of what actually arrived.
     */
    private suspend fun awaitImage(attempt: Attempt, packetsBefore: Long): ByteArray {
        var firstPacketSeen = false
        while (true) {
            val image = withTimeoutOrNull(if (firstPacketSeen) CHUNK_POLL_MS else FIRST_PACKET_POLL_MS) {
                attempt.result.await()
            }
            if (image != null) return image
            if (!firstPacketSeen) {
                firstPacketSeen = synchronized(lock) { packetCount } > packetsBefore
                continue
            }
            if (chunkGapMs > 0) {
                val idleMs = clock() - synchronized(lock) { lastPacketAt }
                if (idleMs >= chunkGapMs) {
                    throw GlassesPhotoTransferException(
                        "$device photo stream stalled after ${idleMs}ms without a packet" + stateSuffix(),
                    )
                }
            }
        }
    }

    private fun stateSuffix(): String = diagnostics?.invoke()?.let { " [$it]" }.orEmpty()

    private companion object {
        /** How often to re-check the stream state while waiting for the first packet. */
        const val FIRST_PACKET_POLL_MS = 100L
        const val CHUNK_POLL_MS = 100L
    }
}
