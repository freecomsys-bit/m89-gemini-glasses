package com.parkjunuk.eartranslator.lens

/**
 * One line of recognized text and where it sits in the upright picture. ML Kit's own `Text.Line`
 * is an Android object; this is what the filtering and merging rules work on, so they can be
 * checked on the JVM.
 */
data class LensLine(val text: String, val box: LensBox)

/**
 * One piece of text the overlay will translate and draw: the lines of a block joined, and the box
 * that holds them all.
 */
data class LensBlock(val text: String, val box: LensBox, val lines: Int = 1) {
    val characters: Int get() = text.length
}

/**
 * Turning raw OCR into the few blocks worth putting on screen.
 *
 * A live camera finds a lot of text that is not worth translating: the shutter of a sign's frame, a
 * single kana on a label, a barcode's digits, the same line re-read while the phone moves. Each rule
 * here removes one of those, and every rule is plain arithmetic so a unit test can pin it.
 *
 * The thresholds were chosen for a menu or a sign held at arm's length:
 *  - [MIN_CHARS]: one character is noise (a price digit, part of a logo); two are a sign — 出口,
 *    入口, 円 — so a block needs at least two visible characters after whitespace is collapsed. A
 *    two-character Japanese sign is exactly the kind of thing a traveler needs, which is why 2 is
 *    kept and only 1 is dropped.
 *  - [MIN_HEIGHT_PX]: ML Kit sometimes returns a hair-thin box for a line of vertical text or a
 *    shadow; the screen cannot draw legible text in it.
 *  - [MAX_BLOCKS]: a wall of text would mean dozens of translations per frame. The largest blocks
 *    are kept, because they carry the meaning.
 *  - [mergeNearby]: two blocks in the same column a few pixels apart are one paragraph that ML Kit
 *    split (a menu item and its price, two lines of a heading). Merging them translates a sentence
 *    instead of two fragments.
 */
object LensBlocks {
    const val MIN_CHARS = 2
    const val MIN_HEIGHT_PX = 6f
    const val MAX_BLOCKS = 14

    /** Blocks are merged when they overlap this much horizontally… */
    const val MERGE_OVERLAP = 0.45f

    /** …and the free space between them is no more than this share of their own height. */
    const val MERGE_GAP = 0.7f

    /** Whitespace collapsed and edges trimmed: what the cache keys and the translation use. */
    fun clean(text: String): String = text
        .replace('\u3000', ' ')
        .replace(Regex("[\\t\\r\\n]+"), " ")
        .replace(Regex(" {2,}"), " ")
        .trim()

    /** True when a cleaned string is something a person would want translated. */
    fun isReadable(text: String): Boolean {
        val cleaned = clean(text)
        if (cleaned.length < MIN_CHARS) return false
        // A box that is only punctuation or only digits (a barcode, a page number) is not worth
        // covering with a Korean sentence.
        return cleaned.any { it.isLetter() }
    }

    /** The lines of one block joined into the sentence that gets translated. */
    fun join(lines: List<String>): String = clean(
        lines.map { clean(it) }.filter { it.isNotEmpty() }.joinToString(" "),
    )

    /**
     * The blocks of one recognized frame: each group of [lines] is one block, joined, with the box
     * that holds the whole group. Groups that are too small or too thin are dropped.
     */
    fun fromLines(groups: List<List<LensLine>>): List<LensBlock> {
        val blocks = groups.mapNotNull { lines ->
            val usable = lines.filter { it.box.height >= MIN_HEIGHT_PX }
            if (usable.isEmpty()) return@mapNotNull null
            val text = join(usable.map { it.text })
            if (!isReadable(text)) return@mapNotNull null
            val box = usable.drop(1).fold(usable.first().box.ordered()) { acc, line ->
                acc.union(line.box.ordered())
            }
            LensBlock(text = text, box = box, lines = usable.size)
        }
        return topBlocks(mergeNearby(blocks))
    }

    /**
     * Joins blocks that sit right under one another in the same column. The box of the merged block
     * is their union, and the text is joined with a space — a translated paragraph reads better
     * than two half sentences.
     */
    fun mergeNearby(blocks: List<LensBlock>): List<LensBlock> {
        if (blocks.size < 2) return blocks
        val merged = mutableListOf<LensBlock>()
        val pending = blocks.sortedBy { it.box.ordered().top }.toMutableList()
        while (pending.isNotEmpty()) {
            var current = pending.removeAt(0)
            var changed = true
            while (changed) {
                changed = false
                val currentBox = current.box.ordered()
                val next = pending.firstOrNull { candidate ->
                    val box = candidate.box.ordered()
                    val narrower = minOf(box.width, currentBox.width)
                    if (narrower <= 0f) return@firstOrNull false
                    // Horizontal overlap on its own: two lines stacked in one column do not meet
                    // vertically, and an area intersection would call them strangers.
                    val sharedWidth = minOf(currentBox.right, box.right) - maxOf(currentBox.left, box.left)
                    val overlap = sharedWidth / narrower
                    val gap = when {
                        box.top >= currentBox.bottom -> box.top - currentBox.bottom
                        box.bottom <= currentBox.top -> currentBox.top - box.bottom
                        else -> 0f
                    }
                    overlap >= MERGE_OVERLAP &&
                        gap <= MERGE_GAP * maxOf(box.height, currentBox.height)
                }
                if (next != null) {
                    pending.remove(next)
                    current = LensBlock(
                        text = join(listOf(current.text, next.text)),
                        box = currentBox.union(next.box.ordered()),
                        lines = current.lines + next.lines,
                    )
                    changed = true
                }
            }
            merged += current
        }
        return merged
    }

    /** The [MAX_BLOCKS] largest blocks, back in reading order (top to bottom, left to right). */
    fun topBlocks(blocks: List<LensBlock>, max: Int = MAX_BLOCKS): List<LensBlock> {
        if (blocks.size <= max) return readingOrder(blocks)
        return readingOrder(blocks.sortedByDescending { it.box.area * it.text.length }.take(max))
    }

    /** Top to bottom, then left to right: the order a person reads a sign in. */
    fun readingOrder(blocks: List<LensBlock>): List<LensBlock> = blocks.sortedWith(
        compareBy({ it.box.ordered().top }, { it.box.ordered().left }),
    )

    /**
     * 🌐 언어 감지: two recognizers ran on the same frame. The one that found more text wins — the
     * Japanese model also picks up Latin letters, and the Latin model occasionally recognizes a few
     * isolated kanji, so comparing the readable characters (then the number of blocks) is the
     * honest way to say which script the picture is written in.
     */
    fun chooseBest(japanese: List<LensBlock>, latin: List<LensBlock>): List<LensBlock> {
        val jaChars = japanese.sumOf { it.characters }
        val latinChars = latin.sumOf { it.characters }
        return when {
            jaChars > latinChars -> japanese
            latinChars > jaChars -> latin
            japanese.size > latin.size -> japanese
            latin.size > japanese.size -> latin
            else -> if (japanese.isNotEmpty()) japanese else latin
        }
    }
}
