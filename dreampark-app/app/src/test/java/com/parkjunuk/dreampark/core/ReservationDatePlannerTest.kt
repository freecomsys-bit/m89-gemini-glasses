package com.parkjunuk.dreampark.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class ReservationDatePlannerTest {

    private fun d(text: String) = LocalDate.parse(text)

    @Test
    fun `friday is not an application day`() {
        val friday = d("2026-12-04")
        assertEquals(RunKind.NONE, ReservationDatePlanner.runKind(friday))
        assertEquals(emptyList<LocalDate>(), ReservationDatePlanner.preferenceOrder(friday))
        assertNull(ReservationDatePlanner.choose(friday, listOf(d("2026-12-18"))))
    }

    @Test
    fun `monday targets the friday two weeks later`() {
        val monday = d("2026-11-30")
        assertEquals(RunKind.WEEKDAY, ReservationDatePlanner.runKind(monday))
        assertEquals(d("2026-12-14") to d("2026-12-20"), ReservationDatePlanner.targetWeek(monday))
        assertEquals(
            listOf(d("2026-12-18"), d("2026-12-17"), d("2026-12-16"), d("2026-12-15"), d("2026-12-14")),
            ReservationDatePlanner.preferenceOrder(monday)
        )

        val chosen = ReservationDatePlanner.choose(monday, listOf(d("2026-12-18"), d("2026-12-19")))
        assertEquals(d("2026-12-18"), chosen?.date)
        assertTrue(chosen!!.isPreferred)
    }

    @Test
    fun `monday falls back to another open weekday of the target week`() {
        val monday = d("2026-11-30")
        val chosen = ReservationDatePlanner.choose(monday, listOf(d("2026-12-17")))
        assertEquals(d("2026-12-17"), chosen?.date)
        assertEquals(false, chosen?.isPreferred)
    }

    @Test
    fun `monday never takes a weekend even when it is open`() {
        val monday = d("2026-11-30")
        val chosen = ReservationDatePlanner.choose(monday, listOf(d("2026-12-19"), d("2026-12-14")))
        assertEquals(d("2026-12-14"), chosen?.date)
    }

    @Test
    fun `monday ignores open dates outside the two weeks later week`() {
        val monday = d("2026-11-30")
        assertNull(ReservationDatePlanner.choose(monday, listOf(d("2026-11-30"), d("2026-12-25"))))
    }

    @Test
    fun `tuesday prefers saturday then sunday`() {
        val tuesday = d("2026-12-01")
        assertEquals(RunKind.WEEKEND, ReservationDatePlanner.runKind(tuesday))
        assertEquals(d("2026-12-14") to d("2026-12-20"), ReservationDatePlanner.targetWeek(tuesday))
        assertEquals(listOf(d("2026-12-19"), d("2026-12-20")), ReservationDatePlanner.preferenceOrder(tuesday))

        val saturday = ReservationDatePlanner.choose(tuesday, listOf(d("2026-12-19"), d("2026-12-20")))
        assertEquals(d("2026-12-19"), saturday?.date)
        assertTrue(saturday!!.isPreferred)

        val sunday = ReservationDatePlanner.choose(tuesday, listOf(d("2026-12-20")))
        assertEquals(d("2026-12-20"), sunday?.date)

        val weekday = ReservationDatePlanner.choose(tuesday, listOf(d("2026-12-18")))
        assertNull(weekday)
    }

    @Test
    fun `monday across a year boundary keeps the same week`() {
        val monday = d("2026-12-14")
        assertEquals(d("2026-12-28") to d("2027-01-03"), ReservationDatePlanner.targetWeek(monday))
        val chosen = ReservationDatePlanner.choose(monday, listOf(d("2027-01-01")))
        assertEquals(d("2027-01-01"), chosen?.date)
    }
}
