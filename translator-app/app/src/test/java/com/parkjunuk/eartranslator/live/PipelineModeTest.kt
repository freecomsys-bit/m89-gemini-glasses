package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AiEngine
import com.parkjunuk.eartranslator.prefs.AssistantMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.23: which session a run opens — and the promise that 🧱 3단 opens no live one.
 *
 * The user's report was that the live interpreter drifts into talking ("여자 목소리가 막 들리고"), and
 * tightening the instruction twice did not stop it. The 3단 mode is only a fix if the speech model
 * is not connected at all, so this decision is a tested function, not a line inside `start()`.
 */
class PipelineModeTest {

    @Test
    fun theDualEarModeDefaultsToThePipelineAndOpensNoLiveSession() {
        val kind = PipelineMode.kindOf(AssistantMode.DUAL_EAR, AiEngine.GEMINI, pipeline = true)
        assertEquals(PipelineMode.SessionKind.PIPELINE, kind)
        assertFalse(PipelineMode.opensLiveSession(kind))
    }

    @Test
    fun thePipelineUsesNoLiveSessionWhicheverEngineIsSelected() {
        // The pipeline asks Translator (a REST call); it never opens a websocket for either engine.
        for (engine in AiEngine.entries) {
            val kind = PipelineMode.kindOf(AssistantMode.DUAL_EAR, engine, pipeline = true)
            assertEquals(PipelineMode.SessionKind.PIPELINE, kind)
            assertFalse(PipelineMode.opensLiveSession(kind))
        }
    }

    @Test
    fun turningTheToggleOffBringsTheLiveModeBack() {
        assertEquals(
            PipelineMode.SessionKind.LIVE_GEMINI,
            PipelineMode.kindOf(AssistantMode.DUAL_EAR, AiEngine.GEMINI, pipeline = false),
        )
        assertEquals(
            PipelineMode.SessionKind.LIVE_OPENAI,
            PipelineMode.kindOf(AssistantMode.DUAL_EAR, AiEngine.OPENAI, pipeline = false),
        )
        assertTrue(PipelineMode.opensLiveSession(PipelineMode.SessionKind.LIVE_GEMINI))
    }

    @Test
    fun theOtherTwoModesAreAlwaysLive() {
        // 🎧 실시간 통역 and 🤖 AI 비서 are conversations with a live model: the toggle cannot reach them.
        for (mode in listOf(AssistantMode.INTERPRET, AssistantMode.ASSISTANT)) {
            for (pipeline in listOf(true, false)) {
                val kind = PipelineMode.kindOf(mode, AiEngine.GEMINI, pipeline)
                assertEquals(PipelineMode.SessionKind.LIVE_GEMINI, kind)
                assertTrue(PipelineMode.opensLiveSession(kind))
            }
        }
    }

    @Test
    fun theLabelSaysWhichModeIsRunning() {
        assertEquals("3단", PipelineMode.label(PipelineMode.SessionKind.PIPELINE))
        assertEquals("실시간", PipelineMode.label(PipelineMode.SessionKind.LIVE_GEMINI))
        assertEquals("실시간", PipelineMode.label(PipelineMode.SessionKind.LIVE_OPENAI))
    }

    @Test
    fun theNoticeComesOnceAfterThreeFailuresInARow() {
        assertFalse(PipelineMode.shouldWarn(1))
        assertFalse(PipelineMode.shouldWarn(2))
        assertTrue(PipelineMode.shouldWarn(3))
        // Only once: the fourth failure does not repeat it, the subtitle line already says it.
        assertFalse(PipelineMode.shouldWarn(4))
    }

    @Test
    fun oneFailedSentenceLeavesOneShortLine() {
        assertEquals("번역 실패: 네트워크 오류", PipelineMode.failureLine("네트워크 오류"))
        assertEquals("번역 실패", PipelineMode.failureLine(null))
        assertEquals("번역 실패", PipelineMode.failureLine("   "))
        assertTrue(PipelineMode.failureLine("x".repeat(200)).length <= 70)
    }
}
