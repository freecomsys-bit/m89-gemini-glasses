package com.parkjunuk.dreampark.core

/** One row of the site's `예약시간대` table: a tee time and how many teams are waiting on it. */
data class SlotRate(val time: String, val waitingTeams: Int, val reservedTeams: Int = 0)

/**
 * Chooses the time slot to apply for. 박준욱 님 applies for the +1P only: the point is credited
 * whether or not the draw is won, and a win costs points, so the app deliberately takes the slot
 * with the **most** waiting teams (the least chance of winning). Ties go to the earlier tee time.
 */
object SlotPicker {

    fun pickHighestWaiting(slots: List<SlotRate>): SlotRate? = slots
        .filter { it.waitingTeams >= 0 }
        .sortedWith(
            compareByDescending<SlotRate> { it.waitingTeams }
                .thenBy { startMinute(it.time) }
        )
        .firstOrNull()

    /** "11시대" / "11:00" / "11 시" → 660. Unknown text sorts last. */
    fun startMinute(time: String): Int {
        val hour = Regex("([0-9]{1,2})").find(time)?.groupValues?.get(1)?.toIntOrNull()
            ?: return Int.MAX_VALUE
        return if (hour in 0..23) hour * 60 else Int.MAX_VALUE
    }
}
