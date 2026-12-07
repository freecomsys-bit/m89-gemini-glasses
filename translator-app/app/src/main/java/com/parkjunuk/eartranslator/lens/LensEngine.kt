package com.parkjunuk.eartranslator.lens

import android.content.Context
import android.graphics.Rect
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.MlKitException
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.IdentifiedLanguage
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentifier
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * The on-device half of the lens: ML Kit reads the picture, identifies the language when asked, and
 * translates to Korean — all on the phone, with no API key and no per-frame network call.
 *
 * **1.0.19 rewrites the model download.** 1.0.17 called `downloadModelIfNeeded` and waited for a
 * callback that, on the user's phone, never came: the screen said "내려받는 중" while nothing was
 * translated. Now the download is explicit (`RemoteModelManager.download`) and every outcome is
 * reported: 확인 중 → 내려받는 중 → 준비 완료 / 실패(코드·메시지·이유). A watchdog turns a silent
 * stall into a visible failure after [DOWNLOAD_TIMEOUT_S], a failure can be retried (it no longer
 * adds the language to a permanent "unsupported" set), and a Wi-Fi-only option is offered without
 * ever being required by default — the traveler is on mobile data abroad.
 *
 * Everything here blocks on ML Kit's `Task`s and must be called from a background thread; the only
 * caller is the analyzer that CameraX runs on its own executor.
 */
internal class LensEngine(
    context: Context,
    private val onModel: (LensModelState) -> Unit,
    private val onNotice: (String?) -> Unit,
) {
    private companion object {
        const val TAG = "LensEngine"
        const val TRANSLATE_TIMEOUT_S = 8L
        const val IDENTIFY_TIMEOUT_S = 4L
        const val DOWNLOAD_TIMEOUT_S = 300L
    }

    private val cache = LensTranslationCache()
    private val manager = RemoteModelManager.getInstance()
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "lens-model").apply { isDaemon = true }
    }

    @Volatile
    private var wifiOnly = false

    @Volatile
    private var closed = false

    private val latin: TextRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val japanese: TextRecognizer by lazy {
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    }
    private val identifier: LanguageIdentifier by lazy { LanguageIdentification.getClient() }

    private val translators = HashMap<String, Translator>()
    private val ready = HashSet<String>()
    private val downloading = HashSet<String>()
    private val unsupported = HashSet<String>()
    private val failures = HashMap<String, LensModelState>()
    private val attempts = HashMap<String, Int>()

    @Volatile
    private var lastModel: LensModelState = LensModelState.IDLE

    /** The screen's Wi-Fi-only switch. A model asked for while it is on waits for Wi-Fi. */
    fun setWifiOnly(value: Boolean) {
        wifiOnly = value
    }

    fun modelState(): LensModelState = lastModel

    /**
     * Reads one frame with [script]'s model. The boxes are in the upright picture's coordinates
     * because [image] was built with the frame's rotation.
     */
    fun recognize(image: InputImage, script: OcrScript): List<LensBlock> {
        val recognizer = when (script) {
            OcrScript.LATIN -> latin
            OcrScript.JAPANESE -> japanese
        }
        val result: Text = try {
            Tasks.await(recognizer.process(image), IDENTIFY_TIMEOUT_S, TimeUnit.SECONDS)
        } catch (t: Throwable) {
            Log.w(TAG, "OCR ($script) failed: ${t.message}")
            return emptyList()
        }
        val groups = result.textBlocks.map { block ->
            block.lines.mapNotNull { line ->
                val box = line.boundingBox ?: return@mapNotNull null
                LensLine(text = line.text, box = box.toLensBox())
            }
        }
        return LensBlocks.fromLines(groups)
    }

    /**
     * 🌐 언어 감지: what language the recognized words are in. ML Kit's identifier answers from a
     * few words, which is exactly the case here (a sign, a menu heading).
     */
    fun identify(text: String): LensDetected? {
        val probe = LensBlocks.clean(text).take(240)
        if (probe.length < 2) return null
        return try {
            val found: List<IdentifiedLanguage> =
                Tasks.await(identifier.identifyPossibleLanguages(probe), IDENTIFY_TIMEOUT_S, TimeUnit.SECONDS)
            val best = found.maxByOrNull { it.confidence } ?: return null
            LensDetected.fromTag(best.languageTag, best.confidence)
        } catch (t: Throwable) {
            Log.w(TAG, "language identification failed: ${t.message}")
            null
        }
    }

    /** True when this language's model is already usable on the phone. */
    fun isReady(tag: String): Boolean {
        val source = normalizeTag(tag) ?: return false
        return synchronized(this) { ready.contains(source) }
    }

    /**
     * Korean for [text] in [tag], or `null` while the model is still coming down — or for a
     * language ML Kit cannot translate at all, which [supports] answers up front. A translation
     * exception is shown on screen as a one-line notice and the original text stays.
     */
    fun translation(tag: String, text: String): String? {
        val source = normalizeTag(tag) ?: return null
        if (!supports(source)) return null
        cache.get(LensTranslationCache.MLKIT, source, text)?.let { return it }
        if (!isReady(source)) {
            ensureModel(source)
            return null
        }
        val translator = translator(source) ?: return null
        val cleaned = LensBlocks.clean(text)
        if (cleaned.isEmpty()) return null
        return try {
            val translated: String = Tasks.await(
                translator.translate(cleaned),
                TRANSLATE_TIMEOUT_S,
                TimeUnit.SECONDS,
            )
            cache.put(LensTranslationCache.MLKIT, source, cleaned, translated)
            translated
        } catch (t: Throwable) {
            Log.w(TAG, "translation ($source) failed: ${t.message}")
            val code = (t as? MlKitException)?.errorCode ?: -1
            onNotice("번역 오류 (${LensModelFailure.summary(code, t.message)}) — 원문 표시 중")
            null
        }
    }

    /** Whether ML Kit's on-device translation knows this language at all. */
    fun supports(tag: String): Boolean {
        val source = normalizeTag(tag) ?: return false
        if (unsupported.contains(source)) return false
        val known = runCatching { TranslateLanguage.fromLanguageTag(source) }.getOrNull() != null
        if (!known) unsupported.add(source)
        return known
    }

    /**
     * Checks the phone for [tag]'s model and, when it is missing, downloads it explicitly. Safe to
     * call from every frame: a ready or in-flight language returns at once, a failed one keeps
     * showing its reason until [retryModel] or another language is asked for.
     */
    fun ensureModel(tag: String, force: Boolean = false) {
        val source = normalizeTag(tag) ?: return
        if (!supports(source)) {
            val state = LensModelState.failed(
                summary = "ML Kit이 지원하지 않는 언어입니다",
                detail = "언어 코드: $source",
                canRetry = false,
            )
            synchronized(this) { failures[source] = state }
            publish(state)
            return
        }
        val attempt: Int
        synchronized(this) {
            if (ready.contains(source) || downloading.contains(source)) return
            val known = failures[source]
            if (known != null && !force) {
                publish(known)
                return
            }
            failures.remove(source)
            downloading.add(source)
            attempt = (attempts[source] ?: 0) + 1
            attempts[source] = attempt
        }
        publish(LensModelState.checking(wifiOnly))
        worker.execute { startDownload(source, attempt) }
    }

    /** 다시 시도: forget the failure and ask again, with the same conditions. */
    fun retryModel(tag: String? = null) {
        val tags = if (tag != null) {
            listOfNotNull(normalizeTag(tag))
        } else {
            synchronized(this) { failures.keys.toList() }
        }
        tags.forEach { ensureModel(it, force = true) }
    }

    /**
     * Downloads what the pair needs: the source language's model **and** Korean's. ML Kit's
     * `downloadModelIfNeeded` fetched both; calling `RemoteModelManager.download` by hand means
     * asking for both, or the translator has one half of the pair and never answers.
     */
    private fun startDownload(source: String, attempt: Int) {
        val languages = listOf(source, LensTranslationCache.TARGET).distinct()
        publish(LensModelState.downloading(wifiOnly))
        downloadNext(languages, index = 0, source = source, attempt = attempt)
        runCatching {
            worker.schedule(
                {
                    if (isCurrent(source, attempt) && synchronized(this) { downloading.contains(source) }) {
                        if (wifiOnly) {
                            fail(
                                source,
                                MlKitException.DEADLINE_EXCEEDED,
                                "Wi-Fi 연결을 기다리는 중입니다 — Wi-Fi에서만 받기를 끄면 지금 내려받습니다",
                                attempt,
                            )
                        } else {
                            fail(
                                source,
                                MlKitException.DEADLINE_EXCEEDED,
                                "${DOWNLOAD_TIMEOUT_S}초 동안 응답이 없습니다",
                                attempt,
                            )
                        }
                    }
                },
                DOWNLOAD_TIMEOUT_S,
                TimeUnit.SECONDS,
            )
        }
        Log.i(TAG, "download started: $languages wifiOnly=$wifiOnly")
    }

    private fun downloadNext(languages: List<String>, index: Int, source: String, attempt: Int) {
        if (!isCurrent(source, attempt)) return
        if (index >= languages.size) {
            finishReady(source, attempt)
            return
        }
        val language = languages[index]
        val conditions = DownloadConditions.Builder()
            .apply { if (wifiOnly) requireWifi() }
            .build()
        val task = try {
            manager.download(TranslateRemoteModel.Builder(language).build(), conditions)
        } catch (t: Throwable) {
            fail(source, (t as? MlKitException)?.errorCode ?: -1, t.message, attempt)
            return
        }
        task.addOnSuccessListener {
            downloadNext(languages, index + 1, source, attempt)
        }.addOnFailureListener { error ->
            val code = (error as? MlKitException)?.errorCode ?: -1
            fail(source, code, error.message, attempt)
        }.addOnCanceledListener {
            fail(source, MlKitException.CANCELLED, "다운로드가 취소되었습니다", attempt)
        }
    }

    private fun finishReady(source: String, attempt: Int? = null) {
        if (attempt != null && !isCurrent(source, attempt)) return
        synchronized(this) {
            downloading.remove(source)
            failures.remove(source)
            ready.add(source)
        }
        publish(LensModelState.ready())
        Log.i(TAG, "translation model ready: $source")
        // The card says 준비 완료 for a moment, then the screen is free for the next message.
        runCatching {
            worker.schedule(
                { if (!closed && lastModel.phase == LensModelState.Phase.READY) publish(LensModelState.IDLE) },
                1_800L,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun fail(source: String, code: Int, message: String?, attempt: Int) {
        if (!isCurrent(source, attempt)) return
        val summary = LensModelFailure.summary(code, message)
        val state = LensModelState.failed(
            summary = summary,
            detail = LensModelFailure.detail(code, message),
        )
        synchronized(this) {
            downloading.remove(source)
            failures[source] = state
        }
        publish(state)
        Log.w(TAG, "model download failed ($source): $state")
    }

    private fun isCurrent(source: String, attempt: Int): Boolean =
        !closed && synchronized(this) { attempts[source] == attempt && downloading.contains(source) }

    private fun publish(state: LensModelState) {
        if (lastModel == state && state.phase != LensModelState.Phase.READY) return
        lastModel = state
        onModel(state)
    }

    /** The languages whose models are already on the phone, used to keep the first frame quiet. */
    fun prewarm(tags: Collection<String>) {
        val wanted = tags.mapNotNull { normalizeTag(it) }.filter { supports(it) }.toSet()
        if (wanted.isEmpty()) return
        try {
            val models: Set<TranslateRemoteModel> = Tasks.await(
                manager.getDownloadedModels(TranslateRemoteModel::class.java),
                IDENTIFY_TIMEOUT_S,
                TimeUnit.SECONDS,
            )
            val present = models.map { it.language }.toSet()
            synchronized(this) { ready.addAll(wanted.intersect(present)) }
        } catch (t: Throwable) {
            Log.w(TAG, "could not read downloaded models: ${t.message}")
        }
    }

    /**
     * ML Kit spells some languages differently from the identifier: Filipino arrives as `fil`, the
     * translation model is `tl`. Everything else is passed through lower-cased.
     */
    fun normalizeTag(tag: String): String? {
        val cleaned = tag.trim().lowercase().substringBefore('-')
        if (cleaned.isBlank() || cleaned == "und") return null
        return when (cleaned) {
            "fil" -> "tl"
            else -> cleaned
        }
    }

    private fun translator(source: String): Translator? = synchronized(this) {
        translators[source] ?: runCatching {
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(source)
                .setTargetLanguage(LensTranslationCache.TARGET)
                .build()
            Translation.getClient(options).also { translators[source] = it }
        }.getOrNull()
    }

    fun close() {
        closed = true
        worker.shutdownNow()
        synchronized(this) {
            runCatching { latin.close() }
            runCatching { japanese.close() }
            runCatching { identifier.close() }
            translators.values.forEach { runCatching { it.close() } }
            translators.clear()
            cache.clear()
            ready.clear()
            downloading.clear()
            failures.clear()
            unsupported.clear()
            attempts.clear()
        }
        publish(LensModelState.IDLE)
    }

    private fun Rect.toLensBox(): LensBox = LensBox(
        left = left.toFloat(),
        top = top.toFloat(),
        right = right.toFloat(),
        bottom = bottom.toFloat(),
    ).ordered()
}
