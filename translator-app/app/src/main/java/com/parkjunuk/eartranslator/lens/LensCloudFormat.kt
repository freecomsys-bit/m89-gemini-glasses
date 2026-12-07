package com.parkjunuk.eartranslator.lens

import okhttp3.FormBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * The network half of the lens, kept as plain strings and arrays so every rule can be checked on the
 * JVM: what a frame sends, how an answer is read back, and — the rule that matters most — that
 * box 3's Korean is box 3's Korean.
 *
 * **Gemini.** One request per chunk of at most [MAX_BOXES] boxes, each with its index:
 * `[{"i":0,"text":"…"},{"i":1,"text":"…"}]`, and the model is asked for a JSON array of
 * `{"i":n,"text":"한국어"}` objects. Reading the answer back by its own `i` (not by position) is what
 * makes a partial answer safe: 1.0.20 accepts the boxes that came back and leaves the others as they
 * were instead of throwing the whole frame away ([LensBatch.applyAnswers]).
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
     * when the lens knows it stops the model from guessing a Chinese reading of kanji. The answer is
     * asked for as objects carrying their own index, so a missing item can be spotted instead of
     * shifting every later translation onto the wrong box.
     */
    fun geminiPrompt(count: Int, sourceLabel: String?): String = buildString {
        append("사진에서 읽은 문구 ")
        append(count)
        append("개를 한국어로 번역해라. ")
        if (!sourceLabel.isNullOrBlank()) append("원문 언어: ").append(sourceLabel).append(". ")
        append("아래 배열의 i 순서 그대로, 같은 개수(")
        append(count)
        append(")의 {\"i\": 번호, \"text\": \"한국어 번역\"} 객체만 JSON 배열로 출력한다. ")
        append("설명, 번호, 배열 밖의 글자는 쓰지 않는다. 고유명사·상품명은 한국에서 쓰는 표기를 쓴다. ")
        append("번역하기 어려운 항목도 빼지 말고 원문을 text에 그대로 넣는다.")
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
     * The response shape, when the model accepts a schema: an array of `{"i": n, "text": "…"}`.
     * A model that refuses it answers HTTP 400 and the request is sent again without it.
     */
    fun geminiSchema(): JSONObject = JSONObject()
        .put("type", "ARRAY")
        .put(
            "items",
            JSONObject()
                .put("type", "OBJECT")
                .put(
                    "properties",
                    JSONObject()
                        .put("i", JSONObject().put("type", "INTEGER"))
                        .put("text", JSONObject().put("type", "STRING")),
                )
                .put("required", JSONArray().put("i").put("text")),
        )

    /** The array inside an answer: bare, fenced, or wrapped in a sentence. */
    fun answerArray(answer: String): JSONArray? {
        val cleaned = answer.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        return runCatching { JSONArray(cleaned) }.getOrNull()
            ?: runCatching {
                val start = cleaned.indexOf('[')
                val end = cleaned.lastIndexOf(']')
                if (start < 0 || end <= start) null else JSONArray(cleaned.substring(start, end + 1))
            }.getOrNull()
    }

    /**
     * The Korean strings of one answer, or `null` when there are not exactly [count] of them.
     * Code fences, a stray leading sentence and whitespace around the array are tolerated; a
     * different count is not. Kept for the strict reading; the lens itself uses
     * [parseGeminiIndexedAnswer] so one missing box no longer costs the whole frame.
     */
    fun parseGeminiAnswer(answer: String, count: Int): List<String>? {
        val array = answerArray(answer) ?: return null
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

    /**
     * One answer as a list of [count] slots, each the Korean for that box or `null` when the model
     * skipped it. Objects carrying `i` are placed by that index, so a short answer only leaves the
     * skipped boxes empty. A plain string array carries no index, so it is accepted only when its
     * length matches exactly — otherwise one translation would land on another box.
     */
    fun parseGeminiIndexedAnswer(answer: String, count: Int): List<String?>? {
        val array = answerArray(answer) ?: return null
        if (count <= 0) return if (array.length() == 0) emptyList() else null
        val slots = arrayOfNulls<String>(count)
        var indexed = 0
        var objects = 0
        for (position in 0 until array.length()) {
            val item = array.opt(position)
            if (item !is JSONObject) continue
            objects++
            val index = item.optInt("i", -1)
            if (index < 0 || index >= count) continue
            slots[index] = item.optString("text").trim()
            indexed++
        }
        if (indexed > 0) return slots.toList()
        // No index anywhere: only an exact-length string array can be trusted positionally.
        val strings = (0 until array.length()).map { position ->
            when (val item = array.opt(position)) {
                is String -> item.trim()
                is JSONObject -> item.optString("text").trim()
                else -> ""
            }
        }
        if (strings.size != count) return null
        if (objects == array.length() && strings.all { it.isBlank() }) return null
        return strings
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

    /** Why a candidate stopped: MAX_TOKENS means the answer was cut and the count may be short. */
    fun geminiFinishReason(raw: String): String? =
        runCatching {
            JSONObject(raw).optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optString("finishReason")
        }.getOrNull()?.takeIf { it.isNotBlank() }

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
 * Whether a string is Korean the user can read.
 *
 * 1.0.19 showed whatever Gemini returned. On a snack bag with English print beside the Japanese the
 * model sometimes answers with the Latin brand name unchanged (or with the Japanese), and the screen
 * then looked like nothing had been translated. 1.0.20 accepts an answer only when it actually
 * carries Hangul; anything else is dropped and that box keeps the phone's own translation or the
 * original. A number-only string ("35.5g", a barcode column) is dropped the same way.
 */
object LensKorean {

    fun isSyllable(c: Char): Boolean = c in '\uAC00'..'\uD7A3'

    fun isJamo(c: Char): Boolean =
        c in '\u1100'..'\u11FF' || c in '\u3130'..'\u318F' || c in '\uA960'..'\uA97F' || c in '\uD7B0'..'\uD7FF'

    /** True when the text has at least one Hangul syllable or jamo. */
    fun hasHangul(text: String): Boolean = text.any { isSyllable(it) || isJamo(it) }

    /**
     * The answer to display for one box, or `null` when it is not Korean at all. Blank answers and
     * Latin/kana/kanji-only answers are refused; a mixed answer such as "BABY STAR 라면" is kept
     * because it does carry Korean.
     */
    fun accept(answer: String?): String? {
        val value = answer?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (!hasHangul(value)) return null
        return value
    }
}

/**
 * One frame's translations: the boxes already in the cache plus the ones the cloud just answered,
 * put back in box order.
 *
 * 1.0.20 stops refusing a whole frame for one bad answer. [applyAnswers] accepts each box's Korean
 * on its own, drops answers that carry no Hangul ([LensKorean]), and reports exactly which values
 * may be cached — so a bag whose print produced one untranslatable line still shows Korean on every
 * other line instead of reverting all of them to Japanese.
 */
object LensBatch {

    data class Plan(val missing: List<Int>, val texts: List<String>) {
        val empty: Boolean get() = missing.isEmpty()
    }

    /** One request's worth of missing boxes: [slots] index into [Plan.missing], [texts] go out. */
    data class Chunk(val slots: List<Int>, val texts: List<String>)

    /** The frame with its accepted Korean and the values worth keeping for the next frames. */
    data class Filled(
        val values: List<String?>,
        val accepted: Map<Int, String>,
        val rejected: Int,
    )

    /** The boxes with no translation yet, as [texts] provides them. */
    fun plan(texts: List<String>, cached: List<String?>): Plan {
        val missing = texts.indices.filter { index ->
            index >= cached.size || cached[index].isNullOrBlank()
        }
        return Plan(missing, missing.map { texts[it] })
    }

    /**
     * [plan] cut into requests of at most [size] boxes, in box order. A frame with more boxes than
     * one request holds (a label with a whole ingredient table) is answered by several calls whose
     * results are put back together slot by slot.
     */
    fun chunks(plan: Plan, size: Int = LensCloudFormat.MAX_BOXES): List<Chunk> {
        if (plan.empty || size <= 0) return emptyList()
        return plan.missing.indices.chunked(size).map { range ->
            Chunk(slots = range.map { plan.missing[it] }, texts = range.map { plan.texts[it] })
        }
    }

    /**
     * Cached values with [fetched] filling exactly the missing slots. Null on a count mismatch.
     * Kept as the strict reading used by the tests; the lens uses [applyAnswers].
     */
    fun assemble(cached: List<String?>, missing: List<Int>, fetched: List<String>?): List<String?>? {
        if (fetched == null || fetched.size != missing.size) return null
        val out = cached.toMutableList()
        missing.forEachIndexed { slot, box -> out[box] = fetched[slot].takeIf { it.isNotBlank() } }
        return out
    }

    /**
     * One chunk's answer put back into the frame, box by box. [fetched] is aligned with [missing]
     * and may be shorter (a model that skipped items) or hold blanks; only values that pass
     * [LensKorean.accept] are written. Nothing here can fail: a frame half answered is a frame half
     * translated, which is what the user asked to see.
     */
    fun applyAnswers(
        cached: List<String?>,
        missing: List<Int>,
        fetched: List<String?>?,
    ): Filled {
        val out = cached.toMutableList()
        val accepted = LinkedHashMap<Int, String>()
        var rejected = 0
        missing.forEachIndexed { slot, box ->
            val raw = fetched?.getOrNull(slot)
            val value = LensKorean.accept(raw)
            if (value != null) {
                if (box in out.indices) out[box] = value
                accepted[box] = value
            } else if (!raw.isNullOrBlank()) {
                rejected++
            }
        }
        return Filled(values = out, accepted = accepted, rejected = rejected)
    }

    /** True when at least one box got Korean: the frame is worth publishing. */
    fun hasTranslation(values: List<String?>): Boolean = values.any { !it.isNullOrBlank() }
}

/**
 * What the lens says about a frame it could only partly translate.
 *
 * 1.0.19 left the user with "번역 지연" forever or a single technical line. These sentences say
 * what happened in the user's terms and what to do next, and the caller keeps them on screen until
 * a later frame succeeds — so a failure is readable for longer than a glance.
 */
object LensReport {

    data class Outcome(
        /** Readable boxes drawn this frame. */
        val boxes: Int,
        /** Boxes that have Korean. */
        val korean: Int,
        /** Answers the model did return but that held no Hangul. */
        val rejected: Int = 0,
        /** Requests whose answer could not be matched to the boxes at all. */
        val failedChunks: Int = 0,
    )

    fun notice(outcome: Outcome): String? = when {
        outcome.korean == 0 && outcome.rejected > 0 ->
            "Gemini가 한국어 대신 원문을 보내 원문으로 표시합니다 — ⚡ 빠른 번역을 고르면 휴대폰에서 번역합니다"
        outcome.korean == 0 -> null
        outcome.failedChunks > 0 ->
            "Gemini 응답이 상자 수와 맞지 않아 일부 원문 표시 (${outcome.korean}/${outcome.boxes})"
        outcome.korean < outcome.boxes ->
            "이 화면은 글자가 많아 일부만 번역했습니다 (${outcome.korean}/${outcome.boxes})"
        else -> null
    }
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
