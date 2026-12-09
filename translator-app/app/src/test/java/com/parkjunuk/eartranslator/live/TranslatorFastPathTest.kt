package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.PartnerLanguage
import com.parkjunuk.eartranslator.prefs.SituationPreset
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The speed of "내 말 통역하기": which model is asked first (a retired name spends a dead round trip
 * before the real model is reached) and the settings that keep a one-sentence answer quick.
 *
 * 1.0.7 moved the chain to the Gemini 3 generation: `gemini-2.5-flash` was withdrawn on 2026-12-01
 * and answers 404, so the fast path starts at `gemini-3.5-flash-lite`, and the thinking pause is
 * asked for with `thinkingLevel` (MINIMAL) rather than the retired `thinkingBudget: 0`.
 */
class TranslatorFastPathTest {

    @Test
    fun theFastestModelIsTriedFirst() {
        val chain = Translator.geminiModelChain()
        assertEquals("gemini-3.5-flash-lite", chain.first())
        assertEquals("gemini-3.8-flash", chain[1])
    }

    @Test
    fun theChainOnlyHoldsModelsGoogleStillServes() {
        assertEquals(
            listOf(
                "gemini-3.5-flash-lite",
                "gemini-3.8-flash",
                "gemini-3.6-flash",
                "gemini-3-flash-preview",
                "gemini-2.5-flash-lite",
            ),
            Translator.geminiModelChain(),
        )
        // The name that returned 404 on every translation in 1.0.6 must not be asked at all.
        assertFalse(Translator.geminiModelChain().contains("gemini-2.5-flash"))
    }

    @Test
    fun theModelIsToldNotToThinkBeforeAnswering() {
        val thinking = Translator.generationConfig().getJSONObject("thinkingConfig")
        assertEquals("MINIMAL", thinking.getString("thinkingLevel"))
        assertFalse(thinking.has("thinkingBudget"))
    }

    @Test
    fun a25FallbackStillGetsTheRetiredBudgetForm() {
        // A 2.5 model refuses thinkingLevel; it is the last resort and keeps its old form.
        val thinking = Translator.generationConfig("gemini-2.5-flash-lite")
            .getJSONObject("thinkingConfig")
        assertEquals(0, thinking.getInt("thinkingBudget"))
        assertFalse(thinking.has("thinkingLevel"))
    }

    @Test
    fun aRejectedBodyIsRetriedOnceWithoutTheThinkingBlock() {
        val config = Translator.generationConfig()
        assertTrue(Translator.retriesWithoutThinking(400, config))
        assertFalse(Translator.retriesWithoutThinking(400, Translator.plainGenerationConfig()))
        assertFalse(Translator.retriesWithoutThinking(404, config))
        assertFalse(Translator.retriesWithoutThinking(429, config))
    }

    @Test
    fun theRetryKeepsTheRestOfTheFastSettings() {
        val plain = Translator.plainGenerationConfig()
        assertFalse(plain.has("thinkingConfig"))
        assertEquals(600, plain.getInt("maxOutputTokens"))
    }

    @Test
    fun theAnswerIsSmallEnoughToComeBackQuickly() {
        val config = Translator.generationConfig()
        assertEquals(600, config.getInt("maxOutputTokens"))
        // Deprecated sampling parameter: ignored on Gemini 3 today, an error in later generations.
        assertFalse(config.has("temperature"))
    }

    @Test
    fun theAudioGoesInTheSameRequestAsThePrompt() {
        val body = Translator.buildGeminiBody("번역해라", byteArrayOf(1, 2, 3))
        val parts = body.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertEquals("번역해라", parts.getJSONObject(0).getString("text"))
        assertEquals(
            "audio/wav",
            parts.getJSONObject(1).getJSONObject("inlineData").getString("mimeType"),
        )
        assertEquals(600, body.getJSONObject("generationConfig").getInt("maxOutputTokens"))
        // A typed retry carries no audio at all.
        val typed = Translator.buildGeminiBody("번역해라", null)
        assertEquals(1, typed.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").length())
        assertEquals(
            "MINIMAL",
            typed.getJSONObject("generationConfig")
                .getJSONObject("thinkingConfig")
                .getString("thinkingLevel"),
        )
    }

    // ── 1.0.12: "내 말 통역하기" takes the situation too ─────────────────────

    @Test
    fun theOneShotTranslationCarriesTheChosenSituation() {
        val restaurant = Translator.prompt(PartnerLanguage.JAPANESE, SituationPreset.RESTAURANT)
        assertTrue(restaurant.contains(SituationPreset.RESTAURANT.koHint))
        // The JSON contract the answer has to keep is unchanged.
        assertTrue(restaurant.contains("{\"transcript\""))
        assertTrue(restaurant.contains("Japanese"))
    }

    @Test
    fun theGeneralSituationLeavesTheOneShotPromptAsItWas() {
        val plain = Translator.prompt(PartnerLanguage.ENGLISH)
        assertEquals(plain, Translator.prompt(PartnerLanguage.ENGLISH, SituationPreset.GENERAL))
        assertFalse(plain.contains("상황:"))
    }

    @Test
    fun theTypedFallbackAlsoCarriesTheSituation() {
        val prompt = Translator.textPrompt("계산해 주세요", PartnerLanguage.ENGLISH, SituationPreset.SHOPPING)
        assertTrue(prompt.contains(SituationPreset.SHOPPING.koHint))
        assertTrue(prompt.contains("계산해 주세요"))
        assertTrue(prompt.contains("번역문만 출력한다"))
        // Without a situation it is exactly the 1.0.11 request.
        assertEquals(
            "다음 한국어를 English로 자연스럽고 공손한 구어체로 번역해라. 번역문만 출력한다:\n계산해 주세요",
            Translator.textPrompt("계산해 주세요", PartnerLanguage.ENGLISH),
        )
    }

    @Test
    fun theOneShotCanAlsoTranslateIntoAnyOfTheTwoWayLanguages() {
        // 1.0.21: the repair after a 👥 direction violation names its own target, including Korean,
        // which PartnerLanguage cannot say.
        val prompt = Translator.textPromptTo("감사합니다", "Japanese")
        assertTrue(prompt.contains("Japanese"))
        assertTrue(prompt.contains("감사합니다"))
        assertTrue(prompt.contains("번역문만 출력한다"))
        val intoKorean = Translator.textPromptTo("ありがとうございます", "Korean")
        assertTrue(intoKorean.contains("Korean"))
        assertTrue(intoKorean.contains("ありがとうございます"))
        // The situation hint is still carried, so a repair uses the words of the place.
        assertTrue(
            Translator.textPromptTo("감사합니다", "Japanese", SituationPreset.RESTAURANT)
                .contains(SituationPreset.RESTAURANT.koHint),
        )
    }
}
