package com.parkjunuk.dreampark.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SlotPickerTest {

    @Test
    fun `takes the most crowded slot for the point-only application`() {
        val slots = listOf(
            SlotRate("09시대", 18),
            SlotRate("10시대", 63),
            SlotRate("11시대", 4932),
        )
        assertEquals("11시대", SlotPicker.pickHighestWaiting(slots)?.time)
    }

    @Test
    fun `a tie goes to the earlier tee time`() {
        val slots = listOf(SlotRate("11시대", 100), SlotRate("09시대", 100))
        assertEquals("09시대", SlotPicker.pickHighestWaiting(slots)?.time)
    }

    @Test
    fun `no rows means no choice`() {
        assertNull(SlotPicker.pickHighestWaiting(emptyList()))
    }

    @Test
    fun `negative waiting counts are ignored`() {
        assertNull(SlotPicker.pickHighestWaiting(listOf(SlotRate("11시대", -1))))
    }

    @Test
    fun `time text becomes a minute of the day`() {
        assertEquals(660, SlotPicker.startMinute("11시대"))
        assertEquals(660, SlotPicker.startMinute("11:00"))
        assertEquals(540, SlotPicker.startMinute("09시대"))
        assertEquals(540, SlotPicker.startMinute("오전 9시"))
        assertEquals(Int.MAX_VALUE, SlotPicker.startMinute("시간"))
    }
}
