package com.parkjunuk.eartranslator.lens

import kotlin.math.max
import kotlin.math.min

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

    /**
     * A column of vertical Japanese (tategaki) rather than a line of horizontal text: tall, narrow,
     * and more than one character. The label on a snack bag is exactly this shape, and it must be
     * read top to bottom and right to left, not like a row of Latin words.
     */
    val isVertical: Boolean
        get() = box.height >= box.width * LensBlocks.VERTICAL_RATIO &&
            text.count { !it.isWhitespace() } >= 2
}

/**
 * Turning raw OCR into the few blocks worth putting on screen.
 *
 * 1.0.19 reworks the grouping on the user's snapshot of a ベビースターラーメン bag: words were cut in
 * the middle and stacked into one box, and a frame with vertical Japanese read left to right. The
 * rules below keep ML Kit's own lines, merge only lines that belong to one paragraph (same column,
 * same type size, close together), join Japanese without inserting spaces, and order the result the
 * way the sign is read — rows left to right, or columns right to left when the text is vertical.
 *
 *  - [MIN_CHARS]: one character is noise (a price digit, part of a logo); two are a sign — 出口,
 *    入口, 円 — so a block needs at least two characters after whitespace is collapsed.
 *  - [MIN_HEIGHT_PX]: a hair-thin box cannot hold legible Korean.
 *  - [MAX_BLOCKS]: the largest blocks are kept; they carry the meaning.
 *  - [MERGE_OVERLAP] / [MERGE_GAP]: two lines in one column a few pixels apart are one paragraph.
 *  - [MAX_HEIGHT_RATIO]: a heading and a small caption are not one paragraph, however close.
 *  - [MAX_MERGE_CHARS]: a merged block longer than this is two labels, not one sentence.
 */
object LensBlocks {
    const val MIN_CHARS = 2
    const val MIN_HEIGHT_PX = 6f
    const val MAX_BLOCKS = 14

    /** Blocks are merged when they overlap this much horizontally (or vertically, if upright)… */
    const val MERGE_OVERLAP = 0.45f

    /** …and the free space between them is no more than this share of their own height. */
    const val MERGE_GAP = 0.7f

    /** Type sizes this different are two labels, not one paragraph. */
    const val MAX_HEIGHT_RATIO = 2.2f

    /** One translation should stay one sentence. */
    const val MAX_MERGE_CHARS = 80

    /** Taller than wide by this much starts to look like a vertical column. */
    const val VERTICAL_RATIO = 1.6f

    /** Whitespace collapsed and edges trimmed: what the cache keys and the translation use. */
    fun clean(text: String): String = text
        .replace('\u3000', ' ')
        .replace(Regex("[\\t\\r\\n]+"), " ")
        .replace(Regex(" {2,}"), " ")
        .trim()

    /**
     * True when a cleaned string is something a person would want translated. A box that is only
     * digits or symbols (a barcode, a page number, a column of an ingredient table) is not worth
     * covering with a Korean sentence.
     */
    fun isReadable(text: String): Boolean {
        val cleaned = clean(text)
        if (cleaned.length < MIN_CHARS) return false
        if (cleaned.none { it.isLetter() }) return false
        return !isMostlyNumbers(cleaned)
    }

    /**
     * Digits and separators past half of the visible characters, with fewer than two letters: a
     * barcode or a column of numbers. A menu line ("ラーメン 850円") has letters and stays.
     */
    fun isMostlyNumbers(text: String): Boolean {
        val visible = clean(text).filterNot { it.isWhitespace() }
        if (visible.isEmpty()) return true
        val letters = visible.count { it.isLetter() }
        if (letters >= 2) return false
        val numeric = visible.count { it.isDigit() || it in "-.,:/%×*+()~" }
        return numeric.toFloat() / visible.length > 0.5f
    }

    /**
     * The lines of one block joined into the sentence that gets translated. Japanese and Chinese
     * are written without spaces between characters, so joining two CJK lines adds none —
     * `ベビース` + `ター` is one word, and the space 1.0.18 put between them is what made ML Kit
     * translate two fragments instead of the label.
     */
    fun join(lines: List<String>): String {
        val parts = lines.map { clean(it) }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return ""
        val out = StringBuilder(parts.first())
        for (index in 1 until parts.size) {
            val previous = out.lastOrNull()
            val next = parts[index].firstOrNull()
            if (previous != null && next != null && !(isCjk(previous) && isCjk(next))) out.append(' ')
            out.append(parts[index])
        }
        return clean(out.toString())
    }

    private fun isCjk(c: Char): Boolean =
        c in '\u3040'..'\u30FF' || // kana
            c in '\u3400'..'\u4DBF' || // CJK extension A
            c in '\u4E00'..'\u9FFF' || // CJK
            c in '\uF900'..'\uFAFF' || // compatibility ideographs
            c in '\uFF66'..'\uFF9F' // half-width katakana

    /** The blocks of one recognized frame: each group of [lines] is one block, joined. */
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
     * Joins blocks that are one paragraph: stacked in the same column, of the same type size, close
     * enough, and not already long. Vertical columns join top to bottom exactly like horizontal
     * lines do; a vertical column and a horizontal line are never joined — that is the mixture that
     * produced "STAR / JAPANE" as one box.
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
                val next = pending.firstOrNull { candidate -> canMerge(current, candidate) }
                if (next != null) {
                    pending.remove(next)
                    current = LensBlock(
                        text = join(listOf(current.text, next.text)),
                        box = current.box.ordered().union(next.box.ordered()),
                        lines = current.lines + next.lines,
                    )
                    changed = true
                }
            }
            merged += current
        }
        return merged
    }

    private fun canMerge(current: LensBlock, candidate: LensBlock): Boolean {
        if (current.text.length + candidate.text.length > MAX_MERGE_CHARS) return false
        if (current.isVertical != candidate.isVertical) return false
        val a = current.box.ordered()
        val b = candidate.box.ordered()
        if (!sameTypeSize(a, b, current.isVertical)) return false
        val narrower = minOf(b.width, a.width)
        if (narrower <= 0f) return false
        // Stacked (not side by side): lines of a paragraph share their column, so their horizontal
        // span overlaps; vertical columns share their row the same way with height.
        val shared = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val overlap = if (shared <= 0f) 0f else shared / narrower
        val gap = when {
            b.top >= a.bottom -> b.top - a.bottom
            b.bottom <= a.top -> a.top - b.bottom
            else -> 0f
        }
        // A horizontal paragraph's gap is measured against its line height; a vertical column's
        // against its character width, or two far-apart columns would be joined into one block.
        val unit = if (current.isVertical) minOf(a.width, b.width) else maxOf(a.height, b.height)
        return overlap >= MERGE_OVERLAP && gap <= MERGE_GAP * unit
    }

    private fun sameTypeSize(a: LensBox, b: LensBox, vertical: Boolean): Boolean {
        val first = if (vertical) a.width else a.height
        val second = if (vertical) b.width else b.height
        if (first <= 0f || second <= 0f) return false
        return max(first, second) / min(first, second) <= MAX_HEIGHT_RATIO
    }

    /** The [MAX_BLOCKS] largest blocks, back in reading order. */
    fun topBlocks(blocks: List<LensBlock>, max: Int = MAX_BLOCKS): List<LensBlock> {
        if (blocks.size <= max) return readingOrder(blocks)
        return readingOrder(blocks.sortedByDescending { it.box.area * it.text.length }.take(max))
    }

    /**
     * The order a person reads the picture in.
     *
     * Horizontal text is read in rows: top to bottom, left to right, with blocks that share a row
     * band kept together. When most blocks are vertical columns (a Japanese label), the same rule
     * turns a quarter: columns right to left, each column top to bottom.
     */
    fun readingOrder(blocks: List<LensBlock>): List<LensBlock> {
        if (blocks.size < 2) return blocks
        val vertical = blocks.count { it.isVertical }
        return if (vertical * 10 >= blocks.size * 6) columnOrder(blocks) else rowOrder(blocks)
    }

    private fun rowOrder(blocks: List<LensBlock>): List<LensBlock> {
        val sorted = blocks.sortedWith(compareBy({ it.box.ordered().top }, { it.box.ordered().left }))
        val rows = mutableListOf<MutableList<LensBlock>>()
        for (block in sorted) {
            val row = rows.lastOrNull()
            val anchor = row?.firstOrNull()
            if (row != null && anchor != null && sharesBand(block.box, anchor.box, vertical = false)) {
                row.add(block)
            } else {
                rows.add(mutableListOf(block))
            }
        }
        return rows.flatMap { row -> row.sortedBy { it.box.ordered().left } }
    }

    private fun columnOrder(blocks: List<LensBlock>): List<LensBlock> {
        val sorted = blocks.sortedWith(
            compareByDescending<LensBlock> { it.box.ordered().right }.thenBy { it.box.ordered().top },
        )
        val columns = mutableListOf<MutableList<LensBlock>>()
        for (block in sorted) {
            val column = columns.lastOrNull()
            val anchor = column?.firstOrNull()
            if (column != null && anchor != null && sharesBand(block.box, anchor.box, vertical = true)) {
                column.add(block)
            } else {
                columns.add(mutableListOf(block))
            }
        }
        return columns.flatMap { column -> column.sortedBy { it.box.ordered().top } }
    }

    /** Two boxes on one row (or one column) when they overlap along the cross axis by half a line. */
    private fun sharesBand(a: LensBox, b: LensBox, vertical: Boolean): Boolean {
        val boxA = a.ordered()
        val boxB = b.ordered()
        return if (vertical) {
            val shared = minOf(boxA.right, boxB.right) - maxOf(boxA.left, boxB.left)
            shared >= 0.5f * minOf(boxA.width, boxB.width)
        } else {
            val shared = minOf(boxA.bottom, boxB.bottom) - maxOf(boxA.top, boxB.top)
            shared >= 0.5f * minOf(boxA.height, boxB.height)
        }
    }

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
