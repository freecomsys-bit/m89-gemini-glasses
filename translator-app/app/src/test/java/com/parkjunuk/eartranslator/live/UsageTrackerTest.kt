package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AiEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.9: the numbers the 💳 예상 잔액 · 사용량 card shows.
 *
 * The card is only useful if the arithmetic behind it is predictable, so every price, fallback,
 * formatter and the session meter are pinned here on the JVM.
 */
class UsageTrackerTest {

    // ── token prices ─────────────────────────────────────────────────────────

    @Test
    fun geminiLiveTokensArePricedByModality() {
        // 1M audio input at $0.75, 1M audio output at $3.00, 1M text input at $0.50.
        val usage = UsageTracker.TokenUsage(
            inputAudioTokens = 1_000_000,
            inputTextTokens = 1_000_000,
            outputAudioTokens = 1_000_000,
            outputTextTokens = 1_000_000,
        )
        // 0.75 + 0.50 + 3.00 + 2.00
        assertEquals(6.25, UsageTracker.geminiLiveCostUsd(usage), 1e-9)
    }

    @Test
    fun anEmptyUsageCostsNothing() {
        assertEquals(0.0, UsageTracker.geminiLiveCostUsd(UsageTracker.TokenUsage.EMPTY), 0.0)
        assertEquals(0.0, UsageTracker.openAiRealtimeCostUsd(UsageTracker.TokenUsage.EMPTY), 0.0)
    }

    @Test
    fun openAiRealtimeTokensArePricedByKind() {
        // 32 audio in, 4 text in, 0.40 cached, 64 audio out, 24 text out per 1M.
        val usage = UsageTracker.TokenUsage(
            inputAudioTokens = 1_000_000,
            inputTextTokens = 1_000_000,
            cachedInputTokens = 1_000_000,
            outputAudioTokens = 1_000_000,
            outputTextTokens = 1_000_000,
        )
        assertEquals(124.40, UsageTracker.openAiRealtimeCostUsd(usage), 1e-9)
    }

    @Test
    fun aRealisticGeminiTurnCostsAFractionOfACent() {
        // A 5 s utterance: ~160 audio tokens in, ~400 audio tokens spoken back.
        val usage = UsageTracker.TokenUsage(
            inputAudioTokens = 160,
            outputAudioTokens = 400,
        )
        val usd = UsageTracker.geminiLiveCostUsd(usage)
        assertEquals(0.00132, usd, 1e-9)
    }

    @Test
    fun tokenUsageAddsUpKind() {
        val first = UsageTracker.TokenUsage(inputAudioTokens = 100, outputAudioTokens = 20)
        val second = UsageTracker.TokenUsage(inputAudioTokens = 50, outputTextTokens = 5)
        val sum = first + second
        assertEquals(150, sum.inputAudioTokens)
        assertEquals(20, sum.outputAudioTokens)
        assertEquals(5, sum.outputTextTokens)
        assertFalse(sum.isEmpty)
        assertTrue(UsageTracker.TokenUsage.EMPTY.isEmpty)
    }

    // ── per-second live estimate (no token metadata) ─────────────────────────

    @Test
    fun geminiLiveMinuteIsAboutAMillPerMinute() {
        // 60 s listening, 21 s (35 %) of model speech when no audio was measured.
        val usd = UsageTracker.liveSecondsCostUsd(AiEngine.GEMINI, inputSeconds = 60.0, outputSeconds = 0.0)
        assertEquals(0.0014 + 0.0058 * 0.35, usd, 1e-9)
    }

    @Test
    fun measuredSpeechReplacesTheRatio() {
        val usd = UsageTracker.liveSecondsCostUsd(AiEngine.GEMINI, inputSeconds = 60.0, outputSeconds = 30.0)
        assertEquals(0.0014 + 0.0058 * 0.5, usd, 1e-9)
    }

    @Test
    fun openAiRealtimeUsesItsOwnPerMinuteRates() {
        val usd = UsageTracker.liveSecondsCostUsd(AiEngine.OPENAI, inputSeconds = 60.0, outputSeconds = 30.0)
        // $0.06 in + 30 s of $0.24/min out
        assertEquals(0.06 + 0.12, usd, 1e-9)
    }

    @Test
    fun aNegativeOrEmptySessionCostsNothing() {
        assertEquals(0.0, UsageTracker.liveSecondsCostUsd(AiEngine.GEMINI, -5.0, -5.0), 1e-9)
        assertEquals(0.0, UsageTracker.liveSecondsCostUsd(AiEngine.OPENAI, 0.0, 0.0), 1e-9)
    }

    @Test
    fun aTenMinuteOpenAiConversationIsPricedLikeTheProviderSays() {
        // 10 min listening, 5 min spoken: $0.60 + $1.20
        val usd = UsageTracker.liveSecondsCostUsd(AiEngine.OPENAI, 600.0, 300.0)
        assertEquals(1.80, usd, 1e-9)
    }

    // ── one-shot calls ───────────────────────────────────────────────────────

    @Test
    fun aTranslationWithoutMetadataUsesThePerCallFallback() {
        assertEquals(UsageTracker.GEMINI_TRANSLATE_FALLBACK_USD, UsageTracker.geminiTranslateCostUsd("gemini-3.5-flash-lite", null), 0.0)
        assertEquals(UsageTracker.OPENAI_TRANSLATE_FALLBACK_USD, UsageTracker.openAiTranslateCostUsd("gpt-4o-mini", null), 0.0)
    }

    @Test
    fun aLiteModelIsCheaperThanFlash() {
        val usage = UsageTracker.TokenUsage(inputTextTokens = 1_000_000, outputTextTokens = 1_000_000)
        val lite = UsageTracker.geminiTranslateCostUsd("gemini-3.5-flash-lite", usage)
        val flash = UsageTracker.geminiTranslateCostUsd("gemini-3.8-flash", usage)
        assertEquals(0.10 + 0.40, lite, 1e-9)
        assertEquals(0.30 + 2.50, flash, 1e-9)
        assertTrue(lite < flash)
    }

    @Test
    fun aProModelIsPricedAtTheProRate() {
        val usage = UsageTracker.TokenUsage(inputTextTokens = 1_000_000)
        assertEquals(1.25, UsageTracker.geminiVisionCostUsd("gemini-3.8-pro", usage), 1e-9)
    }

    @Test
    fun openAiMiniAndFullArePricedApart() {
        val usage = UsageTracker.TokenUsage(inputTextTokens = 1_000_000, outputTextTokens = 1_000_000)
        assertEquals(0.15 + 0.60, UsageTracker.openAiVisionCostUsd("gpt-4o-mini", usage), 1e-9)
        assertEquals(2.50 + 10.0, UsageTracker.openAiVisionCostUsd("gpt-4o", usage), 1e-9)
    }

    @Test
    fun aPhotoWithoutMetadataUsesTheVisionFallback() {
        assertEquals(UsageTracker.GEMINI_VISION_FALLBACK_USD, UsageTracker.geminiVisionCostUsd("gemini-3.8-flash", null), 0.0)
        assertEquals(UsageTracker.OPENAI_VISION_FALLBACK_USD, UsageTracker.openAiVisionCostUsd("gpt-4o-mini", null), 0.0)
    }

    // ── what the card prints ─────────────────────────────────────────────────

    @Test
    fun dollarsShowTwoDecimalsOrFourForSmallAmounts() {
        assertEquals("$0.14", UsageTracker.formatUsd(0.14))
        assertEquals("$4.86", UsageTracker.formatUsd(4.86))
        assertEquals("$10.00", UsageTracker.formatUsd(10.0))
        assertEquals("$0.0013", UsageTracker.formatUsd(0.00132))
        assertEquals("$0.0000", UsageTracker.formatUsd(0.0))
        assertEquals("$0.0000", UsageTracker.formatUsd(-1.0))
    }

    @Test
    fun wonIsBesideTheDollarAt1400PerDollar() {
        assertEquals("약 196원", UsageTracker.formatKrw(0.14))
        assertEquals("약 1,400원", UsageTracker.formatKrw(1.0))
        assertEquals("약 14,000원", UsageTracker.formatKrw(10.0))
        assertEquals("1원 미만", UsageTracker.formatKrw(0.0002))
        assertEquals("$0.14 (약 196원)", UsageTracker.formatUsdWithKrw(0.14))
    }

    @Test
    fun remainingIsTheChargeMinusTheEstimate() {
        assertEquals(4.86, UsageTracker.remainingUsd(5.0, 0.14)!!, 1e-9)
        assertNull(UsageTracker.remainingUsd(null, 0.14))
        assertFalse(UsageTracker.overCharge(5.0, 0.14))
        assertTrue(UsageTracker.overCharge(0.10, 0.14))
        assertFalse(UsageTracker.overCharge(null, 99.0))
        // A tiny float tail must not read as an overrun.
        assertFalse(UsageTracker.overCharge(0.14, 0.14 + 1e-9))
    }

    @Test
    fun theChargeFieldReadsWhatHesTyped() {
        assertEquals(10.0, UsageTracker.parseCharge("10")!!, 0.0)
        assertEquals(5.5, UsageTracker.parseCharge("$5.50")!!, 0.0)
        assertEquals(7.5, UsageTracker.parseCharge(" 7.5 ")!!, 0.0)
        assertEquals(1.5, UsageTracker.parseCharge("1,5")!!, 0.0)
        assertEquals(20.0, UsageTracker.parseCharge("20.")!!, 0.0)
        assertNull(UsageTracker.parseCharge(""))
        assertNull(UsageTracker.parseCharge("   "))
        assertNull(UsageTracker.parseCharge("ten"))
        assertNull(UsageTracker.parseCharge("-3"))
    }

    // ── the session meter ────────────────────────────────────────────────────

    @Test
    fun theMeterCountsListeningAcrossPausesOnly() {
        val meter = LiveUsageMeter()
        meter.startSegment(1_000)
        // 10 s of listening, then a mute.
        meter.pauseSegment(11_000)
        val first = meter.sample(11_000)
        assertEquals(10.0, first.inputSeconds, 1e-9)

        // Muted time is not billed: 30 s later nothing more has accrued.
        assertEquals(0.0, meter.sample(41_000).inputSeconds, 1e-9)

        // Unmuted: the next 5 s are counted from where the new segment started.
        meter.startSegment(41_000)
        assertEquals(5.0, meter.sample(46_000).inputSeconds, 1e-9)
    }

    @Test
    fun samplesDoNotOverlap() {
        val meter = LiveUsageMeter()
        meter.startSegment(0)
        assertEquals(3.0, meter.sample(3_000).inputSeconds, 1e-9)
        assertEquals(2.0, meter.sample(5_000).inputSeconds, 1e-9)
        assertEquals(0.0, meter.sample(5_000).inputSeconds, 1e-9)
    }

    @Test
    fun modelAudioIsMeasuredAt24kMonoPcm16() {
        val meter = LiveUsageMeter()
        // 48,000 bytes = one second of 24 kHz mono PCM16.
        meter.addOutputPcm(48_000)
        meter.addOutputPcm(24_000)
        val sample = meter.sample(0)
        assertEquals(1.5, sample.outputSeconds, 1e-9)
        assertEquals(0.0, meter.sample(0).outputSeconds, 1e-9)
    }

    @Test
    fun aSessionThatOnlyListenedStillHasSomeSpeechInItsEstimate() {
        val meter = LiveUsageMeter()
        meter.startSegment(0)
        val sample = meter.sample(60_000)
        assertEquals(60.0, sample.inputSeconds, 1e-9)
        assertEquals(0.0, sample.outputSeconds, 1e-9)
        // The estimate assumes the interpreter spoke for a third of the minute.
        val usd = UsageTracker.liveSecondsCostUsd(AiEngine.GEMINI, sample.inputSeconds, sample.outputSeconds)
        assertEquals(0.0014 + 0.0058 * 0.35, usd, 1e-9)
    }

    @Test
    fun aStoppedMeterKeepsWhatItAlreadyCounted() {
        val meter = LiveUsageMeter()
        meter.startSegment(0)
        meter.pauseSegment(2_000)
        assertFalse(meter.streaming)
        // The segment closed at 2 s even though the clock kept going.
        assertEquals(2.0, meter.sample(60_000).inputSeconds, 1e-9)
    }
}
