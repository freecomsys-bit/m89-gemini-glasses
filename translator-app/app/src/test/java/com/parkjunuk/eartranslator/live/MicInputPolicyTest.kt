package com.parkjunuk.eartranslator.live

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which microphone "내 말 통역하기" records from in 1.0.3: the earbud's when one is connected, the
 * phone's when nothing is in the ear. The continuous interpreter is untouched and keeps the phone
 * microphone, so the earbuds stay on A2DP.
 */
class MicInputPolicyTest {

    @Test
    fun anEarbudMicrophoneWinsOverThePhoneMicrophone() {
        val types = listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        assertEquals(1, MicInputPolicy.earIndex(types))
    }

    @Test
    fun withNothingInTheEarThePhoneMicrophoneIsUsed() {
        assertNull(MicInputPolicy.earIndex(listOf(AudioDeviceInfo.TYPE_BUILTIN_MIC)))
        assertNull(MicInputPolicy.earIndex(emptyList()))
        assertFalse(MicInputPolicy.label(earbud = false) == "이어폰 마이크")
        assertEquals("스마트폰 마이크", MicInputPolicy.label(earbud = false))
    }

    @Test
    fun leAudioComesFirstThenClassicBluetoothThenWiredThenUsb() {
        assertEquals(
            1,
            MicInputPolicy.earIndex(
                listOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET),
            ),
        )
        assertEquals(
            1,
            MicInputPolicy.earIndex(
                listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
            ),
        )
        assertEquals(
            1,
            MicInputPolicy.earIndex(
                listOf(AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET),
            ),
        )
    }

    @Test
    fun theFirstDeviceWinsBetweenTwoOfTheSamePriority() {
        assertEquals(
            0,
            MicInputPolicy.earIndex(
                listOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET),
            ),
        )
    }

    @Test
    fun onlyTheClassicBluetoothRouteNeedsScoTurnedOn() {
        assertTrue(MicInputPolicy.needsSco(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertFalse(MicInputPolicy.needsSco(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertFalse(MicInputPolicy.needsSco(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertFalse(MicInputPolicy.needsSco(AudioDeviceInfo.TYPE_BUILTIN_MIC))
    }

    @Test
    fun anEarbudLabelIsWhatTheButtonAreaShows() {
        assertEquals("이어폰 마이크", MicInputPolicy.label(earbud = true))
    }
}
