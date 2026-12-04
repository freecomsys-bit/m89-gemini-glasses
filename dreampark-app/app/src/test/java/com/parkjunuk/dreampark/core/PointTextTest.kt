package com.parkjunuk.dreampark.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PointTextTest {

    @Test
    fun `reads the clubs own sentence`() {
        assertEquals(20, PointText.parse("freecom7님께서 보유하신 포인트 는 20P 입니다."))
    }

    @Test
    fun `reads comma separated balances`() {
        assertEquals(1234, PointText.parse("현재 포인트: 1,234 P"))
    }

    @Test
    fun `no balance means null`() {
        assertNull(PointText.parse("포인트 안내"))
        assertNull(PointText.parse(""))
    }
}
