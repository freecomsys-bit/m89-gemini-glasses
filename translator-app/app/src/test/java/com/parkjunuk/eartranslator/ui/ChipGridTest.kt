package com.parkjunuk.eartranslator.ui

import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import com.parkjunuk.eartranslator.prefs.OneTouchMode
import com.parkjunuk.eartranslator.prefs.PartnerLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The chip layout of 1.0.6.
 *
 * 1.0.5 let the language chips overflow: the interpreter tab scrolled "필리핀어" off the right edge
 * and each ear of 동시대화통역 wrapped its fifth chip onto a row of its own. The fix is an even grid,
 * and these tests hold the two things that can go wrong with it — a chip dropped, or a chip moved
 * out of order — to the counts of the real language lists.
 */
class ChipGridTest {

    @Test
    fun theFiveLanguagesOfOneEarBecomeThreeAndTwo() {
        val rows = gridRows(ConversationLanguage.entries, columns = 3)
        assertEquals(2, rows.size)
        assertEquals(3, rows[0].size)
        assertEquals(2, rows[1].size)
    }

    @Test
    fun noLanguageIsLostOrDuplicatedByTheGrid() {
        val rows = gridRows(ConversationLanguage.entries, columns = 3)
        val flat = rows.flatten()
        assertEquals(ConversationLanguage.entries.size, flat.size)
        assertEquals(ConversationLanguage.entries.toList(), flat)
    }

    @Test
    fun everyChipStaysInTheOrderTheLanguageListHas() {
        // The order is what the user learns: L/R cards and the settings sheet show the same one.
        val rows = gridRows(ConversationLanguage.entries, columns = 3)
        assertEquals(
            listOf(
                ConversationLanguage.KOREAN,
                ConversationLanguage.ENGLISH,
                ConversationLanguage.JAPANESE,
            ),
            rows[0],
        )
        assertEquals(
            listOf(ConversationLanguage.CHINESE, ConversationLanguage.FILIPINO),
            rows[1],
        )
    }

    @Test
    fun theFourPartnerLanguagesFitOneEvenRow() {
        val rows = gridRows(PartnerLanguage.PTT_CHIPS, columns = 4)
        assertEquals(1, rows.size)
        assertEquals(4, rows[0].size)
        assertEquals(PartnerLanguage.PTT_CHIPS, rows[0])
    }

    @Test
    fun theAutomaticChoiceIsNeverPartOfTheFourLanguageRow() {
        // 자동 sits on its own full-width chip above the four, so the row under it is exactly four.
        val others = ListenLanguage.entries.filter { it != ListenLanguage.AUTO }
        assertEquals(4, others.size)
        assertEquals(1, gridRows(others, columns = 4).size)
    }

    @Test
    fun noRowIsWiderThanTheGrid() {
        val rows = gridRows(ConversationLanguage.entries + ConversationLanguage.entries, columns = 3)
        assertTrue(rows.all { it.size <= 3 })
        assertEquals(4, rows.size)
    }

    @Test
    fun anEmptyListHasNoRows() {
        assertTrue(gridRows(emptyList<String>(), columns = 3).isEmpty())
    }

    // ── 1.0.8 원터치 모드 6종 ──────────────────────────────────────────────────────────────────

    @Test
    fun theOneTouchModesAreTwoLinesOfTwoAndFour() {
        val rows = oneTouchRows()
        assertEquals(2, rows.size)
        assertEquals(listOf(OneTouchMode.GENERAL, OneTouchMode.MENU), rows[0])
        assertEquals(
            listOf(
                OneTouchMode.ENGLISH,
                OneTouchMode.JAPANESE,
                OneTouchMode.CHINESE,
                OneTouchMode.FILIPINO,
            ),
            rows[1],
        )
    }

    @Test
    fun everyOneTouchModeIsOnTheGridExactlyOnce() {
        val flat = oneTouchRows().flatten()
        assertEquals(OneTouchMode.entries.size, flat.size)
        assertEquals(OneTouchMode.entries.toList(), flat)
    }

    @Test(expected = IllegalArgumentException::class)
    fun aGridNeedsAtLeastOneColumn() {
        gridRows(listOf("a"), columns = 0)
    }
}
