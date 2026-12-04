package com.parkjunuk.eartranslator.live

import org.json.JSONObject

/**
 * What the user is told when Gemini has no capacity left, in one place.
 *
 * Before 1.0.11 every Gemini path invented its own sentence for a 429 — the one-shot translator
 * said "요청 한도를 넘었습니다. 잠시 뒤 다시 시도하세요.", the photo analyzer said the same thing with
 * "(HTTP 429)", and the live socket either walked its setup ladder or reconnected six times before
 * giving up with a socket code. None of that told the user the thing that matters: the free daily
 * allowance is used up, it comes back at 5 p.m. here, and a paid key or OpenAI is the way to keep
 * talking now.
 *
 * The formatter is pure Kotlin (JSON parsing only) so the unit tests can pin every wording. Both
 * messages carry the same three facts — 용량을 다 씀 / 오후 5시에 초기화 / 유료 키 또는 OpenAI 전환 —
 * and the first one is deliberately worded for a paid key too: a billing quota can be exhausted on
 * a paid key, so it says "사용 한도를 모두 썼거나 무료 용량이 소진되었습니다" instead of assuming the
 * free tier.
 */
object GeminiErrorFormatter {
    /**
     * Out of capacity: the daily allowance (or a paid key's own quota) is gone. The free tier
     * resets at Pacific midnight, which is 5 p.m. in Korea.
     */
    const val QUOTA_EXHAUSTED =
        "Gemini 사용 한도를 모두 썼거나 무료 용량이 소진되었습니다.\n" +
            "무료 키는 오후 5시(태평양 자정)에 초기화됩니다. " +
            "바로 쓰시려면 설정에서 유료 키로 바꾸거나 OpenAI로 전환해 주세요."

    /** A per-minute rate limit: the allowance is not gone, the request came too soon. */
    const val RATE_LIMITED = "요청이 너무 빠릅니다. 잠시(10~30초) 뒤에 다시 시도해 주세요."

    /** Which of the two sentences a failure deserves; [NONE] is not a capacity problem at all. */
    enum class Kind { NONE, EXHAUSTED, PER_MINUTE }

    /**
     * Words that only appear when Google refuses for capacity. `exceeded`/`limit` alone are left
     * out on purpose: a 400 saying the prompt "exceeds the maximum" is a bad request, not a quota.
     */
    private val QUOTA_WORDS = listOf(
        "resource_exhausted",
        "resource exhausted",
        "quota",
        "rate limit",
        "ratelimit",
        "too many requests",
        "exhausted",
    )

    /**
     * A per-minute quota names itself "per minute" / "perminute" / "RPM" / "TPM" in Google's
     * message (`GenerateContentRequestsPerMinutePerProjectPerUserPerModel-FreeTier`). A per-day
     * message names "per day" instead, and anything else without one of these is treated as an
     * exhausted allowance.
     */
    private val PER_MINUTE_WORDS = listOf(
        "perminute",
        "per_minute",
        "per-minute",
        "per minute",
        "requests per minute",
        "tokens per minute",
        "rpm",
        "tpm",
    )

    /**
     * Classifies one refusal.
     *
     * [code] is the HTTP status of a REST call, the `code` of a Live `error` frame, or the
     * WebSocket close code (1011/1008) — 429 counts on its own, and the Live codes count only when
     * [detail] says quota, because a bare 1008 is just as often a bad setup or a policy refusal.
     */
    fun kindOf(code: Int, detail: String?): Kind {
        val text = detail.orEmpty().lowercase()
        val capacity = code == 429 || QUOTA_WORDS.any { text.contains(it) }
        if (!capacity) return Kind.NONE
        return if (PER_MINUTE_WORDS.any { text.contains(it) }) Kind.PER_MINUTE else Kind.EXHAUSTED
    }

    /** The sentence for [kind], or `null` when there is nothing special to say. */
    fun message(kind: Kind): String? = when (kind) {
        Kind.EXHAUSTED -> QUOTA_EXHAUSTED
        Kind.PER_MINUTE -> RATE_LIMITED
        Kind.NONE -> null
    }

    /** The sentence for a refusal, or `null` when this is not a capacity problem. */
    fun quotaMessage(code: Int, detail: String? = null): String? = message(kindOf(code, detail))

    /**
     * `"code": 429` of a Google error body (`{"error":{"code":429,...}}`), or 0 when there is none.
     * The Live error frame and the REST error body share this shape.
     */
    fun codeIn(raw: String?): Int = runCatching {
        JSONObject(raw.orEmpty()).optJSONObject("error")?.optInt("code") ?: 0
    }.getOrDefault(0)
}
