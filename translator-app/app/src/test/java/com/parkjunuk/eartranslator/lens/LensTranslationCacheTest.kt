package com.parkjunuk.eartranslator.lens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The lens translates the same menu two or three times a second; the cache is what keeps that from
 * costing an on-device translation per frame.
 */
class LensTranslationCacheTest {

    @Test
    fun theKeyIgnoresCaseAndSpacingButNotTheSourceLanguage() {
        val first = LensTranslationCache.key("mlkit", "ja", "  出口  は こちら ")
        val second = LensTranslationCache.key("mlkit", "ja", "出口 は こちら")
        assertEquals(first, second)
        // The same characters in another source language are a different translation.
        assertEquals(false, first == LensTranslationCache.key("mlkit", "en", " 出口 は こちら "))
        // And the target is always Korean.
        assertEquals(true, first.startsWith("mlkit>ja>ko>"))
    }

    @Test
    fun aTranslationIsServedFromMemory() {
        val cache = LensTranslationCache()
        cache.put("mlkit", "ja", "出口", "출구")
        assertEquals("출구", cache.get("mlkit", "ja", "出口"))
        // Whitespace and case do not matter, exactly as with the key.
        assertEquals("출구", cache.get("mlkit", "ja", " 出口 "))
        assertNull(cache.get("mlkit", "en", "出口"))
    }

    @Test
    fun anEmptyTranslationIsNotStored() {
        val cache = LensTranslationCache()
        cache.put("mlkit", "ja", "出口", "   ")
        assertEquals(0, cache.size())
        assertNull(cache.get("mlkit", "ja", "出口"))
    }

    @Test
    fun theLeastRecentlyUsedEntryIsThrownAwayWhenTheCacheIsFull() {
        val cache = LensTranslationCache(maxEntries = 3)
        cache.put("mlkit", "ja", "一", "하나")
        cache.put("mlkit", "ja", "二", "둘")
        cache.put("mlkit", "ja", "三", "셋")
        // Touch 一 so it is no longer the oldest; 二 becomes the one to go.
        assertEquals("하나", cache.get("mlkit", "ja", "一"))
        cache.put("mlkit", "ja", "四", "넷")
        assertEquals(3, cache.size())
        assertEquals("하나", cache.get("mlkit", "ja", "一"))
        assertEquals("셋", cache.get("mlkit", "ja", "三"))
        assertEquals("넷", cache.get("mlkit", "ja", "四"))
        assertNull(cache.get("mlkit", "ja", "二"))
    }

    @Test
    fun theSameWordsFromAnotherEngineAreAnotherEntry() {
        val cache = LensTranslationCache()
        cache.put("mlkit", "ja", "出口", "출구")
        cache.put("gemini", "ja", "出口", "나가는 곳")
        assertEquals("출구", cache.get("mlkit", "ja", "出口"))
        assertEquals("나가는 곳", cache.get("gemini", "ja", "出口"))
        assertNull(cache.get("google", "ja", "出口"))
    }

    @Test
    fun clearingItForgetsEverything() {
        val cache = LensTranslationCache()
        cache.put("mlkit", "ja", "出口", "출구")
        cache.clear()
        assertEquals(0, cache.size())
        assertNull(cache.get("mlkit", "ja", "出口"))
    }
}
