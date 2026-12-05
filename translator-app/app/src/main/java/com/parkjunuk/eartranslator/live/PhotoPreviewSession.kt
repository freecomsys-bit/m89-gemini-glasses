package com.parkjunuk.eartranslator.live

import android.content.Context
import android.graphics.ImageFormat
import android.util.Log
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The viewfinder of 1.0.14: the phone's back camera in a CameraX [PreviewView], with one sharp
 * full-sensor still, tap-to-focus and a torch.
 *
 * 1.0.13 drew the camera's `SurfaceTexture` into a `TextureView` itself: it guessed the buffer's
 * shape, laid the view out at that shape, and turned it with `Modifier.rotate`. On the user's Galaxy
 * that came out **lying on its side**, because a `TextureView` handed to Camera2 directly does not
 * know about the sensor orientation the way the preview surface must. CameraX knows: [PreviewView]
 * takes the camera's own buffer, applies the sensor orientation and the display rotation to its
 * inner surface, and crops to the view — so the picture stands upright on every device, portrait or
 * sideways, with no matrix arithmetic of ours in the path. That is the whole fix for "세로로 옆으로
 * 해서 세로로 보이는데".
 *
 * The still is an [ImageCapture] in `CAPTURE_MODE_MAXIMIZE_QUALITY`: the full sensor frame, focused
 * by CameraX's own AF precapture, turned upright by the rotation CameraX reports and reduced to
 * 1920 px at quality 92 ([PhotoQuality]). The preview itself is asked for a sharp 4:3 stream
 * ([previewSelector]) with the same aspect the still has, so what the user frames is what comes
 * back.
 *
 * The camera handle is held for as long as the viewfinder is open: [SmartPhoneCamera.lockCamera]
 * keeps a background capture (the AI's `take_photo`) from opening a second session on the same
 * camera id, and [SmartPhoneCamera.viewfinderActive] makes it fail at once instead of waiting.
 * [close] unbinds every use case from the process camera provider ([ProcessCameraProvider.unbindAll])
 * exactly once, so a camera left open can never outlive the dialog — a phone camera left open is a
 * battery drain, a hot phone and a camera the next 📸 cannot have.
 */
class PhotoPreviewSession(
    context: Context,
    private val onStarted: (hasFlash: Boolean) -> Unit,
    private val onFailed: (message: String) -> Unit,
) {
    private companion object {
        const val TAG = "PhotoPreviewSession"
        const val OPEN_TIMEOUT_MS = 6_000L

        /** A full-sensor JPEG is slower than the old 2 MP one; still bounded, never unbounded. */
        const val CAPTURE_TIMEOUT_MS = 12_000L

        /** Extra light before the retake of a nearly black frame. */
        const val DARK_RETRY_STEPS = 2
        const val DARK_RETRY_DELAY_MS = 300L

        /** The preview stream: a 4:3 shape, sharp enough that small print is readable while aiming. */
        const val PREVIEW_WIDTH = 1440
        const val PREVIEW_HEIGHT = 1080
    }

    private val context: Context = context.applicationContext
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val started = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)

    /**
     * Open until [close], released once. 1.0.14 released the camera the instant it was bound
     * because nothing held the session open after `onStarted` — see [PreviewLifetime].
     */
    private val lifetime = PreviewLifetime()

    @Volatile
    private var provider: ProcessCameraProvider? = null

    @Volatile
    private var camera: Camera? = null

    @Volatile
    private var imageCapture: ImageCapture? = null

    @Volatile
    private var previewView: PreviewView? = null

    /** True once the live picture is on screen and the shutter may be pressed. */
    val isReady: Boolean get() = ready.get()

    /**
     * Opens the camera into [view] and keeps it open until [close].
     *
     * Called once, from the moment the screen has made its `PreviewView`. [owner] is the screen's
     * lifecycle, handed in by the overlay itself ([androidx.lifecycle.compose.LocalLifecycleOwner])
     * rather than looked up behind the view's context: CameraX binds the camera to that lifetime, so
     * it must be the very owner the viewfinder is drawn in.
     *
     * The camera is opened on a background thread (binding takes a few hundred milliseconds) and
     * [onStarted] reports whether the phone has a torch, so the view can show or hide its flash
     * button. The session then stays open — holding the camera mutex and `viewfinderActive` — until
     * [close]; the `finally` below unbinds exactly once, on that close or on a failure.
     */
    fun open(view: PreviewView, owner: LifecycleOwner) {
        if (!started.compareAndSet(false, true)) return
        SmartPhoneCamera.viewfinderActive = true
        scope.launch {
            try {
                SmartPhoneCamera.lockCamera { openLocked(view, owner) }
            } catch (t: Throwable) {
                Log.w(TAG, "viewfinder failed: ${t.message}")
                fail("카메라를 열지 못했습니다. 잠시 뒤 다시 시도해 주세요.")
            } finally {
                // Runs when openLocked returns: on close, or on a failure on the way in. Never at
                // bind time — openLocked does not return until the viewfinder is closed.
                release()
                scope.cancel()
            }
        }
    }

    /** Closes the camera. Safe to call twice, from any thread, before or after [open]. */
    fun close() {
        lifetime.close()
        SmartPhoneCamera.viewfinderActive = false
        release()
    }

    /**
     * One still of the scene currently in the viewfinder: full sensor, upright, reduced to
     * [SmartPhoneCamera.MAX_DIMENSION] at [PhotoQuality.JPEG_QUALITY] — the sharpest picture this
     * app can hand the model, so a 약병 label or a menu's small print survives the trip.
     */
    suspend fun captureStill(): SmartPhoneCamera.Photo? = withContext(Dispatchers.IO) {
        if (!ready.get() || lifetime.isClosed) {
            Log.w(TAG, "shutter ignored: ready=${ready.get()}, closed=${lifetime.isClosed}")
            return@withContext null
        }
        // The camera handle is only non-null while the viewfinder is open (openLocked .. release),
        // so a null here means it was unbound underneath us — say so instead of failing silently.
        val capture = imageCapture ?: run {
            Log.w(TAG, "shutter pressed with no ImageCapture: the camera is no longer bound")
            return@withContext null
        }
        // The phone may have been turned while aiming; the JPEG must come out the way it is held.
        withContext(Dispatchers.Main) {
            runCatching { capture.targetRotation = displayRotation(previewView) }
        }
        var shot = takeJpeg(capture) ?: return@withContext null
        var luma = SmartPhoneCamera.lumaOfJpeg(shot.jpeg)
        var retries = 0
        while (PhotoBrightness.needsRetake(luma) &&
            retries < SmartPhoneCamera.MAX_DARK_RETRIES &&
            !lifetime.isClosed
        ) {
            Log.w(TAG, "viewfinder frame is nearly black (luma=$luma); retaking (${retries + 1})")
            addLight()
            delay(DARK_RETRY_DELAY_MS)
            val again = takeJpeg(capture) ?: break
            shot = again
            luma = SmartPhoneCamera.lumaOfJpeg(shot.jpeg)
            retries++
        }
        resetExposure()
        SmartPhoneCamera.reduce(shot.jpeg, shot.rotationDegrees)
    }

    /**
     * Tap-to-focus: the tap's place in the viewfinder, given as fractions of [PreviewView] width and
     * height, becomes a metering point for that spot. [PreviewView.getMeteringPointFactory] already
     * knows how the camera buffer is turned and cropped into the view, so the point lands where the
     * user tapped even though the buffer is landscape and the screen is not.
     */
    fun focusAt(xFraction: Float, yFraction: Float) {
        val camera = camera ?: return
        val view = previewView ?: return
        mainExecutor.execute {
            runCatching {
                val point = view.meteringPointFactory.createPoint(
                    xFraction.coerceIn(0f, 1f) * view.width,
                    yFraction.coerceIn(0f, 1f) * view.height,
                )
                camera.cameraControl.startFocusAndMetering(
                    FocusMeteringAction.Builder(
                        point,
                        FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE,
                    ).setAutoCancelDuration(3, TimeUnit.SECONDS).build(),
                )
            }.onFailure { Log.w(TAG, "tap-to-focus failed: ${it.message}") }
        }
    }

    /**
     * The torch (the phone's LED, on for as long as the viewfinder is open): the difference between
     * a readable 약병 label and a dark rectangle when the bottle is held close in a dim room.
     */
    fun setTorch(on: Boolean) {
        val camera = camera
        mainExecutor.execute {
            runCatching { camera?.cameraControl?.enableTorch(on) }
                .onFailure { Log.w(TAG, "torch failed: ${it.message}") }
        }
    }

    // ── opening ─────────────────────────────────────────────────────────────────────────────

    private suspend fun openLocked(view: PreviewView, owner: LifecycleOwner) {
        if (lifetime.isClosed) return
        val cameraProvider = runCatching {
            withTimeoutOrNull(OPEN_TIMEOUT_MS) { awaitProvider() }
        }.getOrNull() ?: return fail("카메라를 여는 데 시간이 너무 오래 걸립니다.")
        provider = cameraProvider
        previewView = view

        val bound = withContext(Dispatchers.Main) {
            runCatching {
                val preview = Preview.Builder()
                    .setResolutionSelector(previewSelector())
                    .build()
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setResolutionSelector(stillSelector())
                    .setTargetRotation(displayRotation(view))
                    .build()
                // Nothing else in this process keeps a camera; unbinding first makes a retry (a
                // fresh surface after a failure) start from a clean provider.
                cameraProvider.unbindAll()
                val boundCamera = cameraProvider.bindToLifecycle(
                    owner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    capture,
                )
                preview.surfaceProvider = view.surfaceProvider
                boundCamera to capture
            }
        }
        if (bound.isFailure) {
            Log.w(TAG, "bind failed: ${bound.exceptionOrNull()?.message}")
            return fail("카메라를 열지 못했습니다. 다른 앱이 카메라를 쓰고 있는지 확인해 주세요.")
        }
        val (boundCamera, capture) = bound.getOrThrow()
        if (lifetime.isClosed) {
            // 취소 or the dialog's removal landing between the bind and here: the camera must not
            // outlive the viewfinder. The unbind is posted after the bind, so it is the last word.
            withContext(Dispatchers.Main) { runCatching { cameraProvider.unbindAll() } }
            return
        }
        camera = boundCamera
        imageCapture = capture
        ready.set(true)
        val hasFlash = runCatching { boundCamera.cameraInfo.hasFlashUnit() }.getOrDefault(false)
        onStarted(hasFlash)
        Log.i(TAG, "viewfinder ready: hasFlash=$hasFlash, still=${capture.resolutionInfo?.resolution}")
        // The hold of 1.0.15. Without it this method returned the moment it had reported ready, and
        // `open`'s finally unbound the camera in the same tick: black preview, failing shutter.
        val polls = lifetime.awaitClose()
        Log.i(TAG, "viewfinder closed after ${polls * PreviewLifetime.CLOSE_POLL_MS} ms")
    }

    /** The process camera provider, awaited on the main thread: `getInstance` must be called there. */
    private suspend fun awaitProvider(): ProcessCameraProvider = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val future = runCatching { ProcessCameraProvider.getInstance(context) }
                .getOrElse { error ->
                    if (cont.isActive) cont.resumeWithException(error)
                    return@suspendCancellableCoroutine
                }
            future.addListener(
                {
                    try {
                        if (cont.isActive) cont.resume(future.get())
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    }
                },
                mainExecutor,
            )
        }
    }

    /**
     * The preview stream. A 4:3 shape with a 1440×1080 target keeps the aiming picture sharp (720p
     * full screen was the soft part of the complaints) and, because the still is 4:3 too, the
     * framing on screen and in the JPEG match.
     */
    private fun previewSelector(): ResolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(
            ResolutionStrategy(
                android.util.Size(PREVIEW_WIDTH, PREVIEW_HEIGHT),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
            ),
        )
        .build()

    /** The still keeps the sensor's 4:3 frame, at whatever resolution the sensor offers. */
    private fun stillSelector(): ResolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .build()

    // ── shooting ────────────────────────────────────────────────────────────────────────────

    /** One in-memory JPEG and the quarter turn that makes it upright. */
    private class Shot(val jpeg: ByteArray, val rotationDegrees: Int)

    private suspend fun takeJpeg(capture: ImageCapture): Shot? {
        val shot = takeJpegWithin(capture)
        if (shot == null) {
            Log.w(
                TAG,
                "no still: $CAPTURE_TIMEOUT_MS ms passed without a frame " +
                    "(capture bound=${imageCapture === capture}, closed=${lifetime.isClosed})",
            )
        }
        return shot
    }

    private suspend fun takeJpegWithin(capture: ImageCapture): Shot? =
        withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                capture.takePicture(
                    mainExecutor,
                    object : ImageCapture.OnImageCapturedCallback() {
                        override fun onCaptureSuccess(image: ImageProxy) {
                            val shot = runCatching { readShot(image) }.getOrNull()
                            if (cont.isActive) cont.resume(shot)
                        }

                        override fun onError(exception: ImageCaptureException) {
                            Log.w(
                                TAG,
                                "still capture failed (code=${exception.imageCaptureError}): " +
                                    "${exception.message}",
                                exception,
                            )
                            if (cont.isActive) cont.resume(null)
                        }
                    },
                )
            }
        }

    /** Reads the JPEG out of [image]; a frame in any other format cannot be used and is dropped. */
    private fun readShot(image: ImageProxy): Shot? = image.use { proxy ->
        val rotation = proxy.imageInfo.rotationDegrees
        if (proxy.format != ImageFormat.JPEG) {
            Log.w(TAG, "still came back as format ${proxy.format}, not JPEG")
            null
        } else {
            val buffer = proxy.planes[0].buffer
            val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
            if (bytes.isEmpty()) null else Shot(bytes, rotation)
        }
    }

    /** +2 stops of exposure for the retake of a nearly black frame, when the phone allows it. */
    private fun addLight() {
        val camera = camera ?: return
        mainExecutor.execute {
            runCatching {
                val range = camera.cameraInfo.exposureState.exposureCompensationRange
                val steps = DARK_RETRY_STEPS.coerceAtMost(range.upper)
                if (range.contains(steps)) camera.cameraControl.setExposureCompensationIndex(steps)
            }.onFailure { Log.w(TAG, "exposure compensation failed: ${it.message}") }
        }
    }

    private fun resetExposure() {
        val camera = camera ?: return
        mainExecutor.execute {
            runCatching { camera.cameraControl.setExposureCompensationIndex(0) }
        }
    }

    // ── closing ─────────────────────────────────────────────────────────────────────────────

    private fun fail(message: String) {
        if (!failed.compareAndSet(false, true)) return
        ready.set(false)
        onFailed(message)
    }

    private fun release() {
        if (!lifetime.releaseOnce()) return
        ready.set(false)
        val boundCamera = camera
        val cameraProvider = provider
        camera = null
        imageCapture = null
        previewView = null
        provider = null
        mainExecutor.execute {
            runCatching { boundCamera?.cameraControl?.enableTorch(false) }
            // Every use case of this preview is unbound here: the next 📸 (or the AI's take_photo)
            // must find a free camera, and a dialog that was swiped away must not leave the sensor
            // running behind it.
            runCatching { cameraProvider?.unbindAll() }
        }
        SmartPhoneCamera.viewfinderActive = false
        Log.i(TAG, "viewfinder closed")
    }

    /** The screen's quarter turn as CameraX wants it: `Surface.ROTATION_0/90/180/270`. */
    private fun displayRotation(view: View?): Int {
        val rotation = runCatching { view?.display?.rotation }.getOrNull()
            ?: runCatching {
                @Suppress("DEPRECATION")
                context.getSystemService(WindowManager::class.java)?.defaultDisplay?.rotation
            }.getOrNull()
        return rotation ?: Surface.ROTATION_0
    }

}
