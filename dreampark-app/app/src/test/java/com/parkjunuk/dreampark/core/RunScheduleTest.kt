package com.parkjunuk.dreampark.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZonedDateTime

class RunScheduleTest {

    private fun at(text: String) = LocalDateTime.parse(text)

    @Test
    fun `from friday evening the next run is monday 10`() {
        assertEquals(at("2026-12-07T10:00"), RunSchedule.nextRun(at("2026-12-04T17:57")))
    }

    @Test
    fun `on monday morning the run is later the same day`() {
        assertEquals(at("2026-11-30T10:00"), RunSchedule.nextRun(at("2026-11-30T09:00")))
    }

    @Test
    fun `a run time that has just passed moves to the next day`() {
        assertEquals(at("2026-12-01T10:00"), RunSchedule.nextRun(at("2026-11-30T10:00")))
        assertEquals(at("2026-12-07T10:00"), RunSchedule.nextRun(at("2026-12-01T10:00:01")))
    }

    @Test
    fun `run days are monday and tuesday only`() {
        assertTrue(RunSchedule.isRunDay(LocalDate.parse("2026-12-07")))
        assertTrue(RunSchedule.isRunDay(LocalDate.parse("2026-12-08")))
        assertFalse(RunSchedule.isRunDay(LocalDate.parse("2026-12-09")))
        assertFalse(RunSchedule.isRunDay(LocalDate.parse("2026-12-13")))
    }

    @Test
    fun `upcoming lists monday and tuesday of each week`() {
        assertEquals(
            listOf(at("2026-12-07T10:00"), at("2026-12-08T10:00"), at("2026-12-14T10:00")),
            RunSchedule.upcoming(at("2026-12-04T17:57"), 3)
        )
    }

    @Test
    fun `a zoned time is read in seoul time`() {
        val now = ZonedDateTime.parse("2026-12-04T08:57:00Z") // 17:57 KST
        assertEquals(at("2026-12-07T10:00"), RunSchedule.nextRun(now).toLocalDateTime())
        assertEquals(RunSchedule.ZONE, RunSchedule.nextRun(now).zone)
    }
}
