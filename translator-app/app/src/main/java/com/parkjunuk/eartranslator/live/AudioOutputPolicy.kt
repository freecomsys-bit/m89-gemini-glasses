package com.parkjunuk.eartranslator.live

/**
 * Which connected output device the Korean speech should come out of.
 *
 * The 1.0.1 bug it fixes: the app asked for "the first device of any Bluetooth type", and a phone
 * that lists one headset twice (A2DP for music, SCO for calls) can list the SCO entry first.
 * Pinning a `USAGE_MEDIA` track to a SCO device opens no call channel at all, so the translation
 * went into silence while every other sound still came out of the earbuds.
 *
 * The rule lives here, free of Android types so it can be unit-tested on the JVM: pick the best
 * *media* route by a fixed priority, and never treat SCO as one. SCO still counts as "something is
 * in the ear" for the badge, because the earbud really is connected — it just cannot carry the
 * translation until the phone offers its A2DP route.
 */
enum class EarOutputKind(
    val bluetooth: Boolean,
    /** Lower wins. [NO_MEDIA_RANK] means "never used as a media track's preferred device". */
    val mediaRank: Int,
) {
    /** Music-quality Bluetooth output: the route a media track wants. */
    A2DP(bluetooth = true, mediaRank = 0),
    BLE_HEADSET(bluetooth = true, mediaRank = 1),
    BLE_SPEAKER(bluetooth = true, mediaRank = 1),
    WIRED_HEADSET(bluetooth = false, mediaRank = 2),
    WIRED_HEADPHONES(bluetooth = false, mediaRank = 2),
    USB_HEADSET(bluetooth = false, mediaRank = 2),
    HEARING_AID(bluetooth = true, mediaRank = 3),

    /**
     * HFP/SCO: the headset's call route. It only carries sound inside a phone call, so pinning a
     * media track to it plays nothing. Badge only, never a preferred device.
     */
    BLUETOOTH_SCO(bluetooth = true, mediaRank = Int.MAX_VALUE),

    /** The phone speaker, HDMI, a USB sound card or anything else: not an ear. */
    OTHER(bluetooth = false, mediaRank = Int.MAX_VALUE),
    ;

    /** True when the device sits in or on an ear (SCO included; [OTHER] excluded). */
    val ear: Boolean get() = this != OTHER

    companion object {
        /** Rank meaning "never a media route" (enum entries cannot read this in their constructor). */
        const val NO_MEDIA_RANK = Int.MAX_VALUE
    }
}

/** Chooses among the connected output devices; see [EarOutputKind]. */
object AudioOutputPolicy {
    /**
     * Index of the device a media track should be pinned to, or null to leave the system's default
     * media routing alone (which is the only correct choice when SCO is all that is connected).
     */
    fun mediaIndex(kinds: List<EarOutputKind>): Int? {
        var best: Int? = null
        kinds.forEachIndexed { index, kind ->
            if (kind.mediaRank == EarOutputKind.NO_MEDIA_RANK) return@forEachIndexed
            val current = best
            if (current == null || kind.mediaRank < kinds[current].mediaRank) best = index
        }
        return best
    }

    /**
     * Index of the device the badge should name: the media route when the phone offers one, else a
     * SCO-only earbud, else nothing (the phone speaker).
     */
    fun badgeIndex(kinds: List<EarOutputKind>): Int? =
        mediaIndex(kinds)
            ?: kinds.indexOfFirst { it == EarOutputKind.BLUETOOTH_SCO }.takeIf { it >= 0 }
}
