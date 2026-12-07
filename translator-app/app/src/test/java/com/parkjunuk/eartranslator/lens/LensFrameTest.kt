package com.parkjunuk.eartranslator.lens

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.20's rules: a frame with more boxes than one request holds is answered in chunks, a chunk that
 * fails or skips a box leaves only its own boxes in the original language, and an answer that is not
 * Korean at all is never drawn as a translation.
 */
class LensFrameTest {

    // ── chunking ────────────────────────────────────────────────────────────────────────────────

    @Test
    fun twentyBoxesGoOutAsSixteenAndFour() {
        val texts = (1..20).map { "상자$it" }
        val plan = LensBatch.plan(texts, List(20) { null })
        val chunks = LensBatch.chunks(plan)

        assertEquals(2, chunks.size)
        assertEquals(16, chunks[0].texts.size)
        assertEquals(4, chunks[1].texts.size)
        assertEquals((0 until 16).toList(), chunks[0].slots)
        assertEquals((16 until 20).toList(), chunks[1].slots)
        assertEquals(texts.take(16), chunks[0].texts)
        assertEquals(texts.drop(16), chunks[1].texts)
    }

    @Test
    fun thirtyFiveBoxesGoOutAsSixteenSixteenAndThree() {
        val texts = (1..35).map { "상자$it" }
        val plan = LensBatch.plan(texts, List(35) { null })
        val chunks = LensBatch.chunks(plan)

        assertEquals(listOf(16, 16, 3), chunks.map { it.texts.size })
        assertEquals((0 until 35).toList(), chunks.flatMap { it.slots })
        assertEquals(texts, chunks.flatMap { it.texts })
    }

    @Test
    fun onlyTheBoxesWithoutKoreanAreRequested() {
        val texts = listOf("出口", "入口", "ラーメン", "営業中")
        val cached = listOf("출구", null, "라멘", null)
        val plan = LensBatch.plan(texts, cached)
        val chunks = LensBatch.chunks(plan)

        assertEquals(1, chunks.size)
        assertEquals(listOf(1, 3), chunks[0].slots)
        assertEquals(listOf("入口", "営業中"), chunks[0].texts)
    }

    // ── partial frames ──────────────────────────────────────────────────────────────────────────

    @Test
    fun oneFailedChunkLeavesOnlyItsOwnBoxesOriginal() {
        val texts = (1..20).map { "문구$it" }
        val cached = List(20) { null }
        val plan = LensBatch.plan(texts, cached)
        val chunks = LensBatch.chunks(plan)

        // First chunk answers every box; the second fails and returns nothing.
        val first = (0 until 16).map { "번역$it" }
        var merged: List<String?> = cached
        val kept = LinkedHashMap<Int, String>()
        chunks.forEachIndexed { index, chunk ->
            val answer = if (index == 0) first else null
            val filled = LensBatch.applyAnswers(merged, chunk.slots, answer)
            merged = filled.values
            kept.putAll(filled.accepted)
        }

        assertEquals("번역0", merged[0])
        assertEquals("번역15", merged[15])
        assertNull(merged[16])
        assertNull(merged[19])
        assertEquals(16, kept.size)
        assertTrue(kept.keys.none { it >= 16 })
    }

    @Test
    fun aMiddleChunkFailureDoesNotShiftTheLaterAnswers() {
        val texts = (1..35).map { "문구$it" }
        val plan = LensBatch.plan(texts, List(35) { null })
        val chunks = LensBatch.chunks(plan)

        var merged: List<String?> = List(35) { null }
        // Chunk 0 answers, chunk 1 fails, chunk 2 answers — each slot keeps its own box.
        val answers = listOf(
            (0 until 16).map { "가$it" },
            null,
            (0 until 3).map { "다$it" },
        )
        chunks.forEachIndexed { index, chunk ->
            merged = LensBatch.applyAnswers(merged, chunk.slots, answers[index]).values
        }

        assertEquals("가0", merged[0])
        assertEquals("가15", merged[15])
        assertNull(merged[16])
        assertNull(merged[31])
        assertEquals("다0", merged[32])
        assertEquals("다2", merged[34])
    }

    @Test
    fun anAnswerShorterThanItsChunkLeavesTheRestAsTheyWere() {
        val texts = listOf("出口", "入口", "営業中", "駐車場")
        val cached = listOf<String?>(null, "입구", null, null)
        val plan = LensBatch.plan(texts, cached)
        val filled = LensBatch.applyAnswers(cached, plan.missing, listOf("출구"))

        assertEquals(listOf("출구", "입구", null, null), filled.values)
        assertEquals(mapOf(0 to "출구"), filled.accepted)
        assertEquals(0, filled.rejected)
    }

    // ── the Korean check ───────────────────────────────────────────────────────────────────────

    @Test
    fun anEnglishAnswerIsNotATranslation() {
        assertNull(LensKorean.accept("BABY STAR RAMEN"))
        assertEquals(1, LensBatch.applyAnswers(listOf<String?>(null), listOf(0), listOf("BABY STAR RAMEN")).rejected)
    }

    @Test
    fun aJapaneseAnswerIsNotATranslation() {
        assertNull(LensKorean.accept("ベビースターラーメン"))
        assertNull(LensKorean.accept("ラーメン 850円"))
    }

    @Test
    fun aNumberOnlyAnswerIsNotATranslation() {
        assertNull(LensKorean.accept("35.5g"))
        assertNull(LensKorean.accept("2027.04.06"))
        assertNull(LensKorean.accept(""))
        assertNull(LensKorean.accept("   "))
        assertNull(LensKorean.accept(null))
    }

    @Test
    fun aKoreanAnswerIsKeptEvenBesideLatinPrint() {
        assertEquals("베이비 스타 라면", LensKorean.accept("베이비 스타 라면"))
        assertEquals("BABY STAR 라면", LensKorean.accept("BABY STAR 라면"))
        assertEquals("약 35.5g", LensKorean.accept("약 35.5g"))
        assertTrue(LensKorean.hasHangul("한국어"))
        assertTrue(!LensKorean.hasHangul("日本語"))
    }

    @Test
    fun onlyTheKoreanAnswersAreKeptForTheNextFrames() {
        val texts = listOf("ベビースター", "BABY STAR", "35.5g", "おいしい")
        val filled = LensBatch.applyAnswers(
            cached = List(4) { null },
            missing = listOf(0, 1, 2, 3),
            fetched = listOf("베이비 스타", "BABY STAR", "35.5g", "맛있습니다"),
        )

        assertEquals(listOf("베이비 스타", null, null, "맛있습니다"), filled.values)
        assertEquals(mapOf(0 to "베이비 스타", 3 to "맛있습니다"), filled.accepted)
        assertEquals(2, filled.rejected)
    }

    // ── the message on screen ──────────────────────────────────────────────────────────────────

    @Test
    fun aFullyTranslatedFrameSaysNothing() {
        assertNull(LensReport.notice(LensReport.Outcome(boxes = 4, korean = 4)))
    }

    @Test
    fun aPartlyTranslatedFrameStillSaysHowMuch() {
        val notice = LensReport.notice(LensReport.Outcome(boxes = 8, korean = 5))
        assertTrue(notice!!.contains("일부만 번역"))
        assertTrue(notice.contains("5/8"))
    }

    @Test
    fun aCountMismatchSaysTheAnswerDidNotFitTheBoxes() {
        val notice = LensReport.notice(
            LensReport.Outcome(boxes = 10, korean = 6, failedChunks = 1),
        )
        assertTrue(notice!!.contains("상자 수와 맞지 않아"))
    }

    @Test
    fun anAllLatinAnswerSaysToUseFastTranslation() {
        val notice = LensReport.notice(
            LensReport.Outcome(boxes = 3, korean = 0, rejected = 3),
        )
        assertTrue(notice!!.contains("한국어 대신 원문"))
        assertTrue(notice.contains("빠른 번역"))
    }

    @Test
    fun aTransportFailureWithoutAnAnswerHasNoExtraNotice() {
        assertNull(LensReport.notice(LensReport.Outcome(boxes = 3, korean = 0)))
    }

    // ── reading the answer back ────────────────────────────────────────────────────────────────

    @Test
    fun indexedAnswersLandOnTheirOwnBoxesWhateverTheOrder() {
        val answer = """[{"i":2,"text":"출구"},{"i":0,"text":"입구"},{"i":1,"text":"라멘"}]"""
        assertEquals(
            listOf("입구", "라멘", "출구"),
            LensCloudFormat.parseGeminiIndexedAnswer(answer, 3),
        )
    }

    @Test
    fun aSkippedIndexLeavesItsBoxEmptyInsteadOfShiftingTheRest() {
        val answer = """[{"i":0,"text":"출구"},{"i":2,"text":"라멘"}]"""
        assertEquals(
            listOf("출구", null, "라멘"),
            LensCloudFormat.parseGeminiIndexedAnswer(answer, 3),
        )
    }

    @Test
    fun aPlainStringArrayIsTrustedOnlyAtTheExactLength() {
        assertEquals(
            listOf("출구", "입구"),
            LensCloudFormat.parseGeminiIndexedAnswer("""["출구","입구"]""", 2),
        )
        assertNull(LensCloudFormat.parseGeminiIndexedAnswer("""["출구"]""", 2))
        assertNull(LensCloudFormat.parseGeminiIndexedAnswer("번역하기 어렵습니다", 2))
    }

    @Test
    fun thePromptAsksForIndexedKoreanObjects() {
        val prompt = LensCloudFormat.geminiPrompt(2, "일본어")
        assertTrue(prompt.contains("\"i\""))
        assertTrue(prompt.contains("\"text\""))
        assertTrue(prompt.contains("빼지 말고"))
        val schema = LensCloudFormat.geminiSchema()
        assertEquals("ARRAY", schema.getString("type"))
        assertEquals("OBJECT", schema.getJSONObject("items").getString("type"))
        val required = schema.getJSONObject("items").getJSONArray("required")
        assertEquals(listOf("i", "text"), (0 until required.length()).map { required.getString(it) })
    }

    @Test
    fun anAnswerInCodeFencesIsStillRead() {
        assertEquals(
            listOf("출구", "입구"),
            LensCloudFormat.parseGeminiIndexedAnswer("```json\n[\"출구\",\"입구\"]\n```", 2),
        )
        val objects = JSONArray().put(org.json.JSONObject().put("i", 0).put("text", "출구"))
        assertEquals(
            listOf("출구", null),
            LensCloudFormat.parseGeminiIndexedAnswer(objects.toString(), 2),
        )
    }
}
