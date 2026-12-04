package com.parkjunuk.dreampark.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneNumberTest {

    @Test
    fun `splits a dashed mobile number`() {
        val parts = PhoneNumber.parts("010-8885-1000")
        assertEquals("010", parts?.first)
        assertEquals("8885", parts?.middle)
        assertEquals("1000", parts?.last)
        assertEquals("01088851000", parts?.joined)
        assertEquals("010-8885-1000", parts?.dashed)
    }

    @Test
    fun `splits a plain mobile number`() {
        assertEquals("010-8885-1000", PhoneNumber.parts("01088851000")?.dashed)
        assertEquals("010-8885-1000", PhoneNumber.dashed("010 8885 1000"))
    }

    @Test
    fun `a landline is not a mobile number`() {
        assertNull(PhoneNumber.parts("02-123-4567"))
        assertEquals("021234567", PhoneNumber.dashed("02-123-4567"))
    }

    @Test
    fun `older ten digit mobiles are accepted`() {
        assertEquals("011-123-4567", PhoneNumber.parts("011-123-4567")?.dashed)
    }
}
