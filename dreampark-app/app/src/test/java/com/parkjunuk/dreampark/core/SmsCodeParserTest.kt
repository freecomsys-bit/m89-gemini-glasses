package com.parkjunuk.dreampark.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsCodeParserTest {

    @Test
    fun `reads the code after the certification number label`() {
        assertEquals("123456", SmsCodeParser.extract("[드림파크CC] 인증번호 123456 입니다. 3분 안에 입력해 주세요."))
        assertEquals("654321", SmsCodeParser.extract("드림파크 인증번호는 654321 입니다."))
    }

    @Test
    fun `reads a standalone six digit number when the sender is dreampark`() {
        assertEquals("123456", SmsCodeParser.extract("[드림파크] 123456"))
    }

    @Test
    fun `ignores phone numbers`() {
        assertNull(SmsCodeParser.extract("드림파크CC 문의 010-8885-1000"))
    }

    @Test
    fun `ignores dates`() {
        assertNull(SmsCodeParser.extract("드림파크 2026-12-19 예약 안내"))
    }

    @Test
    fun `ignores messages with no certification talk`() {
        assertNull(SmsCodeParser.extract("쿠팡 주문이 도착했습니다. 12월 19일"))
        assertNull(SmsCodeParser.extract(""))
    }

    @Test
    fun `names the club only when the message does`() {
        assertTrue(SmsCodeParser.isClubMessage("[드림파크CC] 인증번호 123456"))
        assertTrue(SmsCodeParser.isClubMessage("인증번호 123456", "드림파크"))
        assertFalse(SmsCodeParser.isClubMessage("쿠팡 인증번호 123456"))
        // A code from another service is still parsed; the receiver only accepts it while the app
        // is actually waiting for its own code.
        assertEquals("123456", SmsCodeParser.extract("쿠팡 인증번호 123456"))
    }

    @Test
    fun `a five digit code is only taken at the labelled place`() {
        assertNull(SmsCodeParser.extract("드림파크 인증번호 12345"))
        assertEquals("12345", SmsCodeParser.extractLoose("드림파크 인증번호 12345"))
        assertNull(SmsCodeParser.extractLoose("드림파크 안내 1234"))
    }

    @Test
    fun `longer numbers are not cut down to six digits`() {
        assertNull(SmsCodeParser.extract("드림파크 인증번호 1234567"))
    }
}
