package com.parkjunuk.eartranslator.lens

import android.content.Context
import android.graphics.Rect
import android.util.Log
import com.google.android.gms.tasks.Tasks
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
import java.util.concurrent.TimeUnit

/**
 * The on-device half of the lens: ML Kit reads the picture, identifies the language when asked, and
 * translates to Korean — all on the phone, with no API key, no network per frame and no Gemini
 * call. Plan: `text-recognition` (+ `text-recognition-japanese`), `language-id`, `translate`.
 *
 * Everything here blocks on ML Kit's `Task`s and must be called from a background thread; the only
 * caller is the analyzer that CameraX runs on its own executor.
 *
 * The first use of a language pair downloads its translation model (about 30 MB, once per device).
 * [translation] never waits for that download: it asks [prepare] to start it, answers `null` for
 * the frames that arrive meanwhile (the screen shows the original text), and reports the wait
 * through [onStatus] so the user knows why there is no Korean yet. ML Kit exposes no byte-level
 * progress for the download, so the message is a state, not a percentage.
 */
internal class LensEngine(
    context: Context,
    private val onStatus: (String?) -> Unit,
) {
    private companion object {
        const val TAG = "LensEngine"
        const val TRANSLATE_TIMEOUT_S = 8L
        const val IDENTIFY_TIMEOUT_S = 4L
        const val MODEL_SIZE_NOTE = "약 30MB"
    }

    private val appContext = context.applicationContext
    private val cache = LensTranslationCache()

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

    /**
     * Korean for [text] in [tag], or `null` while the model is still coming down — or for a language
     * ML Kit cannot translate at all, which [supports] answers up front.
     */
    fun translation(tag: String, text: String): String? {
        val source = normalizeTag(tag) ?: return null
        if (!supports(source)) return null
        cache.get(source, text)?.let { return it }
        if (!ready.contains(source)) {
            prepare(source)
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
            cache.put(source, cleaned, translated)
            translated
        } catch (t: Throwable) {
            Log.w(TAG, "translation ($source) failed: ${t.message}")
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
     * Starts (once) the download of [tag]'s translation model, and tells the screen what is
     * happening. A model already on the phone resolves at once, so a language used yesterday opens
     * with no message at all.
     */
    fun prepare(tag: String) {
        val source = normalizeTag(tag) ?: return
        if (!supports(source)) return
        synchronized(this) {
            if (ready.contains(source) || downloading.contains(source)) return
            downloading.add(source)
        }
        onStatus("한국어 번역 모델 내려받는 중… (처음 한 번만, $MODEL_SIZE_NOTE)")
        // No Wi-Fi requirement: the traveler is on mobile data in Fukuoka, and a 30 MB download
        // that waits for hotel Wi-Fi would leave the screen showing original text all day.
        val conditions = DownloadConditions.Builder().build()
        val translator = translator(source)
        if (translator == null) {
            synchronized(this) { downloading.remove(source) }
            onStatus(null)
            return
        }
        translator.downloadModelIfNeeded(conditions).addOnSuccessListener {
            synchronized(this) {
                downloading.remove(source)
                ready.add(source)
            }
            onStatus(null)
            Log.i(TAG, "translation model ready: $source")
        }.addOnFailureListener { error ->
            synchronized(this) {
                downloading.remove(source)
                unsupported.add(source)
            }
            onStatus(
                "번역 모델을 내려받지 못했습니다. 인터넷 연결을 확인하고 렌즈를 다시 열어 주세요. (원문만 표시 중)",
            )
            Log.w(TAG, "translation model download failed ($source): ${error.message}")
        }
    }

    /** The languages whose models are already on the phone, used to keep the first frame quiet. */
    fun prewarm(tags: Collection<String>) {
        val wanted = tags.mapNotNull { normalizeTag(it) }.filter { supports(it) }.toSet()
        if (wanted.isEmpty()) return
        try {
            val models: Set<TranslateRemoteModel> = Tasks.await(
                RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java),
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
        synchronized(this) {
            runCatching { latin.close() }
            runCatching { japanese.close() }
            runCatching { identifier.close() }
            translators.values.forEach { runCatching { it.close() } }
            translators.clear()
            cache.clear()
            ready.clear()
            downloading.clear()
        }
        onStatus(null)
    }

    private fun Rect.toLensBox(): LensBox = LensBox(
        left = left.toFloat(),
        top = top.toFloat(),
        right = right.toFloat(),
        bottom = bottom.toFloat(),
    ).ordered()
}
