package com.parkjunuk.eartranslator.live

import android.hardware.camera2.CaptureResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.14's other half of "화질이 별로": a still taken while continuous autofocus was still hunting
 * is soft no matter how many pixels it has. The blind capture now triggers one AF precapture and
 * waits for the lens to report itself focused, and that rule is [SmartPhoneCamera.focusLocked] —
 * plain arithmetic, so the wait can be pinned without a phone in hand.
 */
class PhotoFocusTest {

    @Test
    fun onlyAFocusedLensEndsTheWait() {
        assertTrue(SmartPhoneCamera.focusLocked(CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED))
        assertTrue(SmartPhoneCamera.focusLocked(CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED))
    }

    @Test
    fun aLensThatIsStillScanningOrFailedKeepsTheWaitRunning() {
        assertFalse(SmartPhoneCamera.focusLocked(CaptureResult.CONTROL_AF_STATE_INACTIVE))
        assertFalse(SmartPhoneCamera.focusLocked(CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN))
        assertFalse(SmartPhoneCamera.focusLocked(CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN))
        assertFalse(SmartPhoneCamera.focusLocked(CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED))
        assertFalse(SmartPhoneCamera.focusLocked(CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED))
    }

    @Test
    fun theWaitIsBoundedSoADarkRoomStillGetsItsPicture() {
        // Long enough for a real AF sweep, short enough that the user is still holding the phone up.
        assertTrue(SmartPhoneCamera.FOCUS_TIMEOUT_MS in 400L..1_500L)
    }
}
