package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.SituationPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.23: the one request of the 🧱 3단 mode — language and translation together.
 *
 * Two things have to hold or the mode is worse than the live session it replaced: the request must
 * name both directions of the pair (only the audio says which one applies), and the app, not the
 * model, must decide which language the answer has to be in, because that decides the ear. The tests
 * below pin the prompt, the JSON reading (fences, stray sentences, broken shapes) and the direction
 * for 한↔일, 한↔영 and a pair of the same language.
 */
class DialogueTurnTest {

    private val ko = ConversationLanguage.KOREAN
    private val ja = ConversationLanguage.JAPANESE
    private val en = ConversationLanguage.ENGLISH
    private val zh = ConversationLanguage.CHINESE
    private val fil = ConversationLanguage.FILIPINO

    // ── the request ──────────────────────────────────────────────────────────

    @Test
    fun thePromptNamesBothDirectionsAndTheJsonShape() {
        val prompt = DialogueTurn.prompt(ko, ja, SituationPreset.GENERAL)
        assertTrue(prompt.contains("LEFT earbud speaks Korean"))
        assertTrue(prompt.contains("RIGHT earbud speaks Japanese"))
        assertTrue(prompt.contains("If it is Korean, translate it into Japanese"))
        assertTrue(prompt.contains("If it is Japanese, translate it into Korean"))
        assertTrue(prompt.contains("source_language"))
        assertTrue(prompt.contains("transcript"))
        assertTrue(prompt.contains("translation"))
        assertTrue(prompt.contains("Return ONLY this JSON"))
    }

    @Test
    fun theSituationIsCarriedIntoTheRequest() {
        val plain = DialogueTurn.prompt(ko, en, SituationPreset.GENERAL)
        val restaurant = DialogueTurn.prompt(ko, en, SituationPreset.RESTAURANT)
        assertTrue(restaurant.length > plain.length)
        assertTrue(restaurant.contains("restaurant"))
    }

    @Test
    fun aPairOfTheSameLanguageAsksForNoTranslation() {
        val prompt = DialogueTurn.prompt(ko, ko, SituationPreset.GENERAL)
        assertTrue(prompt.contains("same language"))
        assertFalse(prompt.contains("If it is Korean, translate it into Korean"))
    }

    @Test
    fun theRetryForbidsEverythingButTheObject() {
        val strict = DialogueTurn.strictPrompt(ko, en, SituationPreset.GENERAL)
        assertTrue(strict.contains("not valid JSON"))
        assertTrue(strict.contains("no code fence"))
    }

    // ── the answer ───────────────────────────────────────────────────────────

    @Test
    fun aPlainObjectIsRead() {
        val parsed = DialogueTurn.parse(
            """{"source_language":"Korean","transcript":"감사합니다","translation":"ありがとうございます"}""",
        )
        assertNotNull(parsed)
        assertEquals(ko, parsed!!.source)
        assertEquals("감사합니다", parsed.transcript)
        assertEquals("ありがとうございます", parsed.translation)
    }

    @Test
    fun aCodeFenceIsTolerated() {
        val parsed = DialogueTurn.parse(
            "```json\n{\"source_language\":\"Japanese\",\"transcript\":\"ありがとう\",\"translation\":\"감사합니다\"}\n```",
        )
        assertNotNull(parsed)
        assertEquals(ja, parsed!!.source)
        assertEquals("감사합니다", parsed.translation)
    }

    @Test
    fun aSentenceAroundTheObjectIsTolerated() {
        val parsed = DialogueTurn.parse(
            "Sure, here it is: {\"source_language\":\"en\",\"transcript\":\"thank you\",\"translation\":\"감사합니다\"} — hope that helps.",
        )
        assertNotNull(parsed)
        assertEquals(en, parsed!!.source)
        assertEquals("thank you", parsed.transcript)
    }

    @Test
    fun aBrokenShapeIsRefused() {
        assertNull(DialogueTurn.parse("감사합니다"))
        assertNull(DialogueTurn.parse("{\"source_language\":\"Korean\"}"))
        assertNull(DialogueTurn.parse("""{"source_language":"Korean","transcript":"감사합니다","translation":"  "}"""))
        assertNull(DialogueTurn.parse(""))
        assertNull(DialogueTurn.parse("{\"translation\":}"))
    }

    @Test
    fun theLanguageIsReadFromItsNameItsCodeOrItsKoreanLabel() {
        assertEquals(ko, DialogueTurn.languageOf("Korean"))
        assertEquals(ko, DialogueTurn.languageOf("ko-KR"))
        assertEquals(ko, DialogueTurn.languageOf("한국어"))
        assertEquals(ja, DialogueTurn.languageOf("ja"))
        assertEquals(ja, DialogueTurn.languageOf("Japanese"))
        assertEquals(zh, DialogueTurn.languageOf("Mandarin Chinese"))
        assertEquals(fil, DialogueTurn.languageOf("tl-PH"))
        assertNull(DialogueTurn.languageOf("Klingon"))
        assertNull(DialogueTurn.languageOf(null))
    }

    // ── the direction ────────────────────────────────────────────────────────

    @Test
    fun koreanInMeansJapaneseOut() {
        val target = DialogueTurn.target(ko, "감사합니다", ko, ja)
        assertEquals(ja, target)
        // The Japanese is for the person wearing R, who is the one that understands it.
        assertEquals(EarChannel.RIGHT, DialogueTurn.earOf(ja!!, ko, ja))
    }

    @Test
    fun japaneseInMeansKoreanOut() {
        val target = DialogueTurn.target(ja, "ありがとう", ko, ja)
        assertEquals(ko, target)
        assertEquals(EarChannel.LEFT, DialogueTurn.earOf(ko!!, ko, ja))
    }

    @Test
    fun koreanAndEnglishWorkTheSameWay() {
        assertEquals(en, DialogueTurn.target(ko, "안녕하세요", ko, en))
        assertEquals(ko, DialogueTurn.target(en, "hello", ko, en))
    }

    @Test
    fun theWritingSystemDecidesWhenTheModelNamesNothing() {
        // The model said "Unknown" (null here): the transcript's script still settles the side.
        assertEquals(en, DialogueTurn.target(null, "안녕하세요", ko, en))
        assertEquals(ko, DialogueTurn.target(null, "hello", ko, en))
        assertEquals(ja, DialogueTurn.target(null, "감사합니다", ko, ja))
    }

    @Test
    fun aThirdLanguageIsNotGuessed() {
        // Named Chinese in a Korean/Japanese pair: neither side, so no ear can be chosen.
        assertNull(DialogueTurn.target(zh, "谢谢", ko, ja))
        // No name and a script that belongs to neither side (Latin in a Korean/Japanese pair).
        assertNull(DialogueTurn.target(null, "thank you", ko, ja))
        // A kanji-only line with no name reads as Japanese, which is the 1.0.4 rule the live mode
        // already used: that is the only side of this pair written in ideographs.
        assertEquals(ko, DialogueTurn.target(null, "谢谢", ko, ja))
    }

    @Test
    fun aSameLanguagePairNeedsNoDirection() {
        assertEquals(ko, DialogueTurn.target(null, "감사합니다", ko, ko))
        val reading = DialogueTurn.read(
            """{"source_language":"Korean","transcript":"감사합니다","translation":"감사합니다"}""",
            ko,
            ko,
        )
        assertNotNull(reading)
        assertEquals(ko, reading!!.target)
    }

    @Test
    fun englishAndFilipinoShareAScriptSoOnlyTheNameDecides() {
        // Both are Latin: the transcript alone cannot say whose sentence it was.
        assertNull(DialogueTurn.target(null, "salamat", en, fil))
        assertEquals(fil, DialogueTurn.target(en, "thank you", en, fil))
        assertEquals(en, DialogueTurn.target(fil, "salamat", en, fil))
    }

    @Test
    fun readBuildsTheLineTheScreenShows() {
        val reading = DialogueTurn.read(
            """{"source_language":"Korean","transcript":"감사합니다","translation":"ありがとうございます"}""",
            ko,
            ja,
        )
        assertNotNull(reading)
        assertEquals(ja, reading!!.target)
        assertEquals("감사합니다", reading.transcript)
        assertEquals("ありがとうございます", reading.translation)
    }

    @Test
    fun readRefusesAnAnswerItCannotPlace() {
        assertNull(DialogueTurn.read("not json", ko, ja))
        assertNull(
            DialogueTurn.read(
                """{"source_language":"Chinese","transcript":"谢谢","translation":"ありがとう"}""",
                ko,
                ja,
            ),
        )
    }
}
