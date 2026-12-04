package com.parkjunuk.dreampark.core

/** Reads the held points out of the 포인트조회 page ("... 보유하신 포인트 는 20P 입니다."). */
object PointText {

    private val held = Regex(
        "보유\\s*(?:하신)?\\s*포인트\\s*는?\\s*([0-9][0-9,]*)\\s*P",
        RegexOption.IGNORE_CASE
    )
    private val any = Regex("포인트[^0-9]{0,12}([0-9][0-9,]*)\\s*P", RegexOption.IGNORE_CASE)

    fun parse(text: String): Int? {
        val flat = text.replace('\u00A0', ' ').replace('\n', ' ')
        val match = held.find(flat) ?: any.find(flat) ?: return null
        return match.groupValues[1].replace(",", "").toIntOrNull()
    }
}
