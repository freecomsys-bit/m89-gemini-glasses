package com.parkjunuk.eartranslator.lens

/**
 * The translations already made, so a sign that stays in frame for a minute is translated once.
 *
 * 1.0.19 keys an entry by the engine as well as the language and the words: the same Japanese line
 * gives a different Korean sentence from ML Kit and from Gemini, and switching engines must not
 * hand back the other one's answer. The lens analyzes up to three frames a second; a menu on a wall
 * does not change between them, so frames after the first are a dictionary lookup.
 *
 * Deliberately small and bounded ([maxEntries], least recently used thrown away first): a lens
 * pointed at a street would otherwise grow a dictionary of every sign in Fukuoka in one afternoon.
 */
class LensTranslationCache(private val maxEntries: Int = DEFAULT_ENTRIES) {

    companion object {
        const val DEFAULT_ENTRIES = 240
        const val TARGET = "ko"
        const val MLKIT = "mlkit"
        const val GEMINI = "gemini"
        const val GOOGLE = "google"

        /** The key for one block: `engine>ja>ko>text`, case-folded and whitespace-collapsed. */
        fun key(engine: String, sourceTag: String, text: String): String =
            "${engine.lowercase()}>${sourceTag.lowercase()}>$TARGET>${LensBlocks.clean(text).lowercase()}"
    }

    private val entries = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(engine: String, sourceTag: String, text: String): String? = entries[key(engine, sourceTag, text)]

    @Synchronized
    fun put(engine: String, sourceTag: String, text: String, translation: String) {
        val cleaned = LensBlocks.clean(translation)
        if (cleaned.isEmpty()) return
        entries[key(engine, sourceTag, text)] = cleaned
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() = entries.clear()
}
