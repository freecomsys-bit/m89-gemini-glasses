package com.parkjunuk.eartranslator.lens

import android.content.Context
import android.graphics.ImageFormat
import android.util.Log
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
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
import com.parkjunuk.eartranslator.live.PreviewLifetime
import com.parkjunuk.eartranslator.live.SmartPhoneCamera
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 🔤 렌즈 모드’s camera: the live picture plus a stream of small frames analyzed on the fly, the way
 * Google Translate's camera works.
 *
 * The same CameraX session as the 1.0.14 viewfinder ([com.parkjunuk.eartranslator.live.PhotoPreviewSession])
 * with one use case added: an [ImageAnalysis] in `KEEP_ONLY_LATEST`, so the analyzer never works on a
 * frame older than the one the user is looking at. The analyzer keeps at most one frame in flight —
 * whatever arrives while OCR and translation run is dropped — which holds the loop at about three
 * frames a second, the rate the plan asks for: fast enough to follow a hand holding a phone at a
 * menu, slow enough that the phone does not cook.
 *
 * **Why the analysis stream is 4:3.** The overlay draws its boxes with the crop rule of
 * [LensGeometry], and the picture behind them is drawn by [PreviewView] with its own `FILL_CENTER`.
 * The two agree only when the analyzed frame and the preview show the same field of view, so the
 * analysis asks for the same 4:3 shape at 1280×960 and the same rotation. A 16:9 analysis stream
 * would be cropped differently from a 4:3 preview and every box would sit a little off.
 *
 * The camera stays live until [close] ([PreviewLifetime]): leaving the app stops it through the
 * activity lifecycle CameraX is bound to, and closing the screen unbinds it exactly once. A still
 * can be taken at any moment ([captureStill]) for the `📷 이 장면 물어보기` button — the same
 * full-sensor, upright 1920 px JPEG the viewfinder produces.
 */
class LensSession(
    context: Context,
    private val source: () -> LensSource,
    private val onReady: (hasFlash: Boolean) -> Unit,
    private val onFailed: (message: String) -> Unit,
    private val onStatus: (String?) -> Unit,
    private val onFrame: (LensFrame?) -> Unit,
    private val onDetected: (LensDetected?) -> Unit,
) {
    private companion object {
        const val TAG = "LensSession"
        const val OPEN_TIMEOUT_MS = 6_000L
        const val CAPTURE_TIMEOUT_MS = 12_000L

        /** Between analyzed frames: ~3 fps, the rate the lens is designed around. */
        const val FRAME_INTERVAL_MS = 320L

        /** The analyzed stream: 4:3 like the preview, small enough for ML Kit to keep up. */
        const val ANALYSIS_WIDTH = 1280
        const val ANALYSIS_HEIGHT = 960
        const val PREVIEW_WIDTH = 1440
        const val PREVIEW_HEIGHT = 1080
    }

    private val context: Context = context.applicationContext
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val analyzerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "lens-analyzer").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    private val started = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val lifetime = PreviewLifetime()

    @Volatile
    private var paused = false

    @Volatile
    private var lastFrameMs = 0L

    @Volatile
    private var provider: ProcessCameraProvider? = null

    @Volatile
    private var camera: Camera? = null

    @Volatile
    private var analysis: ImageAnalysis? = null

    @Volatile
    private var imageCapture: ImageCapture? = null

    @Volatile
    private var previewView: PreviewView? = null

    private val engine = LensEngine(context, onStatus = { status -> onStatus(status) })

    /** Only touches the camera once the screen is really holding it. */
    val isReady: Boolean get() = ready.get()

    val isPaused: Boolean get() = paused

    fun open(view: PreviewView, owner: LifecycleOwner) {
        if (!started.compareAndSet(false, true)) return
        SmartPhoneCamera.viewfinderActive = true
        // A model already on the phone answers frames at once; the others are downloaded on demand.
        scope.launch {
            runCatching { engine.prewarm(LensSource.CHIPS.mapNotNull { it.tag }) }
        }
        scope.launch {
            try {
                SmartPhoneCamera.lockCamera { openLocked(view, owner) }
            } catch (t: Throwable) {
                Log.w(TAG, "lens failed: ${t.message}")
                fail("카메라를 열지 못했습니다. 잠시 뒤 다시 시도해 주세요.")
            } finally {
                release()
                scope.cancel()
            }
        }
    }

    /** Closes the camera. Safe from any thread, before or after [open], more than once. */
    fun close() {
        closed.set(true)
        lifetime.close()
        SmartPhoneCamera.viewfinderActive = false
        release()
    }

    /** ⏸ 정지 / ▶ 재개: stops the analysis but keeps the picture up with the last translation. */
    fun setPaused(value: Boolean) {
        paused = value
        if (value) onStatus("일시 정지 — 화면의 번역이 마지막 프레임 그대로입니다")
    }

    /**
     * A tap on the picture: focus and meter that spot. The fractions are of [PreviewView]'s own
     * width and height, and `PreviewView`'s metering factory does the rotation and crop for us.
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
            }.onFailure { Log.w(TAG, "lens focus failed: ${it.message}") }
        }
    }

    fun setTorch(on: Boolean) {
        val camera = camera
        mainExecutor.execute {
            runCatching { camera?.cameraControl?.enableTorch(on) }
                .onFailure { Log.w(TAG, "lens torch failed: ${it.message}") }
        }
    }

    /** Keeps the picture upright after the phone is turned while the lens is open. */
    fun updateRotation() {
        val view = previewView ?: return
        mainExecutor.execute {
            val rotation = displayRotation(view)
            runCatching {
                analysis?.targetRotation = rotation
                imageCapture?.targetRotation = rotation
            }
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
                val analysisUseCase = ImageAnalysis.Builder()
                    .setResolutionSelector(analysisSelector())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setTargetRotation(displayRotation(view))
                    .build()
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setResolutionSelector(stillSelector())
                    .setTargetRotation(displayRotation(view))
                    .build()
                cameraProvider.unbindAll()
                val boundCamera = cameraProvider.bindToLifecycle(
                    owner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysisUseCase,
                    capture,
                )
                preview.surfaceProvider = view.surfaceProvider
                // The analyzer is set after the bind so the first frame cannot arrive before the
                // session knows its camera; KEEP_ONLY_LATEST makes the delay harmless anyway.
                analysisUseCase.setAnalyzer(analyzerExecutor, FrameAnalyzer())
                Triple(boundCamera, analysisUseCase, capture)
            }
        }
        if (bound.isFailure) {
            Log.w(TAG, "lens bind failed: ${bound.exceptionOrNull()?.message}")
            return fail("카메라를 열지 못했습니다. 다른 앱이 카메라를 쓰고 있는지 확인해 주세요.")
        }
        val (boundCamera, analysisUseCase, capture) = bound.getOrThrow()
        if (lifetime.isClosed) {
            withContext(Dispatchers.Main) { runCatching { cameraProvider.unbindAll() } }
            return
        }
        camera = boundCamera
        analysis = analysisUseCase
        imageCapture = capture
        ready.set(true)
        onStatus(null)
        val hasFlash = runCatching { boundCamera.cameraInfo.hasFlashUnit() }.getOrDefault(false)
        onReady(hasFlash)
        Log.i(
            TAG,
            "lens ready: hasFlash=$hasFlash analysis=${analysisUseCase.resolutionInfo?.resolution} " +
                "still=${capture.resolutionInfo?.resolution}",
        )
        // The 1.0.15 rule: hold the camera open until the screen closes it.
        lifetime.awaitClose()
    }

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

    private fun previewSelector(): ResolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(
            ResolutionStrategy(
                android.util.Size(PREVIEW_WIDTH, PREVIEW_HEIGHT),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
            ),
        )
        .build()

    /** The analyzed stream: the preview's 4:3 shape, which is what makes the boxes line up. */
    private fun analysisSelector(): ResolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(
            ResolutionStrategy(
                android.util.Size(ANALYSIS_WIDTH, ANALYSIS_HEIGHT),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
            ),
        )
        .build()

    private fun stillSelector(): ResolutionSelector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .build()

    // ── the analyzer ─────────────────────────────────────────────────────────────────────────

    /**
     * One frame of the lens: OCR, then language identification (🌐), then translation, then hand the
     * blocks to the screen. All of it on the analyzer's own thread; the screen only receives the
     * finished [LensFrame].
     */
    private inner class FrameAnalyzer : ImageAnalysis.Analyzer {
        override fun analyze(image: ImageProxy) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (closed.get() || paused || !ready.get() ||
                now - lastFrameMs < FRAME_INTERVAL_MS ||
                busy.getAndSet(true)
            ) {
                image.close()
                return
            }
            lastFrameMs = now
            try {
                process(image)
            } catch (t: Throwable) {
                Log.w(TAG, "frame skipped: ${t.message}")
            } finally {
                busy.set(false)
                image.close()
            }
        }
    }

    private fun process(image: ImageProxy) {
        val media = image.image ?: return
        val rotation = image.imageInfo.rotationDegrees
        val pane = LensGeometry.upright(image.width, image.height, rotation)
        if (pane.isEmpty) return
        val choice = source()
        val found = HashMap<OcrScript, List<LensBlock>>()
        for (script in choice.scripts()) {
            val input = InputImage.fromMediaImage(media, rotation)
            found[script] = engine.recognize(input, script)
        }
        val blocks = if (choice.isAuto) {
            LensBlocks.chooseBest(
                found[OcrScript.JAPANESE].orEmpty(),
                found[OcrScript.LATIN].orEmpty(),
            )
        } else {
            found[choice.script].orEmpty()
        }

        // 🌐: what language is this, and does it have a Korean model?
        val detected = if (choice.isAuto && blocks.isNotEmpty()) {
            engine.identify(blocks.joinToString(" ") { it.text })
        } else {
            null
        }
        onDetected(detected)

        val tag: String? = if (choice.isAuto) {
            val sure = detected?.takeIf { it.isSure }?.let { engine.normalizeTag(it.tag) }
            // Korean text needs no translation, and ko→ko is not a pair ML Kit will build.
            if (sure == "ko") null else sure?.takeIf { engine.supports(it) }
        } else {
            choice.tag
        }

        val items = blocks.map { block ->
            val translated = tag?.let { engine.translation(it, block.text) }
            LensItem(original = block.text, translated = translated, box = block.box)
        }
        onFrame(LensFrame(width = pane.width, height = pane.height, items = items))
    }

    // ── the still behind 📷 이 장면 물어보기 ───────────────────────────────────────────────────

    private class Shot(val jpeg: ByteArray, val rotationDegrees: Int)

    /**
     * One still of the scene in the lens: full sensor, upright, reduced to
     * [SmartPhoneCamera.MAX_DIMENSION] — the same picture the viewfinder hands the AI.
     */
    suspend fun captureStill(): SmartPhoneCamera.Photo? = withContext(Dispatchers.IO) {
        if (!ready.get() || lifetime.isClosed) return@withContext null
        val capture = imageCapture ?: return@withContext null
        withContext(Dispatchers.Main) {
            runCatching { capture.targetRotation = displayRotation(previewView) }
        }
        val shot = takeJpeg(capture) ?: return@withContext null
        SmartPhoneCamera.reduce(shot.jpeg, shot.rotationDegrees)
    }

    private suspend fun takeJpeg(capture: ImageCapture): Shot? = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            capture.takePicture(
                mainExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val shot = runCatching { readShot(image) }.getOrNull()
                        if (cont.isActive) cont.resume(shot)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        Log.w(TAG, "lens still failed: ${exception.message}", exception)
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        }
    }

    private fun readShot(image: ImageProxy): Shot? = image.use { proxy ->
        val rotation = proxy.imageInfo.rotationDegrees
        if (proxy.format != ImageFormat.JPEG) {
            Log.w(TAG, "lens still came back as format ${proxy.format}, not JPEG")
            null
        } else {
            val buffer = proxy.planes[0].buffer
            val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
            if (bytes.isEmpty()) null else Shot(bytes, rotation)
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
        closed.set(true)
        val boundCamera = camera
        val cameraProvider = provider
        val analysisUseCase = analysis
        camera = null
        analysis = null
        imageCapture = null
        previewView = null
        provider = null
        mainExecutor.execute {
            runCatching { analysisUseCase?.clearAnalyzer() }
            runCatching { boundCamera?.cameraControl?.enableTorch(false) }
            runCatching { cameraProvider?.unbindAll() }
        }
        runCatching { analyzerExecutor.shutdown() }
        runCatching { engine.close() }
        onStatus(null)
        onFrame(null)
        onDetected(null)
        SmartPhoneCamera.viewfinderActive = false
        Log.i(TAG, "lens closed")
    }

    private fun displayRotation(view: View?): Int {
        val rotation = runCatching { view?.display?.rotation }.getOrNull()
            ?: runCatching {
                @Suppress("DEPRECATION")
                context.getSystemService(WindowManager::class.java)?.defaultDisplay?.rotation
            }.getOrNull()
        return rotation ?: Surface.ROTATION_0
    }
}
