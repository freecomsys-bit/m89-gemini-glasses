package com.parkjunuk.eartranslator.lens

import okhttp3.FormBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * The network half of the lens, kept as plain strings and arrays so every rule can be checked on the
 * JVM: what a frame sends, how an answer is read back, and — the rule that matters most — that
 * box 3's Korean is box 3's Korean.
 *
 * **Gemini.** One request per frame holds every box with its index:
 * `[{"i":0,"text":"…"},{"i":1,"text":"…"}]`, and the model is asked for a JSON array of Korean
 * strings in exactly that order. If the array is short, long, or not an array, the frame is refused
 * as a whole ([parseGeminiAnswer] answers `null`) and the original text stays: a shifted array would
 * put one sign's Korean on another sign, which is worse than no translation.
 *
 * **Google Cloud Translation (kept for the next step).** The v2 API takes `q` repeated once per
 * box, `target=ko`, and `source` only when the lens knows it; the answer's `data.translations` is
 * aligned with the `q` list, and its text is HTML-escaped (`&#39;`, `&quot;`).
 */
object LensCloudFormat {

    /** Hard ceiling on boxes in one request: a wall of text would only dilute the answer. */
    const val MAX_BOXES = 16

    // ── Gemini ───────────────────────────────────────────────────────────────────────────────

    /**
     * The instruction: short, one job, and the output shape repeated. Naming the source language
     * when the lens knows it stops the model from guessing a Chinese reading of kanji.
     */
    fun geminiPrompt(count: Int, sourceLabel: String?): String = buildString {
        append("사진에서 읽은 문구 ")
        append(count)
        append("개를 한국어로 번역해라. ")
        if (!sourceLabel.isNullOrBlank()) append("원문 언어: ").append(sourceLabel).append(". ")
        append("아래 배열의 i 순서 그대로, 같은 개수(")
        append(count)
        append(")의 한국어 문자열만 JSON 배열로 출력한다. ")
        append("설명, 번호, 배열 밖의 글자는 쓰지 않는다. 고유명사·상품명은 한국에서 쓰는 표기를 쓴다.")
    }

    /** `[{"i":0,"text":"出口"}, …]` — the boxes of one frame, indexed. */
    fun geminiInputs(texts: List<String>): JSONArray = JSONArray().apply {
        texts.take(MAX_BOXES).forEachIndexed { index, text ->
            put(JSONObject().put("i", index).put("text", text))
        }
    }

    /** The `generateContent` body: prompt + indexed boxes as one user part. */
    fun geminiBody(texts: List<String>, sourceLabel: String?, maxTokens: Int): JSONObject {
        val indexed = geminiInputs(texts)
        val prompt = geminiPrompt(minOf(texts.size, MAX_BOXES), sourceLabel) + "\n" + indexed
        return JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                ),
            )
            .put("generationConfig", JSONObject().put("maxOutputTokens", maxTokens))
    }

    /**
     * The Korean strings of one answer, or `null` when there are not exactly [count] of them.
     * Code fences, a stray leading sentence and whitespace around the array are tolerated; a
     * different count is not.
     */
    fun parseGeminiAnswer(answer: String, count: Int): List<String>? {
        val cleaned = answer.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val array = runCatching { JSONArray(cleaned) }.getOrNull()
            ?: runCatching { JSONArray(cleaned.substring(cleaned.indexOf('['), cleaned.lastIndexOf(']') + 1)) }
                .getOrNull()
            ?: return null
        if (array.length() != count) return null
        return (0 until count).map { index ->
            val item = array.opt(index)
            val text = when (item) {
                is String -> item
                is JSONObject -> item.optString("text")
                else -> ""
            }
            text.trim()
        }
    }

    /** Gemini's answer text out of the REST envelope (all parts joined). Empty when it refused. */
    fun geminiText(raw: String): String {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        val candidates = root.optJSONArray("candidates") ?: return ""
        val builder = StringBuilder()
        for (index in 0 until candidates.length()) {
            val parts = candidates.optJSONObject(index)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: continue
            for (partIndex in 0 until parts.length()) {
                val text = parts.optJSONObject(partIndex)?.optString("text").orEmpty()
                if (text.isNotBlank()) builder.append(text)
            }
        }
        return builder.toString().trim()
    }

    /** The server's own message from an error body, or the empty string. */
    fun errorMessage(raw: String): String =
        runCatching {
            JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault("")

    // ── Google Cloud Translation v2 (not called yet) ──────────────────────────────────────────

    /** `translation.googleapis.com/language/translate/v2?key=…` */
    const val GOOGLE_URL = "https://translation.googleapis.com/language/translate/v2"

    /**
     * The form body of one frame: `q` once per box, `target=ko`, `source` only when known.
     * [sourceTag] `null` lets Google detect the language itself, which is what 🌐 needs.
     */
    fun googleForm(texts: List<String>, sourceTag: String?): FormBody {
        val builder = FormBody.Builder()
        texts.take(MAX_BOXES).forEach { text -> builder.add("q", text) }
        builder.add("target", LensTranslationCache.TARGET)
        builder.add("format", "text")
        if (!sourceTag.isNullOrBlank() && sourceTag != "und") builder.add("source", sourceTag)
        return builder.build()
    }

    /** `data.translations[*].translatedText` in order, or `null` when the count does not match. */
    fun parseGoogleAnswer(raw: String, count: Int): List<String>? {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val data = root.optJSONObject("data") ?: return null
        val translations = data.optJSONArray("translations") ?: return null
        if (translations.length() != count) return null
        return (0 until count).map { index ->
            htmlUnescape(translations.optJSONObject(index)?.optString("translatedText").orEmpty()).trim()
        }
    }

    /** `&#39;` → `'`, `&quot;` → `"`, `&amp;` → `&`; the v2 API answers HTML-escaped text. */
    fun htmlUnescape(text: String): String = text
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")
}

/**
 * One frame's translations: the boxes already in the cache plus the ones the cloud just answered,
 * put back in box order. [assemble] answers `null` when the cloud's count is not exactly the number
 * of missing boxes — the frame then keeps its original text rather than a shifted translation.
 */
object LensBatch {

    data class Plan(val missing: List<Int>, val texts: List<String>) {
        val empty: Boolean get() = missing.isEmpty()
    }

    /** The boxes with no translation yet, as [texts] provides them. */
    fun plan(texts: List<String>, cached: List<String?>): Plan {
        val missing = texts.indices.filter { index ->
            index >= cached.size || cached[index].isNullOrBlank()
        }
        return Plan(missing, missing.map { texts[it] })
    }

    /** Cached values, with [fetched] filling exactly the missing slots. Null on a count mismatch. */
    fun assemble(cached: List<String?>, missing: List<Int>, fetched: List<String>?): List<String?>? {
        if (fetched == null || fetched.size != missing.size) return null
        val out = cached.toMutableList()
        missing.forEachIndexed { slot, box -> out[box] = fetched[slot].takeIf { it.isNotBlank() } }
        return out
    }

    /** True when at least one box got Korean: the frame is worth publishing. */
    fun hasTranslation(values: List<String?>): Boolean = values.any { !it.isNullOrBlank() }
}

/**
 * At most one request a second, measured with a clock a test can replace.
 *
 * The lens analyzes about three frames a second; without this a menu held up for a minute would be
 * thirty requests a minute of the same words. The cache already answers repeats, so this only keeps
 * a *changed* frame (a hand moving, a page turning) from spending the key on every frame.
 */
class LensThrottle(
    private val minIntervalMs: Long = 1_000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    @Volatile
    private var lastAt = Long.MIN_VALUE

    /** True when a request may go now; records the moment when it does. */
    @Synchronized
    fun tryAcquire(): Boolean {
        val now = clock()
        if (lastAt != Long.MIN_VALUE && now - lastAt < minIntervalMs) return false
        lastAt = now
        return true
    }

    /** How long until the next request may go (0 when it may go now). */
    @Synchronized
    fun waitMs(): Long {
        val now = clock()
        if (lastAt == Long.MIN_VALUE) return 0L
        return (minIntervalMs - (now - lastAt)).coerceAtLeast(0L)
    }
}
