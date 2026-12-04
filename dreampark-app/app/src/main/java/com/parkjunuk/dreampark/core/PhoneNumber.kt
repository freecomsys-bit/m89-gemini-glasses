package com.parkjunuk.dreampark.core

/** The site wants the phone number in three boxes (3-4-4). */
data class PhoneParts(val first: String, val middle: String, val last: String) {
    val joined: String get() = first + middle + last
    val dashed: String get() = "$first-$middle-$last"
}

object PhoneNumber {

    fun digits(input: String): String = input.filter { it.isDigit() }

    /** A Korean mobile number as the three boxes the site shows, or null when it is not one. */
    fun parts(input: String): PhoneParts? {
        val d = digits(input)
        return when {
            d.length == 11 && d.startsWith("01") ->
                PhoneParts(d.substring(0, 3), d.substring(3, 7), d.substring(7))
            d.length == 10 && d.startsWith("01") ->
                PhoneParts(d.substring(0, 3), d.substring(3, 6), d.substring(6))
            else -> null
        }
    }

    fun dashed(input: String): String = parts(input)?.dashed ?: digits(input)
}
