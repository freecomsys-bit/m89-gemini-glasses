package com.parkjunuk.dreampark.core

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/** What today's 정기예약 신청 opens (드림파크CC: 월요일 → 2주 후 평일, 화요일 → 2주 후 주말/공휴일). */
enum class RunKind(val label: String) {
    WEEKDAY("2주 후 평일 (월요일 신청)"),
    WEEKEND("2주 후 주말 (화요일 신청)"),
    NONE("신청일 아님"),
}

data class TargetDate(val date: LocalDate, val isPreferred: Boolean)

/**
 * Picks which day of the two-weeks-later week to apply for.
 *
 * The club opens 정기예약 only on Mondays (2 weeks later weekday) and Tuesdays (2 weeks later
 * weekend/holiday). 박준욱 님's purpose is the +1P that every application earns regardless of the
 * draw, so within that week the app takes the first open date in preference order: Friday first
 * for a Monday run, Saturday then Sunday for a Tuesday run, then the other weekdays of that week.
 */
object ReservationDatePlanner {

    fun runKind(today: LocalDate): RunKind = when (today.dayOfWeek) {
        DayOfWeek.MONDAY -> RunKind.WEEKDAY
        DayOfWeek.TUESDAY -> RunKind.WEEKEND
        else -> RunKind.NONE
    }

    /** Monday..Sunday of the week two weeks after [today]. */
    fun targetWeek(today: LocalDate): Pair<LocalDate, LocalDate> {
        val monday = today.plusWeeks(2).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return monday to monday.plusDays(6)
    }

    /**
     * Dates of the target week in the order they are tried: 금·목·수·화·월 for a Monday run
     * (Friday first, as the club's own guidance does) and 토·일 for a Tuesday run.
     */
    fun preferenceOrder(today: LocalDate): List<LocalDate> {
        val monday = targetWeek(today).first
        return when (runKind(today)) {
            RunKind.WEEKDAY -> listOf(4L, 3L, 2L, 1L, 0L).map { monday.plusDays(it) }
            RunKind.WEEKEND -> listOf(5L, 6L).map { monday.plusDays(it) }
            RunKind.NONE -> emptyList()
        }
    }

    /**
     * The date to apply for, or null when nothing in the target week is open.
     * [openDates] is whatever the site's calendar marked as clickable.
     */
    fun choose(today: LocalDate, openDates: Collection<LocalDate>): TargetDate? {
        val open = openDates.toSet()
        preferenceOrder(today).forEachIndexed { index, date ->
            if (date in open) return TargetDate(date, index == 0)
        }
        return null
    }
}
