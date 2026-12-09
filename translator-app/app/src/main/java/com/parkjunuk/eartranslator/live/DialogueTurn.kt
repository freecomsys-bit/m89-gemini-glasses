package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.EarPrefs
import com.parkjunuk.eartranslator.prefs.SituationPreset
import org.json.JSONObject

/**
 * 1.0.23: one 👥 sentence for the 🧱 3단 mode — the request that both names the language and
 * translates it, and the reading of its answer.
 *
 * The live session's failure was not the prompt: a speech-to-speech model that keeps hearing the
 * same sentence drifts, and then talks instead of translating. Asking a text model once, with the
 * audio in hand and a JSON shape to fill, makes that drift impossible by construction — there is no
 * turn to answer, only a document to return.
 *
 * One request must do both jobs because the pair has two directions and only the audio says which
 * one applies: a Korean sentence is the L speaker's and belongs in R's ear as Japanese; a Japanese
 * sentence is the other way round. So the model is told the two languages and asked back:
 *
 *     {"source_language": "Korean", "transcript": "감사합니다", "translation": "ありがとうございます"}
 *
 * Nothing here trusts the model's own choice of output language either: [target] re-derives it from
 * the pair, so the ear is decided by the app — the same rule 1.0.4 already uses for the live mode.
 *
 * Pure Kotlin (no Android types beyond org.json), so the prompt, the parser and the direction are
 * all pinned by JVM tests ([DialogueTurnTest]).
 */
object DialogueTurn {
    /** What one answer said: the language it named (when it named one), the words and the translation. */
    data class Parsed(
        val source: ConversationLanguage?,
        val transcript: String,
        val translation: String,
    )

    /**
     * The one-shot request for a pair. [left] speaks [ConversationLanguage] in the L earbud, [right]
     * in the R earbud; whichever spoke is translated into the other one.
     */
    fun prompt(
        left: ConversationLanguage,
        right: ConversationLanguage,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): String = buildString {
        append("You are a precise, natural interpreter for two people who share one phone microphone. ")
        append("The person wearing the LEFT earbud speaks ${left.spoken}; ")
        append("the person wearing the RIGHT earbud speaks ${right.spoken}. ")
        append("Listen to the audio clip, which is one short utterance by one of them. ")
        if (left == right) {
            append("They speak the same language, so write down what was said in that language. ")
        } else {
            append("Detect which of the two languages was spoken. ")
            append("If it is ${left.spoken}, translate it into ${right.spoken}. ")
            append("If it is ${right.spoken}, translate it into ${left.spoken}. ")
        }
        append("Translate the meaning exactly: add nothing, drop nothing, answer nothing, ")
        append("explain nothing, greet nobody. Speak the way people actually talk. ")
        if (situation.hint.isNotBlank()) append(situation.hint).append(' ')
        append("Return ONLY this JSON object, on one line, with those three keys: ")
        append("""{"source_language":"${left.spoken} or ${right.spoken}","transcript":"the words that were said, in the language they were said in","translation":"the translation into the other language"}""")
    }

    /** The one retry, after an answer that was not the JSON above. */
    fun strictPrompt(
        left: ConversationLanguage,
        right: ConversationLanguage,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): String = buildString {
        append(prompt(left, right, situation))
        append(" Your previous answer was not valid JSON. ")
        append("Output nothing but the JSON object: no code fence, no sentence before or after it.")
    }

    /**
     * Reads one answer, or null when it is not the shape that was asked for — which is what makes
     * the caller retry once and then report a failure instead of putting a half-answer on screen.
     *
     * A code fence, a leading sentence or a trailing comment is tolerated (the object is cut out of
     * the text); a missing or blank translation is not, because there would be nothing to say.
     */
    fun parse(answer: String): Parsed? {
        val json = objectOf(answer) ?: return null
        val transcript = json.optString("transcript").trim()
        val translation = json.optString("translation").trim()
        if (translation.isBlank()) return null
        val named = firstName(json, "source_language", "sourceLanguage", "language", "source")
        return Parsed(languageOf(named), transcript, translation)
    }

    /** The language the model named, read from its name, its Korean label or its ISO code. */
    fun languageOf(name: String?): ConversationLanguage? {
        val clean = name?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        val primary = clean.substringBefore('-').substringBefore('_')
        return CODES[clean]
            ?: CODES[primary]
            ?: CODES[clean.substringBefore(' ')]
            ?: CODES[clean.substringBefore('(').trim()]
    }

    /**
     * The names a model uses for the five languages, and the codes it may print instead: `ko`,
     * `ko-KR`, `Korean`, `한국어`. The region subtag is dropped before the lookup, so `ja-JP` and
     * `ja` are the same answer.
     */
    private val CODES: Map<String, ConversationLanguage> = buildMap {
        for (language in ConversationLanguage.entries) {
            put(language.spoken.lowercase(), language)
            put(language.label.lowercase(), language)
            put(language.name.lowercase(), language)
        }
        put("ko", ConversationLanguage.KOREAN)
        put("kr", ConversationLanguage.KOREAN)
        put("en", ConversationLanguage.ENGLISH)
        put("ja", ConversationLanguage.JAPANESE)
        put("jp", ConversationLanguage.JAPANESE)
        put("zh", ConversationLanguage.CHINESE)
        put("cn", ConversationLanguage.CHINESE)
        put("mandarin", ConversationLanguage.CHINESE)
        put("chinese (simplified)", ConversationLanguage.CHINESE)
        put("fil", ConversationLanguage.FILIPINO)
        put("tl", ConversationLanguage.FILIPINO)
        put("tagalog", ConversationLanguage.FILIPINO)
        put("filipino (tagalog)", ConversationLanguage.FILIPINO)
    }

    /**
     * The language the sentence has to come out in.
     *
     * The model's own answer is only a hint: [source] may be null (it named a third language, or
     * none), and then the writing system of the transcript decides, exactly as the live mode's
     * [DualEarRouter] did. A pair of the same language translates into itself — there is nothing to
     * translate, and the transcript stands in for the translation.
     */
    fun target(
        source: ConversationLanguage?,
        transcript: String,
        left: ConversationLanguage,
        right: ConversationLanguage,
    ): ConversationLanguage? {
        if (left == right) return left
        val spoken = source ?: spokenSide(transcript, left, right) ?: return null
        return when (spoken) {
            left -> right
            right -> left
            else -> null
        }
    }

    /** Which of the two languages [text] is written in; null when its script names neither side. */
    fun spokenSide(
        text: String,
        left: ConversationLanguage,
        right: ConversationLanguage,
    ): ConversationLanguage? = when (DualEarRouter(left, right).speakerChannel(text)) {
        EarChannel.LEFT -> left
        EarChannel.RIGHT -> right
        else -> null
    }

    /** The ear [target] is spoken into: the wearer of that language is the one who understands it. */
    fun earOf(target: ConversationLanguage, left: ConversationLanguage, right: ConversationLanguage): EarChannel =
        DualEarRouter(left, right).channelOf(target)

    /** True when the two languages are one and the same: write it down, do not translate it. */
    fun isSameLanguage(left: ConversationLanguage, right: ConversationLanguage): Boolean = left == right

    /** The parsed answer as the pieces the session puts on screen, or null when it is unusable. */
    fun read(
        answer: String,
        left: ConversationLanguage,
        right: ConversationLanguage,
    ): Reading? {
        val parsed = parse(answer) ?: return null
        val target = target(parsed.source, parsed.transcript, left, right) ?: return null
        val translation = if (isSameLanguage(left, right)) {
            parsed.translation.ifBlank { parsed.transcript }
        } else {
            parsed.translation
        }
        if (translation.isBlank()) return null
        return Reading(target, parsed.transcript, translation)
    }

    /** One answered sentence, with the direction already settled by the app. */
    data class Reading(
        val target: ConversationLanguage,
        val transcript: String,
        val translation: String,
    )

    /** Reads the settings the request is built from, so the session does not repeat the lookup. */
    fun promptFor(prefs: EarPrefs): String = prompt(prefs.leftLanguage, prefs.rightLanguage, prefs.situation)

    private fun objectOf(answer: String): JSONObject? {
        val text = answer.trim()
        if (text.isEmpty()) return null
        val body = text
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        runCatching { JSONObject(body) }.getOrNull()?.let { return it }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull()
        }
        return null
    }

    private fun firstName(json: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            val value = runCatching { json.optString(key) }.getOrNull()
            if (!value.isNullOrBlank()) return value
        }
        return null
    }
}
