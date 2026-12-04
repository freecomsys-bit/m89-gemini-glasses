package com.parkjunuk.eartranslator.prefs

/**
 * Where the conversation is taking place, told to the model once per situation.
 *
 * The strict interpreter instruction keeps the model from inventing a sentence, but it cannot know
 * that "캐리어" at an airport counter means a checked bag rather than a suitcase, or that "포장" is
 * the shopping word for a box, not a parcel counter. Each preset adds one English sentence of
 * context to the instruction, and the model chooses the words that situation actually uses —
 * without ever guessing a word that was not heard.
 *
 * [GENERAL] is the default and adds nothing at all: an interpreter that was upgraded must behave
 * exactly as it did until the user taps something.
 *
 * The Korean wording ([koHint]) is for "내 말 통역하기", whose one-shot request is written in
 * Korean like the rest of that prompt.
 */
enum class SituationPreset(
    /** The full name the settings sheet shows: 여행·공항. */
    val label: String,
    /** The one- or two-syllable name the main screen's chip row shows: 여행. */
    val short: String,
    val emoji: String,
    /** The English context sentence the live sessions get; empty for [GENERAL]. */
    val hint: String,
    /** The same context in Korean, for the one-shot translation; empty for [GENERAL]. */
    val koHint: String,
) {
    GENERAL(
        label = "일반",
        short = "일반",
        emoji = "💬",
        hint = "",
        koHint = "",
    ),

    TRAVEL(
        label = "여행·공항",
        short = "여행",
        emoji = "✈️",
        hint = "Context: travel and the airport - immigration, check-in, baggage, transport and " +
            "asking for directions. Prefer the words a traveller and airport staff actually use, " +
            "and still translate only what was said: never add a detail the speaker did not say.",
        koHint = "상황: 여행·공항(입국·수속·체크인·수하물·교통·길 묻기). " +
            "이 상황에서 실제로 쓰는 표현을 고르되 들리지 않은 내용은 덧붙이지 않는다.",
    ),

    RESTAURANT(
        label = "식당·카페",
        short = "식당",
        emoji = "🍽️",
        hint = "Context: a restaurant or cafe - ordering, the menu, paying, allergies and seating. " +
            "Prefer natural restaurant vocabulary, and still translate only what was said: never " +
            "guess a dish, a price or a request that was not heard.",
        koHint = "상황: 식당·카페(주문·메뉴·계산·알레르기·좌석). " +
            "이 상황에서 실제로 쓰는 표현을 고르되 들리지 않은 내용은 덧붙이지 않는다.",
    ),

    SHOPPING(
        label = "쇼핑·면세",
        short = "쇼핑",
        emoji = "🛍️",
        hint = "Context: shopping and duty free - price, size, tax refund, payment and gift " +
            "wrapping. Prefer natural shopping vocabulary, and still translate only what was said: " +
            "never guess a number, a size or a request that was not heard.",
        koHint = "상황: 쇼핑·면세(가격·사이즈·면세·결제·포장). " +
            "이 상황에서 실제로 쓰는 표현을 고르되 들리지 않은 내용은 덧붙이지 않는다.",
    ),
    ;

    /** The main screen's chip: "✈️ 여행". Short on purpose: four of them share one row. */
    val chip: String get() = "$emoji $short"

    /** The settings sheet's chip, where the full name has room: "✈️ 여행·공항". */
    val fullChip: String get() = "$emoji $label"
}
