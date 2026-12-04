package com.parkjunuk.eartranslator.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 📸 One photo from the phone's own back camera, with no screen switch and no preview screen.
 *
 * 1.0.5 replaces the glasses camera with the phone the user already has: 1024 px of sharp JPEG
 * instead of a 320×180 frame, which is what makes a menu, a price tag or a sign readable. A
 * Camera2 still capture is opened for the single shot, aimed with a continuous autofocus request,
 * decoded, turned upright with the sensor orientation, scaled to [MAX_DIMENSION] and compressed
 * back to JPEG. Nothing is shown on screen and no file is written to the gallery.
 *
 * Every step has a timeout and every handle is released in `finally`: a camera that is slow, busy
 * or refused must give the AI 비서 `null` (the model then says it could not see) instead of
 * blocking the conversation or crashing the app.
 */
object SmartPhoneCamera {
    private const val TAG = "SmartPhoneCamera"

    /** The long side of the picture handed to the model. Enough for small print, small for upload. */
    const val MAX_DIMENSION = 1024
    private const val JPEG_QUALITY = 88
    private const val OPEN_TIMEOUT_S = 4L
    private const val SESSION_TIMEOUT_S = 4L
    private const val CAPTURE_TIMEOUT_S = 6L
    private const val WARM_UP_MS = 350L
    private const val MAX_SENSOR_PIXELS = 2_000_000

    /** One captured picture and the size it ended up as, for the "최근 사진" card. */
    class Photo(val jpeg: ByteArray, val width: Int, val height: Int)

    private val lock = Mutex()

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Takes one photo. Serialized by a mutex because a phone has one camera: 📸, 🔍 and the AI's
     * own `take_photo` call can overlap, and two `openCamera` calls on one id would fail.
     */
    suspend fun capture(
        context: Context,
        maxDimension: Int = MAX_DIMENSION,
    ): Photo? = withContext(Dispatchers.IO) {
        lock.withLock {
            runCatching { captureLocked(context.applicationContext, maxDimension) }
                .onFailure { Log.w(TAG, "capture failed: ${it.message}") }
                .getOrNull()
        }
    }

    private fun captureLocked(context: Context, maxDimension: Int): Photo? {
        if (!hasPermission(context)) {
            Log.w(TAG, "no CAMERA permission")
            return null
        }
        val manager = context.getSystemService(CameraManager::class.java) ?: return null
        val cameraId = pickBackCamera(manager) ?: return null
        val characteristics = manager.getCameraCharacteristics(cameraId)
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val size = pickSize(map.getOutputSizes(ImageFormat.JPEG)) ?: return null
        val previewSize = pickPreviewSize(map.getOutputSizes(SurfaceTexture::class.java))
        val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0

        val thread = HandlerThread("phone-camera-capture").apply { start() }
        val handler = Handler(thread.looper)
        var texture: SurfaceTexture? = null
        var previewSurface: Surface? = null
        var reader: ImageReader? = null
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var jpeg: ByteArray? = null
        try {
            val latch = CountDownLatch(1)
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).also { target ->
                target.setOnImageAvailableListener({ source ->
                    val image = runCatching { source.acquireLatestImage() }.getOrNull()
                    if (image != null) {
                        image.use {
                            val buffer = it.planes[0].buffer
                            jpeg = ByteArray(buffer.remaining()).also { out -> buffer.get(out) }
                        }
                        latch.countDown()
                    }
                }, handler)
            }
            val deviceLatch = CountDownLatch(1)
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        device = camera
                        deviceLatch.countDown()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                        deviceLatch.countDown()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.w(TAG, "camera error $error")
                        runCatching { camera.close() }
                        deviceLatch.countDown()
                    }
                },
                handler,
            )
            if (!deviceLatch.await(OPEN_TIMEOUT_S, TimeUnit.SECONDS)) {
                Log.w(TAG, "camera open timed out")
                return null
            }
            val camera = device ?: return null
            val sessionLatch = CountDownLatch(1)
            val surface = reader.surface
            // A preview surface is what lets auto-exposure and auto-focus settle before the still
            // capture; it is never shown (a SurfaceTexture with no view attached).
            previewSize?.let { previewSizeValue ->
                runCatching {
                    SurfaceTexture(0).also { created ->
                        texture = created
                        created.setDefaultBufferSize(previewSizeValue.width, previewSizeValue.height)
                        previewSurface = Surface(created)
                    }
                }.getOrNull()
            }
            val targets = listOfNotNull(surface, previewSurface)
            camera.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(configured: CameraCaptureSession) {
                        session = configured
                        sessionLatch.countDown()
                    }

                    override fun onConfigureFailed(failed: CameraCaptureSession) {
                        Log.w(TAG, "capture session configure failed")
                        sessionLatch.countDown()
                    }
                },
                handler,
            )
            if (!sessionLatch.await(SESSION_TIMEOUT_S, TimeUnit.SECONDS)) {
                Log.w(TAG, "capture session timed out")
                return null
            }
            val configured = session ?: return null
            // A short repeating preview lets the auto-exposure and auto-focus settle: a still
            // request sent the instant the session is configured is often dark or out of focus.
            if (previewSurface != null) {
                runCatching {
                    val warmUp = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(previewSurface!!)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    }.build()
                    configured.setRepeatingRequest(warmUp, null, handler)
                }
            }
            if (WARM_UP_MS > 0) runCatching { Thread.sleep(WARM_UP_MS) }
            runCatching { configured.stopRepeating() }
            val request: CaptureRequest = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
                // The picture is rotated in software below, so the JPEG stays in sensor order.
                set(CaptureRequest.JPEG_ORIENTATION, 0)
                set(CaptureRequest.JPEG_QUALITY, 95)
            }.build()
            configured.capture(request, null, handler)
            if (!latch.await(CAPTURE_TIMEOUT_S, TimeUnit.SECONDS)) {
                Log.w(TAG, "capture timed out")
                return null
            }
            val raw = jpeg ?: return null
            return reduce(raw, sensorOrientation, maxDimension)
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching { previewSurface?.release() }
            runCatching { texture?.release() }
            runCatching { thread.quitSafely() }
        }
    }

    /** The smallest preview size at least 640 px wide: warming the sensor, not showing a picture. */
    private fun pickPreviewSize(sizes: Array<Size>?): Size? {
        if (sizes.isNullOrEmpty()) return null
        return sizes.filter { it.width >= 640 }
            .minByOrNull { it.width.toLong() * it.height }
            ?: sizes.minByOrNull { it.width.toLong() * it.height }
    }

    private fun pickBackCamera(manager: CameraManager): String? = runCatching {
        val ids = manager.cameraIdList
        ids.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: ids.firstOrNull()
    }.getOrNull()

    /** The sharpest JPEG size that stays near [MAX_SENSOR_PIXELS]: the model needs detail, not 50 MP. */
    private fun pickSize(sizes: Array<Size>?): Size? {
        if (sizes.isNullOrEmpty()) return null
        val withinBudget = sizes.filter { it.width.toLong() * it.height <= MAX_SENSOR_PIXELS }
        return (withinBudget.takeIf { it.isNotEmpty() } ?: sizes.toList())
            .maxByOrNull { it.width.toLong() * it.height }
    }

    /**
     * Decodes the sensor JPEG without ever holding the full bitmap, turns it upright with
     * [sensorOrientation], scales the long side to [maxDimension] and re-compresses it.
     */
    fun reduce(raw: ByteArray, sensorOrientation: Int, maxDimension: Int = MAX_DIMENSION): Photo? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
        }
        val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, decodeOptions) ?: return null
        val upright = if (sensorOrientation % 360 == 0) {
            decoded
        } else {
            val matrix = Matrix().apply { postRotate(sensorOrientation.toFloat()) }
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                .also { if (it !== decoded) decoded.recycle() }
        }
        val longSide = maxOf(upright.width, upright.height)
        val scaled = if (longSide > maxDimension) {
            val ratio = maxDimension.toFloat() / longSide
            val width = (upright.width * ratio).toInt().coerceAtLeast(1)
            val height = (upright.height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(upright, width, height, true)
                .also { if (it !== upright) upright.recycle() }
        } else {
            upright
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        val width = scaled.width
        val height = scaled.height
        scaled.recycle()
        val bytes = out.toByteArray()
        return if (bytes.isEmpty()) null else Photo(bytes, width, height)
    }

    /** The power of two that keeps the decoded bitmap just above [maxDimension]. */
    fun sampleSize(width: Int, height: Int, maxDimension: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= maxDimension) sample *= 2
        return sample
    }
}
