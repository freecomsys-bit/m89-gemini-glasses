package com.parkjunuk.m89assistant.ble

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream

/** A photo capture that failed in a way the UI should explain, rather than retry blindly. */
open class GlassesPhotoTransferException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * Packet assemblers bound memory; consumers additionally require a complete JPEG and full decode.
 * This is the validation the sixth-patch build used for every M89-S photo.
 */
object GlassesPhotoValidation {
    const val MAX_IMAGE_BYTES = PHOTO_MAX_IMAGE_BYTES

    fun isCompleteJpeg(bytes: ByteArray): Boolean =
        bytes.size in 4..MAX_IMAGE_BYTES && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
            bytes[bytes.lastIndex - 1] == 0xFF.toByte() && bytes[bytes.lastIndex] == 0xD9.toByte() &&
            (BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { it.recycle(); true } ?: false)

    fun requireJpeg(bytes: ByteArray): ByteArray {
        if (!isCompleteJpeg(bytes)) {
            throw GlassesPhotoTransferException("Glasses returned an incomplete or invalid JPEG")
        }
        return bytes
    }

    /**
     * The vendor names an AI photo `.png` but never states the container, so accept a complete
     * JPEG as is and convert a PNG stream into JPEG for the AI request. Chunk padding before the
     * image and CRC bytes after its EOI are trimmed to the container.
     */
    fun toJpegOrNull(bytes: ByteArray): ByteArray? {
        if (isCompleteJpeg(bytes)) return bytes
        val jpegStart = findJpegStart(bytes)
        if (jpegStart >= 0) {
            val end = findJpegEnd(bytes, jpegStart)
            val slice = bytes.copyOfRange(jpegStart, if (end > 0) end else bytes.size)
            if (slice.size > MAX_IMAGE_BYTES) return null
            val bitmap = BitmapFactory.decodeByteArray(slice, 0, slice.size) ?: return null
            return try {
                if (end > 0) slice else encode(bitmap, 95)
            } finally {
                bitmap.recycle()
            }
        }
        val pngStart = findPngStart(bytes)
        if (pngStart >= 0) {
            val end = findPngEnd(bytes, pngStart)
            val slice = bytes.copyOfRange(pngStart, if (end > 0) end else bytes.size)
            if (slice.size > MAX_IMAGE_BYTES) return null
            val bitmap = BitmapFactory.decodeByteArray(slice, 0, slice.size) ?: return null
            return try {
                encode(bitmap, 92)
            } finally {
                bitmap.recycle()
            }
        }
        return null
    }

    private fun encode(bitmap: Bitmap, quality: Int): ByteArray? {
        val out = ByteArrayOutputStream(bitmap.byteCount.coerceIn(1024, MAX_IMAGE_BYTES))
        return if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) out.toByteArray() else null
    }

    /** Index of the JPEG SOI (`FF D8 FF`) near the start, or -1. */
    private fun findJpegStart(bytes: ByteArray): Int {
        val limit = (bytes.size - 3).coerceAtMost(CONTAINER_SEARCH_BYTES)
        var i = 0
        while (i <= limit) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xD8.toByte() && bytes[i + 2] == 0xFF.toByte()) return i
            i++
        }
        return -1
    }

    /** Index just past the last EOI (`FF D9`), or -1 when the stream is truncated. */
    private fun findJpegEnd(bytes: ByteArray, from: Int): Int {
        var i = bytes.size - 2
        while (i > from) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xD9.toByte()) return i + 2
            i--
        }
        return -1
    }

    private fun findPngStart(bytes: ByteArray): Int {
        val limit = (bytes.size - PNG_SIGNATURE.size).coerceAtMost(CONTAINER_SEARCH_BYTES)
        var i = 0
        while (i <= limit) {
            if (PNG_SIGNATURE.indices.all { bytes[i + it] == PNG_SIGNATURE[it] }) return i
            i++
        }
        return -1
    }

    private fun findPngEnd(bytes: ByteArray, from: Int): Int {
        var i = bytes.size - PNG_END.size
        while (i > from) {
            if (PNG_END.indices.all { bytes[i + it] == PNG_END[it] }) return i + PNG_END.size
            i--
        }
        return -1
    }

    private const val CONTAINER_SEARCH_BYTES = 512
    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val PNG_END = byteArrayOf(0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())
}

/**
 * Orders one shutter, waits for the AA15 assembly and drains the tail, keeping the vendor's
 * timing: open the AI/audio session, settle 500 ms, send the AI shutter, resend only while the
 * file channel stays silent. Ported from the verified `NativeGlassesPhotoCapture`.
 */
class GlassesPhotoTransfer(
    private val deviceName: String,
    private val connected: () -> Boolean,
    private val trigger: suspend () -> Unit,
    private val resetStream: () -> Unit,
    private val normalizeImage: (ByteArray) -> ByteArray? = GlassesPhotoValidation::toJpegOrNull,
    private val quietMs: Long = 750,
    private val drainLimitMs: Long = 2_000,
    private val chunkGapMs: Long = 6_000,
    private val diagnostics: () -> String = { "" },
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private val lease = Mutex()

    private val lock = Any()
    private var attempt: CompletableDeferred<ByteArray>? = null
    private var lastPacketAt = 0L
    private var packetCount = 0L
    private var draining = false

    fun onPacket() = synchronized(lock) {
        lastPacketAt = clock()
        packetCount++
    }

    /** True means this frame belongs to the active capture and must not become a stray photo. */
    fun onPhoto(image: ByteArray): Boolean = synchronized(lock) {
        lastPacketAt = clock()
        val current = attempt
        if (current != null) {
            current.complete(image.copyOf())
            true
        } else {
            draining
        }
    }

    fun onFailure(message: String) = synchronized(lock) {
        attempt?.completeExceptionally(GlassesPhotoTransferException(message))
        Unit
    }

    suspend fun capture(timeoutMs: Long): ByteArray = lease.withLock {
        check(connected()) { "$deviceName 안경이 연결되어 있지 않습니다" }
        val result = CompletableDeferred<ByteArray>()
        try {
            resetStream()
            val packetsBefore = synchronized(lock) {
                lastPacketAt = clock()
                attempt = result
                packetCount
            }
            val raw = withTimeoutOrNull(timeoutMs) {
                trigger() // The write/ack shares the SAME bounded capture deadline.
                awaitImage(result, packetsBefore)
            } ?: throw GlassesPhotoTransferException(
                "$deviceName 사진 전송 시간 초과" + stateSuffix(),
            )
            normalizeImage(raw)
                ?: throw GlassesPhotoTransferException("$deviceName 사진 형식이 올바르지 않습니다" + stateSuffix())
        } catch (error: TimeoutCancellationException) {
            throw GlassesPhotoTransferException("$deviceName 사진 명령 시간 초과" + stateSuffix(), error)
        } catch (error: CancellationException) {
            throw error
        } catch (error: GlassesPhotoTransferException) {
            throw error
        } catch (error: Exception) {
            throw GlassesPhotoTransferException(
                "$deviceName 사진 촬영 실패: ${error.message}" + stateSuffix(),
                error,
            )
        } finally {
            synchronized(lock) {
                attempt = null
                draining = true
            }
            withContext(NonCancellable) {
                try {
                    val started = clock()
                    while (clock() - synchronized(lock) { maxOf(started, lastPacketAt) } < quietMs &&
                        clock() - started < drainLimitMs
                    ) {
                        delay(minOf(quietMs, 50))
                    }
                } finally {
                    resetStream()
                    synchronized(lock) { draining = false }
                }
            }
        }
    }

    private suspend fun awaitImage(current: CompletableDeferred<ByteArray>, packetsBefore: Long): ByteArray {
        var firstPacketSeen = false
        while (true) {
            val image = withTimeoutOrNull(POLL_MS) { current.await() }
            if (image != null) return image
            if (!firstPacketSeen) {
                firstPacketSeen = synchronized(lock) { packetCount } > packetsBefore
                continue
            }
            if (chunkGapMs > 0) {
                val idleMs = clock() - synchronized(lock) { lastPacketAt }
                if (idleMs >= chunkGapMs) {
                    throw GlassesPhotoTransferException(
                        "$deviceName 사진 스트림이 ${idleMs}ms 동안 끊겼습니다" + stateSuffix(),
                    )
                }
            }
        }
    }

    private fun stateSuffix(): String = diagnostics().let { if (it.isBlank()) "" else " [$it]" }

    private companion object {
        const val POLL_MS = 100L
    }
}
