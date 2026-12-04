package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AiEngine
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * 1.0.9: what the app has spent on Gemini and OpenAI, estimated on the phone.
 *
 * Neither provider exposes the remaining credit over a normal API key, so the settings screen
 * shows the amount the user typed in when topping up minus what this file has estimated the app
 * spent since. Everything here is pure arithmetic so the JVM tests can pin the numbers without a
 * network or an Android device:
 *
 *  - a call that reports `usageMetadata` / `usage` is priced per token with the list prices below,
 *  - a call that reports nothing is priced with one conservative per-call figure,
 *  - a live session is priced per second of audio (mic in, model speech out) unless the server
 *    reported token usage for it.
 *
 * The prices are the published list prices of the models this app opens (USD per 1,000,000 tokens,
 * and the equivalent per-minute figures for realtime audio), rounded down to the discounts free
 * tiers and cached input give. They are estimates by design: the card says so, and the 공식 잔액
 * 확인 button goes to the provider's own billing page for the real number.
 */
object UsageTracker {
    /** The rough exchange rate the card uses beside the dollar figure. */
    const val KRW_PER_USD = 1_400.0

    // ── live audio, per minute of streaming ──────────────────────────────────
    //
    // Gemini Live native audio: $0.75/1M audio input tokens and $3.00/1M audio output tokens, and
    // the Live API counts 32 audio tokens per second (1,920 per minute) → $0.0014 in / $0.0058 out.
    // OpenAI gpt-realtime: $32/1M audio input and $64/1M audio output, the published "per minute"
    // figures ($0.06 in / $0.24 out).
    const val GEMINI_LIVE_INPUT_PER_MINUTE_USD = 0.0014
    const val GEMINI_LIVE_OUTPUT_PER_MINUTE_USD = 0.0058
    const val OPENAI_REALTIME_INPUT_PER_MINUTE_USD = 0.06
    const val OPENAI_REALTIME_OUTPUT_PER_MINUTE_USD = 0.24

    /**
     * When no model audio was seen at all (a session that only listened), the spoken part is still
     * billed: a live interpreter answers about a third as long as it listens. Used for the output
     * side of the per-second estimate only.
     */
    const val DEFAULT_SPEECH_RATIO = 0.35

    // ── per-call fallbacks when the response carries no token metadata ───────
    /** One one-sentence translation: roughly 2 s of audio in and 40 tokens out. */
    const val GEMINI_TRANSLATE_FALLBACK_USD = 0.0004
    const val OPENAI_TRANSLATE_FALLBACK_USD = 0.0010

    /** One precise photo analysis: the picture alone is ~1,000 tokens in. */
    const val GEMINI_VISION_FALLBACK_USD = 0.0016
    const val OPENAI_VISION_FALLBACK_USD = 0.0030

    /** USD per 1,000,000 tokens of one model family. */
    data class TokenPrice(
        val inputAudio: Double = 0.0,
        val inputText: Double = 0.0,
        val cachedInput: Double = 0.0,
        val outputAudio: Double = 0.0,
        val outputText: Double = 0.0,
    )

    /** How many tokens of each kind one response or one session reported. */
    data class TokenUsage(
        val inputAudioTokens: Long = 0,
        val inputTextTokens: Long = 0,
        val cachedInputTokens: Long = 0,
        val outputAudioTokens: Long = 0,
        val outputTextTokens: Long = 0,
    ) {
        val isEmpty: Boolean
            get() = inputAudioTokens == 0L && inputTextTokens == 0L && cachedInputTokens == 0L &&
                outputAudioTokens == 0L && outputTextTokens == 0L

        operator fun plus(other: TokenUsage): TokenUsage = TokenUsage(
            inputAudioTokens = inputAudioTokens + other.inputAudioTokens,
            inputTextTokens = inputTextTokens + other.inputTextTokens,
            cachedInputTokens = cachedInputTokens + other.cachedInputTokens,
            outputAudioTokens = outputAudioTokens + other.outputAudioTokens,
            outputTextTokens = outputTextTokens + other.outputTextTokens,
        )

        companion object {
            val EMPTY = TokenUsage()
        }
    }

    private val GEMINI_LIVE_PRICE = TokenPrice(
        inputAudio = 0.75,
        inputText = 0.50,
        cachedInput = 0.18,
        outputAudio = 3.00,
        outputText = 2.00,
    )

    private val OPENAI_REALTIME_PRICE = TokenPrice(
        inputAudio = 32.0,
        inputText = 4.00,
        cachedInput = 0.40,
        outputAudio = 64.0,
        outputText = 24.0,
    )

    /**
     * The REST models the one-shot translator and the vision analyzer walk.
     * Gemini 3.5 Flash-Lite (the first translation model) and 3.8/3.6 Flash share the Flash rate
     * here: the lite rate is used for a `lite` model, the Pro rate for a `pro` model.
     */
    private val GEMINI_FLASH_PRICE = TokenPrice(
        inputAudio = 0.30,
        inputText = 0.30,
        cachedInput = 0.075,
        outputAudio = 2.50,
        outputText = 2.50,
    )
    private val GEMINI_FLASH_LITE_PRICE = TokenPrice(
        inputAudio = 0.10,
        inputText = 0.10,
        cachedInput = 0.025,
        outputAudio = 0.40,
        outputText = 0.40,
    )
    private val GEMINI_PRO_PRICE = TokenPrice(
        inputAudio = 1.25,
        inputText = 1.25,
        cachedInput = 0.31,
        outputAudio = 10.0,
        outputText = 10.0,
    )

    /** `gpt-4o-mini` (transcription follow-up, first vision model). */
    private val OPENAI_MINI_PRICE = TokenPrice(
        inputText = 0.15,
        cachedInput = 0.075,
        outputText = 0.60,
    )

    /** `gpt-4o` (the vision model's second try). */
    private val OPENAI_FULL_PRICE = TokenPrice(
        inputText = 2.50,
        cachedInput = 1.25,
        outputText = 10.0,
    )

    /** What one reported token usage costs at [price]. */
    fun tokenCostUsd(usage: TokenUsage, price: TokenPrice): Double {
        val perMillion =
            usage.inputAudioTokens * price.inputAudio +
                usage.inputTextTokens * price.inputText +
                usage.cachedInputTokens * price.cachedInput +
                usage.outputAudioTokens * price.outputAudio +
                usage.outputTextTokens * price.outputText
        return perMillion / 1_000_000.0
    }

    /** A Gemini Live turn (or a whole session) the server reported usage for. */
    fun geminiLiveCostUsd(usage: TokenUsage): Double =
        if (usage.isEmpty) 0.0 else tokenCostUsd(usage, GEMINI_LIVE_PRICE)

    /** An OpenAI Realtime turn (or a whole session) the server reported usage for. */
    fun openAiRealtimeCostUsd(usage: TokenUsage): Double =
        if (usage.isEmpty) 0.0 else tokenCostUsd(usage, OPENAI_REALTIME_PRICE)

    /**
     * A live session with no token usage from the server: seconds of microphone audio in and of
     * model speech out at the per-minute list price. When no model audio was measured, the spoken
     * side is assumed to be [DEFAULT_SPEECH_RATIO] of the listening time.
     */
    fun liveSecondsCostUsd(
        engine: AiEngine,
        inputSeconds: Double,
        outputSeconds: Double,
    ): Double {
        val listened = max(0.0, inputSeconds)
        val spoken = if (outputSeconds > 0.0) outputSeconds else listened * DEFAULT_SPEECH_RATIO
        val (inPerMinute, outPerMinute) = when (engine) {
            AiEngine.GEMINI -> GEMINI_LIVE_INPUT_PER_MINUTE_USD to GEMINI_LIVE_OUTPUT_PER_MINUTE_USD
            AiEngine.OPENAI -> OPENAI_REALTIME_INPUT_PER_MINUTE_USD to OPENAI_REALTIME_OUTPUT_PER_MINUTE_USD
        }
        return (listened / 60.0) * inPerMinute + (spoken / 60.0) * outPerMinute
    }

    /** The list price of one Gemini REST model, by the family name in its id. */
    fun geminiRestPrice(model: String): TokenPrice {
        val id = model.lowercase()
        return when {
            id.contains("pro") -> GEMINI_PRO_PRICE
            id.contains("lite") -> GEMINI_FLASH_LITE_PRICE
            else -> GEMINI_FLASH_PRICE
        }
    }

    /** A one-shot Gemini translation; [usage] null means the response reported none. */
    fun geminiTranslateCostUsd(model: String, usage: TokenUsage?): Double =
        if (usage == null || usage.isEmpty) {
            GEMINI_TRANSLATE_FALLBACK_USD
        } else {
            tokenCostUsd(usage, geminiRestPrice(model))
        }

    /** A one-shot OpenAI translation: transcription tokens are not reported, so only the chat is. */
    fun openAiTranslateCostUsd(model: String, usage: TokenUsage?): Double =
        if (usage == null || usage.isEmpty) {
            OPENAI_TRANSLATE_FALLBACK_USD
        } else {
            tokenCostUsd(usage, if (model.contains("mini")) OPENAI_MINI_PRICE else OPENAI_FULL_PRICE)
        }

    /** A precise photo analysis on Gemini. */
    fun geminiVisionCostUsd(model: String, usage: TokenUsage?): Double =
        if (usage == null || usage.isEmpty) {
            GEMINI_VISION_FALLBACK_USD
        } else {
            tokenCostUsd(usage, geminiRestPrice(model))
        }

    /** A precise photo analysis on OpenAI. */
    fun openAiVisionCostUsd(model: String, usage: TokenUsage?): Double =
        if (usage == null || usage.isEmpty) {
            OPENAI_VISION_FALLBACK_USD
        } else {
            tokenCostUsd(usage, if (model.contains("mini")) OPENAI_MINI_PRICE else OPENAI_FULL_PRICE)
        }

    // ── what the settings card shows ─────────────────────────────────────────

    /** "$0.14" from $0.14, and four decimals for the amounts a short session really costs. */
    fun formatUsd(usd: Double): String {
        val safe = if (usd.isNaN() || usd.isInfinite() || usd < 0.0) 0.0 else usd
        return if (safe >= 0.01) {
            "$" + String.format(java.util.Locale.US, "%.2f", safe)
        } else if (safe >= 0.00005) {
            "$" + String.format(java.util.Locale.US, "%.4f", safe)
        } else {
            "$0.0000"
        }
    }

    /** "약 200원" beside the dollar figure; "1원 미만" for a fraction of a won. */
    fun formatKrw(usd: Double): String {
        val safe = if (usd.isNaN() || usd.isInfinite() || usd < 0.0) 0.0 else usd
        val won = (safe * KRW_PER_USD).roundToLong()
        return if (won <= 0L) "1원 미만" else "약 ${formatGrouped(won)}원"
    }

    /** "$0.14 (약 200원)". */
    fun formatUsdWithKrw(usd: Double): String = "${formatUsd(usd)} (${formatKrw(usd)})"

    /** What is left of the [charge] after [used]; null when no charge was entered. */
    fun remainingUsd(charge: Double?, used: Double): Double? {
        if (charge == null) return null
        return charge - max(0.0, used)
    }

    /** True when the estimate passed the charge the user entered. */
    fun overCharge(charge: Double?, used: Double): Boolean =
        charge != null && used > charge + 0.00005

    /**
     * The charge typed on the card: "10", "$10.00", "5,5" and " 7.5 " all read as dollars.
     * Blank clears it (null). A negative or unreadable entry is refused so the field keeps what
     * the user typed instead of silently storing nonsense.
     */
    fun parseCharge(text: String): Double? {
        val cleaned = text.trim().removePrefix("$").replace(",", ".").trim()
        if (cleaned.isBlank()) return null
        val value = cleaned.toDoubleOrNull() ?: return null
        if (value < 0.0 || value > 100_000.0 || value.isNaN()) return null
        return value
    }

    private fun formatGrouped(value: Long): String {
        val digits = value.toString()
        val builder = StringBuilder()
        for ((index, char) in digits.withIndex()) {
            if (index > 0 && (digits.length - index) % 3 == 0) builder.append(',')
            builder.append(char)
        }
        return builder.toString()
    }
}

/**
 * Counts the audio of one live session: how long the microphone streamed, and how much model
 * speech came back.
 *
 * Both are measured rather than assumed: the input side is wall-clock time during which the socket
 * was ready and the mic was open (a reconnect or a mute stops the segment, because nothing is
 * being sent), and the output side is the PCM the server sent, 24 kHz mono PCM16 at 48,000 bytes
 * per second.
 *
 * [sample] returns the audio since the previous sample, so a session can be flushed into the
 * saved total every so often and still add exactly what a later flush or a stop adds.
 */
class LiveUsageMeter(private val sampleRate: Int = 24_000) {
    data class Sample(val inputSeconds: Double, val outputSeconds: Double) {
        val isEmpty: Boolean get() = inputSeconds <= 0.0 && outputSeconds <= 0.0
    }

    /** Total milliseconds the microphone has been streaming, including the open segment. */
    private var streamedMs = 0L

    /** The part of [streamedMs] already handed out by [sample]. */
    private var sampledMs = 0L

    /** Bytes of model audio received but not handed out yet. */
    private var outputBytes = 0L

    private var segmentStartMs = -1L

    val streaming: Boolean get() = segmentStartMs >= 0

    /** The microphone started streaming (session ready, unmuted). */
    fun startSegment(nowMs: Long) {
        if (segmentStartMs < 0) segmentStartMs = nowMs
    }

    /** The microphone stopped streaming (mute, reconnect, stop); the open segment is closed. */
    fun pauseSegment(nowMs: Long) {
        if (segmentStartMs >= 0) {
            streamedMs += max(0L, nowMs - segmentStartMs)
            segmentStartMs = -1L
        }
    }

    /** Model audio arrived: 24 kHz mono PCM16, so two bytes are one sample. */
    fun addOutputPcm(bytes: Int) {
        if (bytes > 0) outputBytes += bytes
    }

    /** The audio since the previous sample. */
    fun sample(nowMs: Long): Sample {
        val totalMs = streamedMs + if (segmentStartMs >= 0) max(0L, nowMs - segmentStartMs) else 0L
        val inputMs = max(0L, totalMs - sampledMs)
        sampledMs = totalMs
        val bytesPerSecond = (sampleRate * 2).toLong()
        val outputSeconds = if (bytesPerSecond <= 0L) 0.0 else outputBytes.toDouble() / bytesPerSecond
        outputBytes = 0L
        return Sample(inputSeconds = inputMs / 1000.0, outputSeconds = outputSeconds)
    }
}
