package com.parkjunuk.eartranslator.live

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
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
import android.view.WindowManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The viewfinder of 1.0.13: the phone's back camera showing a live picture, and one sharp still from
 * exactly that picture when the user presses the shutter.
 *
 * 1.0.5–1.0.12 shot blind. 📸 and 🔍 opened the camera off screen, waited for auto-exposure, and
 * took whichever part of the scene the phone happened to be pointing at — the user's report was
 * that a medicine bottle came out half off the frame and blurry, because there was nothing to aim
 * with. Now the camera is opened here, its picture is drawn in a `TextureView`, and the shutter
 * captures the scene the user is actually looking at.
 *
 * The camera handle is held for as long as the viewfinder is open: [SmartPhoneCamera.lockCamera]
 * keeps a background capture (the AI's `take_photo`) from opening a second session on the same
 * camera id, and [SmartPhoneCamera.viewfinderActive] makes it fail at once instead of waiting.
 * Everything is released by [close], from any thread, exactly once — a phone camera left open is a
 * battery drain, a hot phone and a camera that the next 📸 cannot have.
 */
class PhotoPreviewSession(
    context: Context,
    private val onOpened: (width: Int, height: Int, rotationDegrees: Int) -> Unit,
    private val onFailed: (message: String) -> Unit,
) {
    private companion object {
        const val TAG = "PhotoPreviewSession"
        const val OPEN_TIMEOUT_S = 4L
        const val SETTLE_TIMEOUT_MS = 900L
        const val CLOSE_POLL_MS = 100L

        /** +2 EV on a retake, as in the blind capture. */
        const val DARK_RETRY_STEPS = 2
    }

    private val context: Context = context.applicationContext
    private val thread = HandlerThread("phone-camera-preview").apply { start() }
    private val handler = Handler(thread.looper)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val aeSettled = AtomicBoolean(false)
    private val shots = AtomicReference<SmartPhoneCamera.Shot?>(null)

    @Volatile
    private var device: CameraDevice? = null

    @Volatile
    private var session: CameraCaptureSession? = null

    @Volatile
    private var stillReader: ImageReader? = null

    @Volatile
    private var previewSurface: Surface? = null

    @Volatile
    private var sensorOrientation = 0

    @Volatile
    private var hasFlash = false

    @Volatile
    private var compensationUpper = 0

    @Volatile
    private var openedAt = 0L

    /** True once the live picture is on screen and the shutter may be pressed. */
    val isReady: Boolean get() = ready.get()

    /**
     * Opens the camera onto [texture] and keeps it open until [close].
     *
     * Called once, from the moment the `TextureView` has a surface. The camera is opened on a
     * background thread (opening takes a few hundred milliseconds) and [onOpened] reports the size
     * and turn of the stream so the view can be laid out around it.
     */
    fun open(texture: SurfaceTexture, viewWidth: Int, viewHeight: Int) {
        if (!started.compareAndSet(false, true)) return
        SmartPhoneCamera.viewfinderActive = true
        scope.launch {
            try {
                SmartPhoneCamera.lockCamera { openLocked(texture, viewWidth, viewHeight) }
            } catch (t: Throwable) {
                Log.w(TAG, "viewfinder failed: ${t.message}")
                fail("카메라를 열지 못했습니다. 잠시 뒤 다시 시도해 주세요.")
            } finally {
                release()
                scope.cancel()
            }
        }
    }

    /** Closes the camera. Safe to call twice, from any thread, before or after [open]. */
    fun close() {
        closed.set(true)
        SmartPhoneCamera.viewfinderActive = false
        release()
    }

    /**
     * One still of the scene currently in the viewfinder, reduced the same way a blind capture is
     * ([SmartPhoneCamera.MAX_DIMENSION], upright, JPEG) so the model sees the same kind of picture.
     *
     * The live picture has already been exposing and focusing the sensor for as long as the user
     * aimed, so this is normally instant; [SETTLE_TIMEOUT_MS] only covers a viewfinder that was
     * opened and shot within a fraction of a second.
     */
    suspend fun captureStill(): SmartPhoneCamera.Photo? = withContext(Dispatchers.IO) {
        val camera = device ?: return@withContext null
        val active = session ?: return@withContext null
        val surface = stillReader?.surface ?: return@withContext null
        val deadline = SystemClock.elapsedRealtime() + SETTLE_TIMEOUT_MS
        while (!aeSettled.get() &&
            SystemClock.elapsedRealtime() - openedAt < SmartPhoneCamera.MIN_WARM_UP_MS &&
            SystemClock.elapsedRealtime() < deadline &&
            !closed.get()
        ) {
            delay(30)
        }
        val raw = shootAndRetake(camera, active, surface) ?: return@withContext null
        SmartPhoneCamera.reduce(raw, sensorOrientation)
    }

    /**
     * The still, and one more with +2 EV when the first came back nearly black — the same guard the
     * blind capture has, kept because a viewfinder left pointing at a dark corner still has to
     * return something the model can read.
     */
    private suspend fun shootAndRetake(
        camera: CameraDevice,
        active: CameraCaptureSession,
        surface: Surface,
    ): ByteArray? {
        var raw = SmartPhoneCamera.shoot(camera, active, surface, handler, shots, hasFlash, 0)
            ?: return null
        var luma = SmartPhoneCamera.lumaOfJpeg(raw)
        var retries = 0
        while (PhotoBrightness.needsRetake(luma) && retries < SmartPhoneCamera.MAX_DARK_RETRIES && !closed.get()) {
            val steps = if (compensationUpper >= DARK_RETRY_STEPS) DARK_RETRY_STEPS else 0
            Log.w(TAG, "viewfinder frame is nearly black (luma=$luma); retaking with +$steps EV")
            delay(SmartPhoneCamera.DARK_RETRY_DELAY_MS)
            raw = SmartPhoneCamera.shoot(camera, active, surface, handler, shots, hasFlash, steps) ?: break
            luma = SmartPhoneCamera.lumaOfJpeg(raw)
            retries++
        }
        return raw
    }

    private suspend fun openLocked(texture: SurfaceTexture, viewWidth: Int, viewHeight: Int) {
        if (closed.get()) return
        val manager = context.getSystemService(CameraManager::class.java)
            ?: return fail("카메라를 찾지 못했습니다.")
        val cameraId = SmartPhoneCamera.pickBackCamera(manager)
            ?: return fail("카메라를 찾지 못했습니다.")
        val characteristics = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
            ?: return fail("카메라 정보를 읽지 못했습니다.")
        val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return fail("카메라 설정을 읽지 못했습니다.")
        sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        hasFlash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        compensationUpper = runCatching {
            characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.upper ?: 0
        }.getOrDefault(0)
        val stillSize = SmartPhoneCamera.pickSize(map.getOutputSizes(ImageFormat.JPEG))
            ?: return fail("사진 크기를 찾지 못했습니다.")
        val rotation = PreviewGeometry.rotationDegrees(sensorOrientation, displayRotationDegrees())
        val previewSize = SmartPhoneCamera.pickViewfinderSize(
            map.getOutputSizes(ImageFormat.YUV_420_888),
            viewWidth,
            viewHeight,
            rotation,
        ) ?: SmartPhoneCamera.pickSize(map.getOutputSizes(ImageFormat.JPEG))
            ?: return fail("미리보기 크기를 찾지 못했습니다.")

        runCatching { texture.setDefaultBufferSize(previewSize.width, previewSize.height) }
        val surface = Surface(texture)
        previewSurface = surface
        val reader = runCatching {
            ImageReader.newInstance(stillSize.width, stillSize.height, ImageFormat.JPEG, 2).also { target ->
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
        }.onFailure { Log.w(TAG, "no still reader: ${it.message}") }.getOrNull()
            ?: return fail("사진 촬영을 준비하지 못했습니다.")
        stillReader = reader

        val latch = CountDownLatch(1)
        manager.openCamera(
            cameraId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (closed.get()) {
                        runCatching { camera.close() }
                    } else {
                        device = camera
                    }
                    latch.countDown()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    if (device === camera) device = null
                    latch.countDown()
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    Log.w(TAG, "camera error $error")
                    runCatching { camera.close() }
                    if (device === camera) device = null
                    latch.countDown()
                }
            },
            handler,
        )
        if (!latch.await(OPEN_TIMEOUT_S, TimeUnit.SECONDS)) return fail("카메라를 여는 데 시간이 너무 오래 걸립니다.")
        if (closed.get()) return
        val camera = device ?: return fail("카메라를 열지 못했습니다. 다른 앱이 카메라를 쓰고 있는지 확인해 주세요.")

        val configured = SmartPhoneCamera.openSession(camera, listOf(surface, reader.surface), handler)
        if (configured == null) {
            return fail("미리보기를 시작하지 못했습니다. 잠시 뒤 다시 시도해 주세요.")
        }
        session = configured
        val settled = object : CameraCaptureSession.CaptureCallback() {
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
        val request = runCatching {
            camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }.build()
        }.getOrNull()
        if (request == null) return fail("미리보기를 시작하지 못했습니다.")

        runCatching { configured.setRepeatingRequest(request, settled, handler) }
            .onFailure { Log.w(TAG, "repeating request failed: ${it.message}") }

        openedAt = SystemClock.elapsedRealtime()
        ready.set(true)
        onOpened(previewSize.width, previewSize.height, rotation)
        Log.i(TAG, "viewfinder ${previewSize.width}x${previewSize.height} rotation=$rotation")

        // Hold the camera, and the camera mutex with it, until the user closes the viewfinder.
        while (!closed.get()) delay(CLOSE_POLL_MS)
    }

    private fun fail(message: String) {
        if (!failed.compareAndSet(false, true)) return
        ready.set(false)
        onFailed(message)
    }

    private fun release() {
        if (!released.compareAndSet(false, true)) return
        ready.set(false)
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
        runCatching { stillReader?.close() }
        stillReader = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        runCatching { thread.quitSafely() }
        SmartPhoneCamera.viewfinderActive = false
    }

    /** The screen's quarter turn, the same one the still has to be turned by for the preview. */
    private fun displayRotationDegrees(): Int {
        val rotation = runCatching {
            @Suppress("DEPRECATION")
            context.getSystemService(WindowManager::class.java)?.defaultDisplay?.rotation
        }.getOrNull() ?: Surface.ROTATION_0
        return when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }
}
