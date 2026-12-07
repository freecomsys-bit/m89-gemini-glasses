package com.parkjunuk.eartranslator.lens

/**
 * The translations already made, so a sign that stays in frame for a minute is translated once.
 *
 * The lens analyzes two to four frames a second; a menu on a wall does not change between them, and
 * an on-device translation costs tens of milliseconds per block. The cache turns the second and
 * later frames into a dictionary lookup. A key is the source language, the target (always Korean),
 * and the cleaned text — the same words in a different place or with a different line break are the
 * same translation.
 *
 * Deliberately small and bounded ([maxEntries], least recently used thrown away first): a lens
 * pointed at a street would otherwise grow a dictionary of every sign in Fukuoka in one walking
 * afternoon.
 */
class LensTranslationCache(private val maxEntries: Int = DEFAULT_ENTRIES) {

    companion object {
        const val DEFAULT_ENTRIES = 240
        const val TARGET = "ko"

        /** The key for one block: `ja>ko>text`, case-folded and whitespace-collapsed. */
        fun key(sourceTag: String, text: String): String =
            "${sourceTag.lowercase()}>$TARGET>${LensBlocks.clean(text).lowercase()}"
    }

    private val entries = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(sourceTag: String, text: String): String? = entries[key(sourceTag, text)]

    @Synchronized
    fun put(sourceTag: String, text: String, translation: String) {
        val cleaned = LensBlocks.clean(translation)
        if (cleaned.isEmpty()) return
        entries[key(sourceTag, text)] = cleaned
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() = entries.clear()
}
