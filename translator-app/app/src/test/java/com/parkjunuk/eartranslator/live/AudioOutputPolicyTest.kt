package com.parkjunuk.eartranslator.live

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The 1.0.2 bug: on phones that list a headset twice (A2DP for music, SCO for calls) the SCO entry
 * can come first, and a `USAGE_MEDIA` track pinned to it plays nothing. The policy must pick the
 * best media route by a fixed priority and never hand SCO back as one — while the badge may still
 * say the earbud is connected.
 */
class AudioOutputPolicyTest {

    @Test
    fun bluetoothScoIsNeverTheMediaRouteEvenWhenItComesFirst() {
        val kinds = listOf(EarOutputKind.BLUETOOTH_SCO, EarOutputKind.A2DP)
        assertEquals(1, AudioOutputPolicy.mediaIndex(kinds))
    }

    @Test
    fun anEarbudThatOnlyOffersItsCallRouteMeansSystemDefaultRouting() {
        val kinds = listOf(EarOutputKind.BLUETOOTH_SCO)
        assertNull(AudioOutputPolicy.mediaIndex(kinds))
        // The badge may still say an earbud is connected.
        assertEquals(0, AudioOutputPolicy.badgeIndex(kinds))
    }

    @Test
    fun a2dpComesBeforeBleWhichComesBeforeWiredBeforeAHearingAid() {
        assertEquals(
            1,
            AudioOutputPolicy.mediaIndex(listOf(EarOutputKind.BLE_HEADSET, EarOutputKind.A2DP)),
        )
        assertEquals(
            1,
            AudioOutputPolicy.mediaIndex(listOf(EarOutputKind.WIRED_HEADSET, EarOutputKind.BLE_SPEAKER)),
        )
        assertEquals(
            1,
            AudioOutputPolicy.mediaIndex(listOf(EarOutputKind.HEARING_AID, EarOutputKind.USB_HEADSET)),
        )
        assertEquals(0, AudioOutputPolicy.mediaIndex(listOf(EarOutputKind.HEARING_AID)))
    }

    @Test
    fun theFirstDeviceWinsBetweenTwoOfTheSamePriority() {
        assertEquals(
            0,
            AudioOutputPolicy.mediaIndex(listOf(EarOutputKind.BLE_HEADSET, EarOutputKind.BLE_SPEAKER)),
        )
    }

    @Test
    fun aPhoneSpeakerOrAUsbSoundCardIsNotAnEar() {
        assertNull(AudioOutputPolicy.mediaIndex(listOf(EarOutputKind.OTHER)))
        assertNull(AudioOutputPolicy.badgeIndex(listOf(EarOutputKind.OTHER)))
        assertNull(AudioOutputPolicy.mediaIndex(emptyList()))
        assertNull(AudioOutputPolicy.badgeIndex(emptyList()))
    }

    @Test
    fun theBadgeNamesTheMediaRouteNotTheCallRoute() {
        val kinds = listOf(EarOutputKind.BLUETOOTH_SCO, EarOutputKind.A2DP)
        assertEquals(1, AudioOutputPolicy.badgeIndex(kinds))
    }

    /**
     * The mapping from the platform's device types. These constants are compile-time values in the
     * Android stub jar, so the mapping itself is checked here rather than on a phone.
     */
    @Test
    fun thePlatformTypesMapToTheirKinds() {
        assertEquals(EarOutputKind.A2DP, AudioRouting.kindOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertEquals(EarOutputKind.BLUETOOTH_SCO, AudioRouting.kindOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals(EarOutputKind.BLE_HEADSET, AudioRouting.kindOf(AudioDeviceInfo.TYPE_BLE_HEADSET))
        assertEquals(EarOutputKind.BLE_SPEAKER, AudioRouting.kindOf(AudioDeviceInfo.TYPE_BLE_SPEAKER))
        assertEquals(EarOutputKind.WIRED_HEADSET, AudioRouting.kindOf(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(
            EarOutputKind.WIRED_HEADPHONES,
            AudioRouting.kindOf(AudioDeviceInfo.TYPE_WIRED_HEADPHONES),
        )
        assertEquals(EarOutputKind.USB_HEADSET, AudioRouting.kindOf(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertEquals(EarOutputKind.HEARING_AID, AudioRouting.kindOf(AudioDeviceInfo.TYPE_HEARING_AID))
        // The phone speaker and a generic USB sound card stay out of the ear routes.
        assertEquals(EarOutputKind.OTHER, AudioRouting.kindOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertEquals(EarOutputKind.OTHER, AudioRouting.kindOf(AudioDeviceInfo.TYPE_USB_DEVICE))
    }
}
