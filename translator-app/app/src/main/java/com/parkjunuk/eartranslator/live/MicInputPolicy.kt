package com.parkjunuk.eartranslator.live

import android.media.AudioDeviceInfo

/**
 * Which microphone "내 말 통역하기" records from.
 *
 * 1.0.3 changes the rule the user asked for: the continuous interpreter keeps using the phone's
 * own microphone (so the phone can stay on A2DP and the earbuds keep playing the Korean), but my
 * own Korean should be picked up by the earbud microphone when one is connected — that is the
 * microphone already next to my mouth — and by the phone's microphone only when nothing is in the
 * ear.
 *
 * The choice is kept here, free of Android services, so the ordering can be unit-tested: the
 * capture code asks [earIndex] for the input device list the platform reports.
 */
object MicInputPolicy {
    /** Rank of a ranked earbud input; [NO_RANK] means "not an earbud microphone". */
    const val NO_RANK = Int.MAX_VALUE

    /**
     * Priority of an input device type. BLE (LE Audio) first — it is the modern earbud route and
     * needs no call channel; then the classic headset (HFP/SCO) microphone; then wired and USB
     * headsets, which also carry their own microphone.
     */
    fun rank(type: Int): Int = when (type) {
        AudioDeviceInfo.TYPE_BLE_HEADSET -> 0
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> 1
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> 2
        AudioDeviceInfo.TYPE_USB_HEADSET -> 3
        else -> NO_RANK
    }

    /**
     * Index of the earbud microphone to record from, or null when none is connected (the phone's
     * own microphone is then the only choice).
     */
    fun earIndex(types: List<Int>): Int? {
        var best: Int? = null
        types.forEachIndexed { index, type ->
            val rank = rank(type)
            if (rank == NO_RANK) return@forEachIndexed
            val current = best
            if (current == null || rank < rank(types[current])) best = index
        }
        return best
    }

    /** True when the type is the classic Bluetooth call route, which needs SCO switched on. */
    fun needsSco(type: Int): Boolean = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO

    /** "이어폰 마이크" / "스마트폰 마이크" for the button area. */
    fun label(earbud: Boolean): String = if (earbud) "이어폰 마이크" else "스마트폰 마이크"
}
