package com.parkjunuk.eartranslator.live

/**
 * Which tools an AI 비서 session declares.
 *
 * 1.0.3 sent Google Search only. 1.0.5 adds `take_photo`, and the two do not always travel
 * together: a key or model that refuses `googleSearch` and `functionDeclarations` in one setup must
 * still give the user an assistant, so the session walks this order — both, then the camera alone
 * (the feature this update is about), then the search alone (1.0.3's behaviour), then neither.
 */
enum class ToolProfile(val search: Boolean, val camera: Boolean) {
    SEARCH_AND_CAMERA(true, true),
    CAMERA_ONLY(false, true),
    SEARCH_ONLY(true, false),
    NONE(false, false),
}
