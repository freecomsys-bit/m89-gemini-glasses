package com.parkjunuk.eartranslator.lens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What reaches the screen: the rules that drop noise, join a paragraph and pick the right script
 * for 🌐 언어 감지. The thresholds are the ones the lens runs with — a sign held at arm's length.
 */
class LensBlocksTest {

    private fun line(text: String, top: Float, left: Float = 0f, bottom: Float = top + 30f, right: Float = 300f) =
        LensLine(text, LensBox(left, top, right, bottom))

    @Test
    fun whitespaceIsCollapsedBeforeAnythingElse() {
        assertEquals("禁煙 お願い します", LensBlocks.clean("  禁煙\tお願い\nします  "))
        assertEquals("", LensBlocks.clean(" \n\t "))
    }

    @Test
    fun aSingleCharacterIsNoiseButATwoCharacterSignIsNot() {
        assertFalse(LensBlocks.isReadable("円"))
        assertFalse(LensBlocks.isReadable("  "))
        // The traveler's signs: 出口, 入口, 売切 — two characters that must be translated.
        assertTrue(LensBlocks.isReadable("出口"))
        assertTrue(LensBlocks.isReadable("Open"))
        // Punctuation and bare digits (a barcode, a price tag) are not worth a Korean sentence.
        assertFalse(LensBlocks.isReadable("12"))
        assertFalse(LensBlocks.isReadable("---"))
    }

    @Test
    fun theLinesOfABlockBecomeOneSentence() {
        // Japanese is written without spaces between characters: joining two lines of a label
        // must not insert one (1.0.18 did, and ベビース + ター became two words for the translator).
        assertEquals(
            "本日のおすすめ焼き魚定食",
            LensBlocks.join(listOf("本日のおすすめ", " 焼き魚定食 ")),
        )
        // Latin still needs its space.
        assertEquals("BABY STAR Ramen", LensBlocks.join(listOf("BABY STAR", "Ramen")))
    }

    @Test
    fun aBlockKeepsTheBoxThatHoldsAllItsLines() {
        val blocks = LensBlocks.fromLines(
            listOf(
                listOf(line("ラーメン", top = 100f), line("税込 850", top = 140f)),
            ),
        )
        assertEquals(1, blocks.size)
        assertEquals("ラーメン税込 850", blocks[0].text)
        assertEquals(LensBox(0f, 100f, 300f, 170f), blocks[0].box)
        assertEquals(2, blocks[0].lines)
    }

    @Test
    fun aHairThinBoxAndAShortBlockAreDropped() {
        val blocks = LensBlocks.fromLines(
            listOf(
                listOf(LensLine("出", LensBox(0f, 10f, 300f, 12f))),
                listOf(LensLine("12", LensBox(0f, 30f, 300f, 60f))),
                listOf(LensLine("営業中", LensBox(0f, 90f, 300f, 120f))),
            ),
        )
        assertEquals(listOf("営業中"), blocks.map { it.text })
    }

    @Test
    fun twoLinesInOneColumnAreOneParagraph() {
        val blocks = LensBlocks.fromLines(
            listOf(
                listOf(line("当店は", top = 100f)),
                listOf(line("現金のみです", top = 140f)),
            ),
        )
        assertEquals(1, blocks.size)
        assertEquals("当店は現金のみです", blocks[0].text)
    }

    @Test
    fun twoColumnsSideBySideStayApart() {
        val left = line("コーヒー", top = 100f, left = 0f, right = 200f)
        val right = line("紅茶", top = 100f, left = 400f, right = 600f)
        val blocks = LensBlocks.fromLines(listOf(listOf(left), listOf(right)))
        assertEquals(2, blocks.size)
        assertEquals(listOf("コーヒー", "紅茶"), LensBlocks.readingOrder(blocks).map { it.text })
    }

    @Test
    fun aLargeGapDoesNotMergeDifferentSigns() {
        val blocks = LensBlocks.fromLines(
            listOf(
                listOf(line("東京駅", top = 100f)),
                listOf(line("新幹線のりば", top = 400f)),
            ),
        )
        assertEquals(2, blocks.size)
    }

    @Test
    fun onlyTheLargestBlocksSurviveACrowdedFrame() {
        val many = (0 until 20).map { index ->
            LensBlock(
                text = "ブロック$index",
                box = LensBox(0f, index * 100f, 300f, index * 100f + 40f),
            )
        }
        val kept = LensBlocks.topBlocks(many, max = 5)
        assertEquals(5, kept.size)
        // Reading order: top to bottom.
        assertEquals(kept.map { it.box.top }.sorted(), kept.map { it.box.top })
    }

    @Test
    fun aBarcodeOrNumberColumnIsNotABox() {
        // Digits and separators past half, with fewer than two letters: a barcode or a page number.
        assertFalse(LensBlocks.isReadable("4901234567894"))
        assertFalse(LensBlocks.isReadable("12.5 / 100 / 250"))
        // A menu line that happens to carry a price is still a menu line.
        assertTrue(LensBlocks.isReadable("ラーメン 850円"))
        assertTrue(LensBlocks.isReadable("税込 850"))
    }

    @Test
    fun verticalJapaneseIsReadRightToLeft() {
        // A label like the snack bag: three vertical columns, the rightmost read first.
        fun column(text: String, left: Float, top: Float = 100f) =
            LensBlock(text, LensBox(left, top, left + 40f, top + 220f))
        val left = column("ター", left = 0f)
        val middle = column("ス", left = 60f)
        val right = column("ベビー", left = 120f)
        val ordered = LensBlocks.readingOrder(listOf(left, middle, right))
        assertEquals(listOf("ベビー", "ス", "ター"), ordered.map { it.text })
        // Each column is then read top to bottom: two stacked pieces of the right column stay in order.
        val top = column("ベビー", left = 120f, top = 40f)
        val bottom = column("スター", left = 120f, top = 260f)
        val columnOrder = LensBlocks.readingOrder(listOf(bottom, top, left))
        assertEquals(listOf("ベビー", "スター", "ター"), columnOrder.map { it.text })
    }

    @Test
    fun aHeadingAndASmallCaptionAreNotOneParagraph() {
        val heading = LensBlock("ベビースターラーメン", LensBox(0f, 100f, 300f, 160f))
        val caption = LensBlock("JAPAN", LensBox(0f, 168f, 300f, 178f))
        assertEquals(2, LensBlocks.mergeNearby(listOf(heading, caption)).size)
    }

    @Test
    fun languageDetectionPicksTheRecognizerThatFoundMoreText() {
        val japanese = listOf(LensBlock("出口はこちらです", LensBox(0f, 0f, 10f, 10f)))
        val latin = listOf(LensBlock("EXIT", LensBox(0f, 0f, 10f, 10f)))
        assertEquals(japanese, LensBlocks.chooseBest(japanese, latin))
        // A Latin sign in a Japanese frame: the Latin model wins on characters.
        val longLatin = listOf(LensBlock("NOW OPEN UNTIL 9PM", LensBox(0f, 0f, 10f, 10f)))
        assertEquals(longLatin, LensBlocks.chooseBest(japanese, longLatin))
    }

    @Test
    fun aTieGoesToTheRecognizerWithMoreBlocks() {
        val ja = listOf(
            LensBlock("出口", LensBox(0f, 0f, 10f, 10f)),
            LensBlock("入口", LensBox(0f, 20f, 10f, 30f)),
        )
        val latin = listOf(LensBlock("EXIT", LensBox(0f, 0f, 10f, 10f)))
        assertEquals(ja, LensBlocks.chooseBest(ja, latin))
        // Nothing at all on either side is nothing.
        assertEquals(emptyList<LensBlock>(), LensBlocks.chooseBest(emptyList(), emptyList()))
    }
}
