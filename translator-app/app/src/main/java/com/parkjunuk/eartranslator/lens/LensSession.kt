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
    /** ⚡ 빠른 번역 / 🤖 Gemini — read on every frame, so a change inside the lens applies at once. */
    private val engineKind: () -> LensEngineKind,
    /** The app's existing Gemini key (settings → Gemini API 키); blank when never entered. */
    private val geminiKey: () -> String,
    /** The lens screen's Wi-Fi-only switch for the ~30 MB model. */
    private val wifiOnly: () -> Boolean,
    private val onReady: (hasFlash: Boolean) -> Unit,
    private val onFailed: (message: String) -> Unit,
    private val onStatus: (String?) -> Unit,
    private val onModel: (LensModelState) -> Unit,
    private val onNotice: (String?) -> Unit,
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

        /** At most three requests for one frame, so a wall of text still answers this frame. */
        const val MAX_CHUNKS_PER_FRAME = 3

        /** Between two requests of one frame: the server sees a person, not a burst. */
        const val CHUNK_GAP_MS = 250L

        /** No new request is started after this much of the frame: the user is still holding up. */
        const val FRAME_BUDGET_MS = 9_000L

        /** A chunk needs at least this much of the budget left to be worth starting. */
        const val CHUNK_MIN_REMAINING_MS = 3_000L

        const val QUOTA_PAUSE_MS = 60_000L
        const val FATAL_PAUSE_MS = 300_000L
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

    /** The source language of the frame on screen, for 다시 시도 on the model card. */
    @Volatile
    private var lastTag: String? = null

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

    /** The cloud translator of 🤖 Gemini (and the kept 🌐 Google path). */
    private val cloud = LensCloud()

    /** Gemini's Korean, keyed by the engine so switching engines does not mix answers. */
    private val cloudCache = LensTranslationCache()

    /** At most one cloud request a second; the cache covers the frames in between. */
    private val throttle = LensThrottle(1_000L)

    /** A quota failure or a dead key pauses the cloud for this long, with fast Korean still drawn. */
    @Volatile
    private var cloudPausedUntil = 0L

    /** When the last Korean (from either engine) reached the screen. */
    @Volatile
    private var lastKoreanAt = 0L

    @Volatile
    private var notice: String? = null

    /** A model-download or ML Kit translation problem; shown ahead of the cloud's own line. */
    @Volatile
    private var engineNotice: String? = null

    /** What the last cloud answer amounted to (partial frame, quota, a key that does not work). */
    @Volatile
    private var cloudNotice: String? = null

    /** Gemini failed at least once: borrow the phone's translator until it answers again. */
    @Volatile
    private var geminiFailed = false

    private val engine = LensEngine(
        context,
        onModel = { state -> onModel(state) },
        onNotice = { message -> showNotice(message) },
    )

    /** Only touches the camera once the screen is really holding it. */
    val isReady: Boolean get() = ready.get()

    val isPaused: Boolean get() = paused

    fun open(view: PreviewView, owner: LifecycleOwner) {
        if (!started.compareAndSet(false, true)) return
        SmartPhoneCamera.viewfinderActive = true
        engine.setWifiOnly(wifiOnly())
        // The 3-second silence clock starts with the lens, not with the phone's uptime.
        lastKoreanAt = android.os.SystemClock.elapsedRealtime()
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

    /** The lens screen's Wi-Fi-only switch changed while the lens is open. */
    fun setWifiOnly(value: Boolean) {
        engine.setWifiOnly(value)
    }

    /** 다시 시도 on the model card. */
    fun retryModel() {
        engine.retryModel(lastTag)
    }

    /** A notice from the on-device engine (a model download, an ML Kit translation error). */
    private fun showNotice(message: String?) {
        if (engineNotice == message) return
        engineNotice = message
        publishNotice()
    }

    /**
     * A notice about the cloud answer. It stays until a later frame replaces or clears it, so a
     * failure is readable for longer than a glance; it never hides an engine error.
     */
    private fun showCloudNotice(message: String?) {
        if (cloudNotice == message) return
        cloudNotice = message
        publishNotice()
    }

    private fun publishNotice() {
        val next = engineNotice ?: cloudNotice
        if (notice == next) return
        notice = next
        onNotice(next)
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
        lastTag = tag

        if (blocks.isEmpty() || tag == null) {
            publish(pane, blocks, List(blocks.size) { null })
            clearNoticeIfDone()
            return
        }

        val kind = engineKind()
        // ── stage 1: on-device Korean, drawn immediately ───────────────────────────────────
        val fast = fastTranslations(kind, tag, blocks)
        if (LensBatch.hasTranslation(fast)) {
            lastKoreanAt = android.os.SystemClock.elapsedRealtime()
            // Fast Korean on screen answers the model error too: the card is gone.
            if (engineNotice != null) showNotice(null)
            clearNoticeIfDone()
        }
        publish(pane, blocks, fast)

        if (kind == LensEngineKind.FAST) {
            reportDelayIfNeeded(fast)
            return
        }
        if (kind == LensEngineKind.GOOGLE) {
            // Kept for the next step: the Cloud Translation call is not made from the lens yet.
            showCloudNotice("🌐 구글 번역은 결제 계정 연결 뒤에 쓸 수 있습니다 — 지금은 빠른 번역으로 표시합니다")
            reportDelayIfNeeded(fast)
            return
        }

        // ── stage 2: Gemini replaces it when the answer arrives ─────────────────────────────
        if (!translationFailedRecently()) {
            val sourceLabel = sourceLabel(choice, detected)
            translateWithCloud(tag, sourceLabel, blocks, fast, pane)
        }
        reportDelayIfNeeded(fast)
    }

    /**
     * The phone's own Korean: always for ⚡, for 🤖 when the model is already on the phone, and —
     * once Gemini has failed — as the fallback that keeps Korean on screen while the model downloads.
     * Before a failure it is not started from Gemini mode, so a working Gemini never spends 30–60 MB
     * of the traveler's data behind their back.
     */
    private fun fastTranslations(
        kind: LensEngineKind,
        tag: String,
        blocks: List<LensBlock>,
    ): List<String?> = when {
        kind == LensEngineKind.FAST -> blocks.map { localKorean(tag, it.text) }
        engine.isReady(tag) -> blocks.map { localKorean(tag, it.text) }
        kind == LensEngineKind.GEMINI && (geminiFailed || translationFailedRecently()) ->
            blocks.map { localKorean(tag, it.text) }
        else -> List(blocks.size) { null }
    }

    /**
     * The phone's Korean for one box. ML Kit sometimes hands back the original print unchanged
     * (a brand name, a number), and drawing that as a "translation" is what made the screen look
     * untranslated; only an answer with Hangul is treated as one.
     */
    private fun localKorean(tag: String, text: String): String? =
        LensKorean.accept(engine.translation(tag, text))

    private fun publish(pane: LensPane, blocks: List<LensBlock>, values: List<String?>) {
        val items = blocks.mapIndexed { index, block ->
            LensItem(
                original = block.text,
                translated = values.getOrNull(index),
                box = block.box,
            )
        }
        onFrame(LensFrame(width = pane.width, height = pane.height, items = items))
    }

    /**
     * Gemini for the boxes that have no Korean yet, in requests of at most
     * [LensCloudFormat.MAX_BOXES], then one more frame with whatever came back.
     *
     * 1.0.20 answers the whole frame even when one request fails or the model skips a box: the
     * answers are joined slot by slot ([LensBatch.applyAnswers]), only Korean answers are kept, and
     * the boxes without one show the phone's translation or the original text.
     */
    private fun translateWithCloud(
        tag: String,
        sourceLabel: String?,
        blocks: List<LensBlock>,
        fast: List<String?>,
        pane: LensPane,
    ) {
        val texts = blocks.map { it.text }
        val cached = texts.map { cloudCache.get(LensTranslationCache.GEMINI, tag, it) }
        val plan = LensBatch.plan(texts, cached)
        if (plan.empty) {
            if (LensBatch.hasTranslation(cached)) {
                geminiFailed = false
                lastKoreanAt = android.os.SystemClock.elapsedRealtime()
                clearNoticeIfDone()
                showCloudNotice(null)
                publish(pane, blocks, mergeWithFast(cached, fast))
            }
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < cloudPausedUntil) return
        if (!throttle.tryAcquire()) return

        val chunks = LensBatch.chunks(plan).take(MAX_CHUNKS_PER_FRAME)
        val deadline = now + FRAME_BUDGET_MS
        var merged: List<String?> = cached.toMutableList()
        val accepted = LinkedHashMap<Int, String>()
        var failure: String? = null
        var failedChunks = 0
        var rejected = 0
        var quota = false
        var fatal = false

        for ((index, chunk) in chunks.withIndex()) {
            if (index > 0) runCatching { Thread.sleep(CHUNK_GAP_MS) }
            if (deadline - android.os.SystemClock.elapsedRealtime() < CHUNK_MIN_REMAINING_MS) {
                failedChunks++
                failure = failure ?: "시간이 모자라 일부 상자를 번역하지 못했습니다"
                break
            }
            val result = cloud.gemini(geminiKey(), sourceLabel, chunk.texts)
            if (result.quota) {
                quota = true
                failure = result.error ?: failure
                break
            }
            val translations = result.translations
            if (translations == null) {
                failedChunks++
                failure = result.error ?: failure
                if (result.fatal) {
                    fatal = true
                    break
                }
                continue
            }
            val filled = LensBatch.applyAnswers(merged, chunk.slots, translations)
            merged = filled.values
            accepted.putAll(filled.accepted)
            rejected += filled.rejected
            if (filled.accepted.isEmpty() && chunk.texts.isNotEmpty()) failedChunks++
        }

        // Only Korean is worth remembering: a Latin answer would come back for every later frame.
        accepted.forEach { (box, korean) ->
            cloudCache.put(LensTranslationCache.GEMINI, tag, texts[box], korean)
        }

        val korean = merged.indices.count { !merged[it].isNullOrBlank() }
        val fallbackReady = engine.isReady(tag) || engine.supports(tag)
        val fallbackTail = if (fallbackReady) " — 휴대폰 번역으로 표시합니다" else " — 원문 표시"
        val answeredAt = android.os.SystemClock.elapsedRealtime()
        if (korean > 0) lastKoreanAt = answeredAt
        geminiFailed = korean == 0
        if (quota) cloudPausedUntil = answeredAt + QUOTA_PAUSE_MS
        if (fatal) cloudPausedUntil = answeredAt + FATAL_PAUSE_MS

        val cloudError = when {
            fatal -> "Gemini 키를 확인해 주세요: ${failure ?: "인증에 실패했습니다"}"
            quota -> "Gemini 한도 초과 — 휴대폰 번역으로 표시합니다"
            failure != null && korean == 0 -> "${LensEngineKind.GEMINI.short}: $failure$fallbackTail"
            else -> null
        }
        showCloudNotice(
            cloudError ?: LensReport.notice(
                LensReport.Outcome(
                    boxes = blocks.size,
                    korean = korean,
                    rejected = rejected,
                    failedChunks = failedChunks,
                ),
            ),
        )
        if (failure != null) Log.w(TAG, "Gemini frame: $failure (${korean}/${blocks.size} Korean)")

        // Whatever Gemini could not answer, the phone's own translator fills in (and starts its
        // one-time model download) so the frame is never left with nothing but the original.
        val fallback = if (korean < blocks.size) fastTranslations(LensEngineKind.GEMINI, tag, blocks) else fast
        publish(pane, blocks, mergeWithFast(merged, fallback))
    }

    /** Cloud Korean where it exists, on-device Korean (or the original) everywhere else. */
    private fun mergeWithFast(cloudValues: List<String?>, fast: List<String?>): List<String?> =
        cloudValues.indices.map { index ->
            cloudValues[index] ?: fast.getOrNull(index)
        }

    private fun translationFailedRecently(): Boolean =
        android.os.SystemClock.elapsedRealtime() < cloudPausedUntil

    /** 3 seconds with no Korean at all says so, instead of a silent picture. */
    private fun reportDelayIfNeeded(fast: List<String?>) {
        if (LensBatch.hasTranslation(fast)) return
        if (engine.modelState().busy) return
        // A specific reason (a failed request, a model error) is more useful than "지연".
        if (engineNotice != null || cloudNotice != null) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastKoreanAt >= LensDelay.NOTICE_MS) showCloudNotice(LensDelay.MESSAGE)
    }

    /** A translation arrived: only the "번역 지연" line goes away; an engine error stays readable. */
    private fun clearNoticeIfDone() {
        if (notice == LensDelay.MESSAGE) showCloudNotice(null)
    }

    /** What to tell Gemini the source language is; 🌐 leaves it to the model when unsure. */
    private fun sourceLabel(choice: LensSource, detected: LensDetected?): String? = when {
        !choice.isAuto -> choice.label
        detected == null -> null
        else -> when (detected.tag.lowercase()) {
            "ja" -> "일본어"
            "en" -> "영어"
            "tl", "fil" -> "필리핀어"
            else -> detected.tag
        }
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
        lastTag = null
        cloudPausedUntil = 0L
        lastKoreanAt = 0L
        geminiFailed = false
        notice = null
        engineNotice = null
        cloudNotice = null
        onStatus(null)
        onNotice(null)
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
