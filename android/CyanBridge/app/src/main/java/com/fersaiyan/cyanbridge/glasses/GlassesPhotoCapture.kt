package com.fersaiyan.cyanbridge.glasses

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import java.io.ByteArrayOutputStream

open class GlassesPhotoTransferException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Shared camera ownership across native transports and the HeyCyan SDK. */
object GlassesPhotoCapture {
    private const val TAG = "GlassesPhotoCapture"

    class Lease internal constructor(
        val device: DeviceClass,
        internal val permit: BackgroundGlassesCommandPermit,
        private val job: Job,
    ) {
        fun ensureActive() {
            check(job.isActive && GlassesSessionCoordinator.isBackgroundCommandActive(permit)) {
                "Photo capture ownership expired"
            }
        }

        internal fun cancel() { job.cancel(CancellationException("$device photo transport disconnected")) }
    }

    private var active: Lease? = null

    @Synchronized fun isCapturing(device: DeviceClass): Boolean = active?.device == device
    @Synchronized fun currentDevice(): DeviceClass? = active?.device

    /** Cancel only this transport's capture; a disconnect must not unlock another device. */
    fun invalidate(device: DeviceClass) {
        val lease = synchronized(this) { active?.takeIf { it.device == device } }
        lease?.cancel()
    }

    suspend fun <T> withCapture(device: DeviceClass, block: suspend (Lease) -> T): T = coroutineScope {
        val permit = GlassesSessionCoordinator.tryAcquireBackgroundCommand(
            device = device,
            reason = "$device photo capture",
        ) ?: run {
            // Name the owner: a stuck slot is then identified from the failure text alone.
            val owners = GlassesSessionCoordinator.describe()
            Log.w(TAG, "Refused the $device photo capture; the glasses are busy: $owners")
            error("Glasses are busy with another operation [$owners]")
        }
        val lease = Lease(device, permit, currentCoroutineContext().job)
        try {
            synchronized(this@GlassesPhotoCapture) {
                check(active == null) { "Another photo capture is still cleaning up" }
                active = lease
            }
            block(lease)
        } finally {
            synchronized(this@GlassesPhotoCapture) { if (active === lease) active = null }
            GlassesSessionCoordinator.releaseBackgroundCommand(permit)
        }
    }
}

/** Packet assemblers bound memory; consumers additionally require a complete JPEG and full decode. */
object GlassesPhotoValidation {
    const val MAX_IMAGE_BYTES = 4 * 1024 * 1024

    fun isCompleteJpeg(bytes: ByteArray): Boolean =
        bytes.size in 4..MAX_IMAGE_BYTES && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
            bytes[bytes.lastIndex - 1] == 0xFF.toByte() && bytes.last() == 0xD9.toByte() &&
            (BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { it.recycle(); true } ?: false)

    fun requireJpeg(bytes: ByteArray): ByteArray {
        if (!isCompleteJpeg(bytes)) throw GlassesPhotoTransferException("Glasses returned an incomplete or invalid JPEG")
        return bytes
    }

    /**
     * The vendor names an AI photo `.png` but never states the container, so accept a complete
     * JPEG as is and convert a PNG stream into JPEG for the AI request.
     *
     * The AA15 stream is assembled from BLE chunks, so it may carry chunk padding before the image
     * and CRC bytes after its EOI. Trimming to the container and decoding what is there is what
     * makes a real capture usable; a truncated JPEG still shows the frame, so it is re-encoded into
     * a well-formed one instead of being rejected.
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
