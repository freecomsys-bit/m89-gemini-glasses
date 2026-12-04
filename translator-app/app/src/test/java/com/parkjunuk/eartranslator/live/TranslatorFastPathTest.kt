package com.parkjunuk.eartranslator.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The speed of "내 말 통역하기": what 1.0.3 removed (a model name that only ever returned 404, so
 * every translation waited for a dead round trip) and what it added (no thinking pause). The
 * request itself needs a network, so these read the settings the request is built from.
 */
class TranslatorFastPathTest {

    @Test
    fun theFastestModelIsTriedFirst() {
        val chain = Translator.geminiModelChain()
        assertEquals("gemini-2.5-flash-lite", chain.first())
        assertEquals("gemini-2.5-flash", chain[1])
    }

    @Test
    fun noImaginaryModelIsAskedFor() {
        val chain = Translator.geminiModelChain()
        assertTrue(chain.none { it.contains("3.8") })
        assertTrue(chain.none { it.contains("4-live") })
        assertEquals(2, chain.size)
    }

    @Test
    fun theModelIsToldNotToThinkBeforeAnswering() {
        val config = Translator.generationConfig()
        val thinking = JSONObject(config.toString()).getJSONObject("thinkingConfig")
        assertEquals(0, thinking.getInt("thinkingBudget"))
    }

    @Test
    fun theAnswerIsSmallEnoughToComeBackQuickly() {
        val config = Translator.generationConfig()
        assertEquals(600, config.getInt("maxOutputTokens"))
        assertEquals(0.2, config.getDouble("temperature"), 0.0001)
    }
}
