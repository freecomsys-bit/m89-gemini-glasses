package com.parkjunuk.eartranslator.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 📸 One photo from the phone's own back camera, with no screen switch and no preview screen.
 *
 * 1.0.5 replaces the glasses camera with the phone the user already has: a still instead of a
 * 320×180 frame, which is what makes a menu, a price tag or a sign readable. A Camera2 still
 * capture is opened for the single shot, focused with an explicit AF precapture, decoded, turned
 * upright with the sensor orientation, scaled to [MAX_DIMENSION] and compressed back to JPEG.
 * Nothing is shown on screen and no file is written to the gallery.
 *
 * 1.0.14 raises what "readable" means. 1.0.5–1.0.13 handed the model 1024 px at quality 88, which
 * the user found too soft for a medicine bottle's small print: the picture is now 1920 px at
 * quality 92 ([PhotoQuality]), shot from a sensor frame of up to [MAX_SENSOR_PIXELS] rather than
 * 2 MP, and the lens is locked on the scene with `AF_TRIGGER_START` before the shutter instead of
 * trusting whatever continuous autofocus had reached.
 *
 * 1.0.8 fixes the black picture: 1.0.5–1.0.7 warmed an off-screen `SurfaceTexture` for a fixed
 * 350 ms and then shot, which on a Galaxy and many other phones is before auto-exposure has raised
 * the sensor gain — the JPEG came out a solid black rectangle and the vision model answered
 * "완전히 검은 단색 화면만 보입니다". The warm-up now waits for what actually matters:
 *
 *  - the preview runs on an [ImageReader] whose frames are read and closed as they arrive, so the
 *    stream never stalls on a full buffer queue and auto-exposure keeps running for the whole
 *    warm-up (a `SurfaceTexture` nobody draws counts a few frames and then stops);
 *  - it waits for at least [MIN_PREVIEW_FRAMES] real frames **and** a `CONTROL_AE_STATE` of
 *    CONVERGED/LOCKED, which normally happens between [MIN_WARM_UP_MS] and [MAX_WARM_UP_MS];
 *  - never less than [MIN_WARM_UP_MS], and never more than [MAX_WARM_UP_MS] even if AE refuses to
 *    converge (a dark room still has to produce a picture);
 *  - the still request itself names AE and AF, with auto flash when the phone has one;
 *  - and a frame that still averages under [PhotoBrightness.NEARLY_BLACK_LUMA] of 255 is not
 *    returned as it is: the preview runs [DARK_RETRY_DELAY_MS] longer, then one retake is made with
 *    +2 EV of compensation.
 *
 * Every step has a timeout and every handle is released in `finally`: a camera that is slow, busy
 * or refused must give the AI 비서 `null` (the model then says it could not see) instead of
 * blocking the conversation or crashing the app.
 */
object SmartPhoneCamera {
    private const val TAG = "SmartPhoneCamera"

    /** The long side of the picture handed to the model: enough for a label's small print. */
    const val MAX_DIMENSION = PhotoQuality.MAX_DIMENSION
    private const val JPEG_QUALITY = PhotoQuality.JPEG_QUALITY
    private const val OPEN_TIMEOUT_S = 4L
    private const val SESSION_TIMEOUT_S = 4L
    private const val CAPTURE_TIMEOUT_S = 6L

    /** How long the one AF precapture may take before the still is taken anyway. */
    const val FOCUS_TIMEOUT_MS = 700L

    /** Preview frames that must reach the surface before the still: fewer is the black frame. */
    const val MIN_PREVIEW_FRAMES = 4

    /** The shortest and longest warm-up: AE converges quickly in daylight, never this quickly. */
    const val MIN_WARM_UP_MS = 700L
    const val MAX_WARM_UP_MS = 1_200L
    private const val WARM_UP_POLL_MS = 50L

    /** After a black frame: this much more preview light, then exactly one retake. */
    const val DARK_RETRY_DELAY_MS = 400L
    const val MAX_DARK_RETRIES = 1

    /** +2 EV on the retake: 4× the light of a frame that was black, still the same scene. */
    private const val DARK_RETRY_EXPOSURE_STEPS = 2

    /**
     * The largest sensor JPEG worth decoding: around 4 MP, which is still sharper than the 1920 px
     * picture that comes out of it. A 50 MP sensor frame costs seconds and hundreds of MB to decode
     * and adds nothing to a 1920 px picture.
     */
    private const val MAX_SENSOR_PIXELS = 4_000_000

    /** One captured picture and the size it ended up as, for the "최근 사진" card. */
    class Photo(val jpeg: ByteArray, val width: Int, val height: Int)

    private val lock = Mutex()

    /**
     * True while a [PhotoPreviewSession] holds the phone camera for its viewfinder.
     *
     * A phone has one camera: while the user is looking through the viewfinder, an off-screen
     * capture (📸 pressed again, or the AI's own `take_photo`) may not steal it. Such a capture
     * returns `null` at once instead of waiting for the viewfinder to close, so the AI answers "I
     * could not take the picture" rather than hanging until the user presses 취소.
     */
    @Volatile
    var viewfinderActive: Boolean = false
        internal set

    /** Runs [block] with the phone camera to itself: a capture and the viewfinder never overlap. */
    internal suspend fun <T> lockCamera(block: suspend () -> T): T =
        withContext(Dispatchers.IO) { lock.withLock { block() } }

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Whether the preview has done its job, as plain arithmetic so the rule has a unit test.
     *
     * [MIN_WARM_UP_MS] is unconditional; after that, either enough frames arrived *and* AE says it
     * converged, or [MAX_WARM_UP_MS] has passed and the photo is taken with whatever AE reached.
     */
    fun warmUpDone(previewFrames: Int, aeSettled: Boolean, elapsedMs: Long): Boolean =
        elapsedMs >= MIN_WARM_UP_MS &&
            ((previewFrames >= MIN_PREVIEW_FRAMES && aeSettled) || elapsedMs >= MAX_WARM_UP_MS)

    /**
     * Whether the lens has finished focusing on the scene, as plain arithmetic for a unit test.
     *
     * After `AF_TRIGGER_START` the camera walks `ACTIVE_SCAN → FOCUSED_LOCKED`, or gives up at
     * `NOT_FOCUSED_LOCKED`. Passive focus (continuous AF) reports `PASSIVE_FOCUSED` when the scene
     * happens to be sharp. Only the two "focused" states are worth waiting further for; the shot is
     * taken with whatever focus was reached when [FOCUS_TIMEOUT_MS] runs out.
     */
    fun focusLocked(afState: Int): Boolean =
        afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
            afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED

    /**
     * Takes one photo. Serialized by a mutex because a phone has one camera: 📸, 🔍 and the AI's
     * own `take_photo` call can overlap, and two `openCamera` calls on one id would fail.
     */
    suspend fun capture(
        context: Context,
        maxDimension: Int = MAX_DIMENSION,
    ): Photo? = withContext(Dispatchers.IO) {
        if (viewfinderActive) {
            Log.w(TAG, "capture skipped: the viewfinder holds the camera")
            return@withContext null
        }
        lock.withLock {
            runCatching { captureLocked(context.applicationContext, maxDimension) }
                .onFailure { Log.w(TAG, "capture failed: ${it.message}") }
                .getOrNull()
        }
    }

    /** One still capture in flight: the ImageReader thread fills [jpeg] and opens [latch]. */
    internal class Shot {
        val latch = CountDownLatch(1)

        @Volatile var jpeg: ByteArray? = null
    }

    /** One already-configured capture session, or `null` when the device refused the targets. */
    internal fun openSession(
        camera: CameraDevice,
        targets: List<Surface>,
        handler: Handler,
    ): CameraCaptureSession? {
        val latch = CountDownLatch(1)
        val holder = AtomicReference<CameraCaptureSession?>(null)
        val opened = runCatching {
            camera.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(configured: CameraCaptureSession) {
                        holder.set(configured)
                        latch.countDown()
                    }

                    override fun onConfigureFailed(failed: CameraCaptureSession) {
                        Log.w(TAG, "capture session configure failed (${targets.size} targets)")
                        latch.countDown()
                    }
                },
                handler,
            )
        }.onFailure { Log.w(TAG, "createCaptureSession threw: ${it.message}") }.isSuccess
        if (!opened) return null
        if (!latch.await(SESSION_TIMEOUT_S, TimeUnit.SECONDS)) {
            Log.w(TAG, "capture session timed out")
            return null
        }
        return holder.get()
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
        val previewSize = pickPreviewSize(map.getOutputSizes(ImageFormat.YUV_420_888))
        val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val hasFlash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val compensationUpper = runCatching {
            characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.upper ?: 0
        }.getOrDefault(0)

        val thread = HandlerThread("phone-camera-capture").apply { start() }
        val handler = Handler(thread.looper)
        var previewReader: ImageReader? = null
        var reader: ImageReader? = null
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        val shots = AtomicReference<Shot?>(null)
        val frames = AtomicInteger(0)
        try {
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2).also { target ->
                target.setOnImageAvailableListener({ source ->
                    val image = runCatching { source.acquireLatestImage() }.getOrNull()
                    if (image != null) {
                        image.use {
                            val buffer = it.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining()).also { out -> buffer.get(out) }
                            shots.get()?.let { shot ->
                                shot.jpeg = bytes
                                shot.latch.countDown()
                            }
                        }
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
            val surface = reader.surface
            // The preview is what lets auto-exposure and auto-focus settle before the still. Its
            // frames are never shown and never encoded: each one is dropped as soon as it arrives,
            // which is also what keeps the buffer queue empty so the stream keeps producing.
            previewSize?.let { previewSizeValue ->
                previewReader = runCatching {
                    ImageReader.newInstance(
                        previewSizeValue.width,
                        previewSizeValue.height,
                        ImageFormat.YUV_420_888,
                        3,
                    ).also { target ->
                        target.setOnImageAvailableListener({ source ->
                            val image = runCatching { source.acquireLatestImage() }.getOrNull()
                            if (image != null) {
                                image.close()
                                frames.incrementAndGet()
                            }
                        }, handler)
                    }
                }.onFailure { Log.w(TAG, "no preview reader: ${it.message}") }.getOrNull()
            }
            val previewSurface = previewReader?.surface
            var configured = openSession(camera, listOfNotNull(surface, previewSurface), handler)
            if (configured == null && previewSurface != null) {
                // A device that refuses the preview stream still has to give one photo.
                Log.w(TAG, "retrying the session without preview")
                configured = openSession(camera, listOf(surface), handler)
            }
            val active = configured ?: return null
            session = active

            // ── warm-up: real frames and a converged auto-exposure, not a fixed sleep ──────────
            val aeSettled = AtomicBoolean(false)
            val aeCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult,
                ) {
                    val state = result.get(CaptureResult.CONTROL_AE_STATE)
                    if (state == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                        state == CaptureResult.CONTROL_AE_STATE_LOCKED
                    ) {
                        aeSettled.set(true)
                    }
                }
            }
            val startWarmUp = {
                if (previewSurface != null) {
                    runCatching {
                        val warmUp = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        }.build()
                        active.setRepeatingRequest(warmUp, aeCallback, handler)
                    }.onFailure { Log.w(TAG, "warm-up request failed: ${it.message}") }
                }
            }
            startWarmUp()
            val startedAt = SystemClock.elapsedRealtime()
            while (!warmUpDone(frames.get(), aeSettled.get(), SystemClock.elapsedRealtime() - startedAt)) {
                Thread.sleep(WARM_UP_POLL_MS)
            }
            Log.i(
                TAG,
                "warm-up done: frames=${frames.get()} aeSettled=${aeSettled.get()} " +
                    "elapsed=${SystemClock.elapsedRealtime() - startedAt}ms",
            )
            runCatching { active.stopRepeating() }

            // ── focus: lock the lens on what is in front of it before the shutter ─────────────
            // Continuous autofocus only promises that the lens is somewhere near the scene, and a
            // still taken mid-hunt is the other half of why 1.0.13's photos were soft. One
            // AF precapture trigger, waited on for at most FOCUS_TIMEOUT_MS (and skipped on a
            // device with no preview stream to trigger on), gives the still a lens at rest.
            previewSurface?.let { target -> lockFocus(camera, active, target, handler) }

            var raw = shoot(camera, active, surface, handler, shots, hasFlash, 0)
            if (raw == null) {
                Log.w(TAG, "capture produced no JPEG")
                return null
            }
            var luma = lumaOfJpeg(raw)
            var retries = 0
            while (PhotoBrightness.needsRetake(luma) && retries < MAX_DARK_RETRIES) {
                Log.w(TAG, "frame is nearly black (luma=$luma); retaking (${retries + 1}/$MAX_DARK_RETRIES)")
                // Let AE raise the gain again through the preview before the retake.
                startWarmUp()
                runCatching { Thread.sleep(DARK_RETRY_DELAY_MS) }
                runCatching { active.stopRepeating() }
                retries++
                val steps = if (compensationUpper >= DARK_RETRY_EXPOSURE_STEPS) DARK_RETRY_EXPOSURE_STEPS else 0
                val retake = shoot(camera, active, surface, handler, shots, hasFlash, steps) ?: break
                raw = retake
                luma = lumaOfJpeg(raw)
                Log.i(TAG, "retake luma=$luma")
            }
            return reduce(raw, sensorOrientation, maxDimension)
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { reader?.close() }
            runCatching { previewReader?.close() }
            runCatching { thread.quitSafely() }
        }
    }

    /**
     * One AF precapture on the preview stream, waited on until the lens reports focused or
     * [FOCUS_TIMEOUT_MS] passes. Failures are only logged: a phone whose AF refuses still has to
     * take the picture.
     */
    internal fun lockFocus(
        camera: CameraDevice,
        session: CameraCaptureSession,
        previewSurface: Surface,
        handler: Handler,
    ) {
        val afState = AtomicInteger(CaptureResult.CONTROL_AF_STATE_INACTIVE)
        val startedAt = SystemClock.elapsedRealtime()
        runCatching {
            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }.build()
            session.capture(
                request,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        result.get(CaptureResult.CONTROL_AF_STATE)?.let { afState.set(it) }
                    }
                },
                handler,
            )
        }.onFailure { Log.w(TAG, "AF precapture failed: ${it.message}") }
        while (!focusLocked(afState.get()) &&
            SystemClock.elapsedRealtime() - startedAt < FOCUS_TIMEOUT_MS
        ) {
            Thread.sleep(WARM_UP_POLL_MS)
        }
        Log.i(TAG, "focus: afState=${afState.get()} (${SystemClock.elapsedRealtime() - startedAt}ms)")
    }

    /**
     * One still capture on an already configured session. AE and AF are named explicitly so the
     * shot itself is metered for a still (and the flash fires by itself in a dark room when the
     * phone has one), and [exposureSteps] only moves on the retake of a black frame. AF stays in
     * AUTO: [lockFocus] has already moved the lens to its focus position, and AUTO does not hunt
     * again the way CONTINUOUS_PICTURE would at the moment of capture.
     */
    internal fun shoot(
        camera: CameraDevice,
        session: CameraCaptureSession,
        surface: Surface,
        handler: Handler,
        shots: AtomicReference<Shot?>,
        hasFlash: Boolean,
        exposureSteps: Int,
    ): ByteArray? {
        val shot = Shot().also { shots.set(it) }
        val request = runCatching {
            camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                set(
                    CaptureRequest.CONTROL_AE_MODE,
                    if (hasFlash) {
                        CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                    } else {
                        CaptureRequest.CONTROL_AE_MODE_ON
                    },
                )
                if (exposureSteps != 0) {
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, exposureSteps)
                }
                set(CaptureRequest.CONTROL_CAPTURE_INTENT, CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE)
                // The picture is rotated in software below, so the JPEG stays in sensor order.
                set(CaptureRequest.JPEG_ORIENTATION, 0)
                set(CaptureRequest.JPEG_QUALITY, 95)
            }.build()
        }.getOrNull() ?: return null
        runCatching { session.capture(request, null, handler) }
            .onFailure { Log.w(TAG, "still capture failed: ${it.message}") }
        if (!shot.latch.await(CAPTURE_TIMEOUT_S, TimeUnit.SECONDS)) {
            Log.w(TAG, "capture timed out")
            shots.compareAndSet(shot, null)
            return null
        }
        // A late frame from this shot must not be mistaken for the next one (the retake).
        shots.compareAndSet(shot, null)
        return shot.jpeg
    }

    /**
     * The average luminance of a captured JPEG, or `null` when it cannot be sampled.
     *
     * The picture is decoded at roughly 96 px on the long side — the mean of a few thousand pixels
     * separates a black frame from a dim room as well as the whole 12 MP would, and costs nothing
     * while the user waits for the answer.
     */
    internal fun lumaOfJpeg(jpeg: ByteArray): Double? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 96) sample *= 2
        val small = BitmapFactory.decodeByteArray(
            jpeg,
            0,
            jpeg.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        val pixels = IntArray(small.width * small.height)
        small.getPixels(pixels, 0, small.width, 0, 0, small.width, small.height)
        small.recycle()
        return PhotoBrightness.averageLuminance(pixels)
    }

    /** The smallest preview size at least 640 px wide: warming the sensor, not showing a picture. */
    private fun pickPreviewSize(sizes: Array<Size>?): Size? {
        if (sizes.isNullOrEmpty()) return null
        return sizes.filter { it.width >= 640 }
            .minByOrNull { it.width.toLong() * it.height }
            ?: sizes.minByOrNull { it.width.toLong() * it.height }
    }

    internal fun pickBackCamera(manager: CameraManager): String? = runCatching {
        val ids = manager.cameraIdList
        ids.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: ids.firstOrNull()
    }.getOrNull()

    /** The sharpest JPEG size that stays near [MAX_SENSOR_PIXELS]: the model needs detail, not 50 MP. */
    internal fun pickSize(sizes: Array<Size>?): Size? {
        if (sizes.isNullOrEmpty()) return null
        val withinBudget = sizes.filter { it.width.toLong() * it.height <= MAX_SENSOR_PIXELS }
        return (withinBudget.takeIf { it.isNotEmpty() } ?: sizes.toList())
            .maxByOrNull { it.width.toLong() * it.height }
    }

    /**
     * 📸 on the live socket: the picture itself when it is small enough, otherwise a 1280 px / 85
     * copy of it, so a slow connection is not asked to carry a megabyte before the AI answers.
     * The sharp original is what stays in 최근 사진 and what 🔍 reads.
     */
    fun shrinkForLive(jpeg: ByteArray): ByteArray {
        if (!PhotoQuality.needsLiveCopy(jpeg.size)) return jpeg
        val reduced = reduce(
            raw = jpeg,
            rotationDegrees = 0,
            maxDimension = PhotoQuality.LIVE_MAX_DIMENSION,
            quality = PhotoQuality.LIVE_JPEG_QUALITY,
        ) ?: return jpeg
        Log.i(TAG, "live copy ${jpeg.size}B -> ${reduced.jpeg.size}B (${reduced.width}x${reduced.height})")
        return reduced.jpeg
    }

    /**
     * Decodes the sensor JPEG without ever holding the full bitmap, turns it upright by
     * [rotationDegrees] (the sensor orientation of a blind capture, or the `ImageInfo` rotation of
     * an `ImageCapture` still), scales the long side to [maxDimension] and re-compresses it.
     */
    fun reduce(
        raw: ByteArray,
        rotationDegrees: Int,
        maxDimension: Int = MAX_DIMENSION,
        quality: Int = JPEG_QUALITY,
    ): Photo? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
        }
        val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, decodeOptions) ?: return null
        val turned = ((rotationDegrees % 360) + 360) % 360
        val upright = if (turned == 0) {
            decoded
        } else {
            val matrix = Matrix().apply { postRotate(turned.toFloat()) }
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                .also { if (it !== decoded) decoded.recycle() }
        }
        val (width, height) = PhotoQuality.fit(upright.width, upright.height, maxDimension)
        val scaled = if (width != upright.width || height != upright.height) {
            Bitmap.createScaledBitmap(upright, width, height, true)
                .also { if (it !== upright) upright.recycle() }
        } else {
            upright
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        val outWidth = scaled.width
        val outHeight = scaled.height
        scaled.recycle()
        val bytes = out.toByteArray()
        return if (bytes.isEmpty()) null else Photo(bytes, outWidth, outHeight)
    }

    /** The power of two that keeps the decoded bitmap just above [maxDimension]. */
    fun sampleSize(width: Int, height: Int, maxDimension: Int): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= maxDimension) sample *= 2
        return sample
    }
}
