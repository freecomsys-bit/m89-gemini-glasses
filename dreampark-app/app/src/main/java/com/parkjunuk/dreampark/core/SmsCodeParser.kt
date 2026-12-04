package com.parkjunuk.dreampark.core

/**
 * Pulls the certification number out of the SMS 드림파크CC sends when the app presses
 * `인증번호받기`. Only messages that talk about 드림파크 or an 인증번호 are considered, and only a
 * standalone 6-digit number is taken (the site's own alert asks for "숫자 6자리"). Phone numbers
 * and dates in the text cannot match because the digits around them are not 6 long.
 */
object SmsCodeParser {

    private val keywords = listOf("드림파크", "인증번호", "인증 번호", "인증")
    private val clubWords = listOf("드림파크")
    private val hintedCode = Regex("인증\\s*번호[^0-9]{0,15}([0-9]{4,6})(?![0-9])")
    private val code6 = Regex("(?<![0-9-])([0-9]{6})(?![0-9-])")

    fun hasKeyword(body: String): Boolean = keywords.any { body.contains(it) }

    /** True when the message itself names the club — the only kind accepted outside a run. */
    fun isClubMessage(body: String, sender: String? = null): Boolean =
        clubWords.any { body.contains(it) } || clubWords.any { sender?.contains(it) == true }

    /** The 6-digit code, or null. This is what the receiver hands to the WebView. */
    fun extract(body: String, sender: String? = null): String? {
        val text = normalise(body)
        if (text.isEmpty() || !hasKeyword(text)) return null
        hintedCode.find(text)?.groupValues?.get(1)?.let { if (it.length == 6) return it }
        return code6.find(text)?.groupValues?.get(1)
    }

    /**
     * Fallback used only when the 6-digit pass found nothing: a number of 4–6 digits written
     * right after "인증번호". It never guesses a bare short number elsewhere in the message.
     */
    fun extractLoose(body: String, sender: String? = null): String? {
        val text = normalise(body)
        if (text.isEmpty() || !hasKeyword(text)) return null
        return hintedCode.find(text)?.groupValues?.get(1)
    }

    private fun normalise(body: String) = body.replace('\u00A0', ' ').replace('\n', ' ').trim()
}
