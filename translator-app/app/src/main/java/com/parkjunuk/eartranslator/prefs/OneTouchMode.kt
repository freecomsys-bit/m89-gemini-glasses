package com.parkjunuk.eartranslator.prefs

/**
 * The three one-touch modes of the 🤖 AI 비서 photo cards, copied from `M89 비서`'s AI 대화 screen
 * so the two apps answer about a photo the same way.
 *
 * The mode decides two different prompts:
 *  - [imagePrompt] is the short question sent with the photo into the running live session
 *    (📸 지금 보는 것 물어보기), which answers by voice as fast as it can.
 *  - [analysisPrompt] is the instruction sent with the photo to the precise REST vision model
 *    (🔍 정밀 사진 분석), which reads every character and price carefully and returns text.
 *
 * Neither prompt names the smart glasses: in this app the picture comes from the phone's own back
 * camera, which is why it is far sharper than the glasses' 320×180 frame.
 */
enum class OneTouchMode(val label: String, val emoji: String) {
    GENERAL("일반", "💬"),
    JAPANESE("일본어", "🇯🇵"),
    MENU("메뉴·가격", "📖");

    /** The chip exactly as the brief writes it: emoji, a space, then the short name. */
    val chip: String get() = "$emoji $label"

    /** What 📸 asks the live session together with the photo. Short: it is also spoken. */
    fun imagePrompt(): String = when (this) {
        GENERAL -> "지금 스마트폰 카메라로 본 것을 설명해 줘."
        JAPANESE ->
            "이 사진에 있는 일본어를 읽고 한국어로 번역해 줘. 메뉴나 안내문이면 자연스럽게 통역해 줘."
        MENU -> "이 사진의 메뉴와 가격을 읽고 한국어로 정리해 줘. 뭘 고르면 좋을지도 알려 줘."
    }

    /** What 🔍 asks the precise vision model. Accuracy over conversation speed. */
    fun analysisPrompt(): String = """
        스마트폰 카메라로 방금 찍은 사진이다. 사진에 실제로 보이는 것만 근거로, 한국어로 정확하고 자세하게 답해라.
        - 먼저 한 문장으로 무엇을 보고 있는지 요약한다.
        - 그다음 보이는 글자(메뉴, 가격, 간판, 안내문, 라벨)를 읽은 그대로 옮겨 적는다. 숫자와 단위를 틀리지 않는다.
        - 가격이 있으면 품목과 가격을 짝지어 정리한다. 흐리거나 잘린 글자는 추측하지 말고 "흐려서 읽기 어려움"이라고 적는다.
        - 마지막에 사용자가 바로 쓸 수 있는 핵심 조언을 한두 문장 덧붙인다.
        ${when (this) {
            GENERAL -> ""
            JAPANESE -> "일본어 글은 원문과 한국어 번역을 함께 적는다."
            MENU -> "메뉴판이면 모든 항목과 가격을 빠짐없이 정리하고, 가장 무난한 메뉴 하나를 추천한다."
        }}
    """.trimIndent()
}
