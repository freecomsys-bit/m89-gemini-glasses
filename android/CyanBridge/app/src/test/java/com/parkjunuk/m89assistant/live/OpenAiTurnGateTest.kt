package com.parkjunuk.m89assistant.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The timing rules behind "전송되는 사진이 없다": a turn that is waiting for the glasses photo must
 * never be answered first.
 */
class OpenAiTurnGateTest {

    @Test
    fun aTurnWithoutAPhotoIsAnsweredAtOnce() {
        val gate = OpenAiTurnGate()
        gate.onSpeechStarted()
        assertEquals(OpenAiTurnGate.Answer.NOW, gate.onSpeechStopped(photoPending = false))
        assertFalse(gate.awaitingPhoto)
    }

    @Test
    fun aTurnWithAPhotoBeingTakenWaitsForIt() {
        val gate = OpenAiTurnGate()
        gate.onSpeechStarted()
        assertEquals(OpenAiTurnGate.Answer.AFTER_PHOTO, gate.onSpeechStopped(photoPending = true))
        assertTrue(gate.awaitingPhoto)
        // The photo arrives, the user is no longer talking: it goes in straight away.
        assertTrue(gate.onPhotoReady())
        gate.onTurnAnswered()
        assertFalse(gate.awaitingPhoto)
    }

    @Test
    fun aPhotoThatArrivesWhileTheUserStillTalksWaitsForTheirTurn() {
        val gate = OpenAiTurnGate()
        gate.onSpeechStarted()
        assertFalse(gate.onPhotoReady())
    }

    @Test
    fun aServerMadeAnswerIsCancelledWhileThePhotoIsComing() {
        val gate = OpenAiTurnGate()
        gate.onSpeechStarted()
        gate.onSpeechStopped(photoPending = true)
        // `create_response` is off, but if the server answers anyway its answer has no photo in it.
        assertTrue(gate.shouldCancelServerResponse())
        gate.onTurnAnswered()
        assertFalse(gate.shouldCancelServerResponse())
    }

    @Test
    fun aPhotoThatNeverArrivesLetsTheTurnBeAnsweredOnce() {
        val gate = OpenAiTurnGate()
        gate.onSpeechStarted()
        gate.onSpeechStopped(photoPending = true)
        assertTrue(gate.onPhotoTimeout())
        assertFalse(gate.awaitingPhoto)
        // A second timeout must not answer a turn that was already answered.
        assertFalse(gate.onPhotoTimeout())
    }

    @Test
    fun resetClearsTheTurn() {
        val gate = OpenAiTurnGate()
        gate.onSpeechStarted()
        gate.onSpeechStopped(photoPending = true)
        gate.reset()
        assertFalse(gate.speechActive)
        assertFalse(gate.awaitingPhoto)
    }
}
