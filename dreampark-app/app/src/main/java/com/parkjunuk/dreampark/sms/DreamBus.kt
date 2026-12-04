package com.parkjunuk.dreampark.sms

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Hands a certification number from the SMS receiver (or the manual input box) to whichever
 * automation is waiting for it. It is process-wide because the receiver and the WebView live in
 * different parts of the app; the same value is also written to DreamPrefs so a code that arrives
 * before the engine reaches its waiting step is not lost.
 *
 * [awaiting] is set only while the app has pressed 인증번호받기 and is waiting for the text, which
 * is what lets the receiver accept a message that does not name the club.
 */
object DreamBus {

    private val _code = MutableStateFlow<String?>(null)
    val code: StateFlow<String?> = _code.asStateFlow()

    @Volatile
    var awaiting: Boolean = false

    fun postCode(value: String) {
        _code.value = value
    }

    fun consume(): String? {
        val value = _code.value
        _code.value = null
        return value
    }
}
