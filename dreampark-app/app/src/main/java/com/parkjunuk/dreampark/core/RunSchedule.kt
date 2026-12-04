package com.parkjunuk.dreampark.core

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * The weekly alarm: every Monday and Tuesday at 10:00 (Asia/Seoul). Monday applies for the
 * two-weeks-later weekday, Tuesday for the two-weeks-later weekend, and the club's application
 * window is 09:00–17:00, so 10:00 leaves an hour of slack before it opens and seven before it closes.
 */
object RunSchedule {

    const val HOUR = 10
    const val MINUTE = 0
    val ZONE: ZoneId = ZoneId.of("Asia/Seoul")

    fun isRunDay(date: LocalDate): Boolean =
        date.dayOfWeek == DayOfWeek.MONDAY || date.dayOfWeek == DayOfWeek.TUESDAY

    /** The first Monday/Tuesday 10:00 strictly after [now]; a run already due is skipped. */
    fun nextRun(now: LocalDateTime): LocalDateTime {
        var day = now.toLocalDate()
        repeat(8) {
            if (isRunDay(day)) {
                val candidate = day.atTime(HOUR, MINUTE)
                if (candidate.isAfter(now)) return candidate
            }
            day = day.plusDays(1)
        }
        error("no Monday/Tuesday found within a week")
    }

    fun nextRun(now: ZonedDateTime): ZonedDateTime = nextRun(now.withZoneSameInstant(ZONE).toLocalDateTime()).atZone(ZONE)

    fun nextRunMillis(now: ZonedDateTime): Long = nextRun(now).toInstant().toEpochMilli()

    /** The next [count] run times, for showing the schedule in the app. */
    fun upcoming(now: LocalDateTime, count: Int): List<LocalDateTime> {
        val out = ArrayList<LocalDateTime>(count)
        var cursor = now
        repeat(count) {
            val next = nextRun(cursor)
            out.add(next)
            cursor = next
        }
        return out
    }
}
