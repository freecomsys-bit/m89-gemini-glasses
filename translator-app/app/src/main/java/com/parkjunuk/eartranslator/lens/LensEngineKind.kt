package com.parkjunuk.eartranslator.lens

import com.google.mlkit.common.MlKitException

/**
 * How the lens translates a frame.
 *
 * 1.0.19 makes the choice a setting, because the on-device ML Kit model is not the same translator
 * as Google Translate's camera: its Korean is serviceable but flatter. [GEMINI] sends the frame's
 * boxes to the Gemini key the app already holds (the same fast flash-lite chain the interpreter
 * uses) and comes back with a Korean array in the same order — the quality the user asked for —
 * while [FAST] stays the offline fallback and the first thing drawn on screen.
 *
 * [GOOGLE] (Cloud Translation v2) is shown but not selectable yet: the user chose to judge Gemini
 * on its own first and connect a billing account later, so its key field is kept and no call is
 * made from the screen.
 */
enum class LensEngineKind(
    val label: String,
    val short: String,
    val description: String,
    val selectable: Boolean = true,
) {
    GEMINI(
        label = "🤖 Gemini",
        short = "Gemini",
        description = "사진의 글자를 Gemini가 문장으로 번역 — 구글 번역과 가장 비슷한 품질. 이미 저장된 Gemini 키를 씁니다.",
    ),
    FAST(
        label = "⚡ 빠른 번역",
        short = "빠른 번역",
        description = "휴대폰 안에서 번역합니다(ML Kit). 오프라인에서도 되고, 처음 한 번만 약 30MB 모델을 내려받습니다.",
    ),
    GOOGLE(
        label = "🌐 구글 번역",
        short = "구글 번역",
        description = "Google Cloud Translation — 결제 계정 연결이 필요해 다음 단계로 미뤄 두었습니다.",
        selectable = false,
    ),
    ;

    val chip: String get() = label

    companion object {
        /** Gemini first: the user asked to judge its quality before connecting a Cloud account. */
        val DEFAULT = GEMINI

        fun fromName(name: String?): LensEngineKind =
            entries.firstOrNull { it.name == name } ?: DEFAULT

        /** The three chips, in the order the lens screen shows them. */
        val CHIPS: List<LensEngineKind> = listOf(GEMINI, FAST, GOOGLE)
    }
}

/**
 * What the 🌐/⚡ translation model on the phone is doing, in words the screen can draw as a card.
 *
 * 1.0.17 hid this behind one endless sentence: the download was started, its failure never shown,
 * and the lens sat on "내려받는 중" forever. The phases here are reported as they happen (a model
 * already on the phone is [READY] in a few milliseconds), a failure carries the exception's own
 * code and message, and [canRetry] is what puts the 다시 시도 button on screen.
 */
data class LensModelState(
    val phase: Phase,
    val message: String,
    val detail: String? = null,
    val canRetry: Boolean = false,
) {
    enum class Phase { IDLE, CHECKING, DOWNLOADING, READY, FAILED }

    val busy: Boolean get() = phase == Phase.CHECKING || phase == Phase.DOWNLOADING

    val failed: Boolean get() = phase == Phase.FAILED

    companion object {
        val IDLE = LensModelState(Phase.IDLE, "")

        fun checking(wifiOnly: Boolean): LensModelState = LensModelState(
            phase = Phase.CHECKING,
            message = "번역 모델 확인 중…",
        )

        fun downloading(wifiOnly: Boolean): LensModelState = LensModelState(
            phase = Phase.DOWNLOADING,
            message = if (wifiOnly) {
                "Wi-Fi를 기다리는 중… (약 30~60MB, 처음 한 번만)"
            } else {
                "한국어 번역 모델 내려받는 중… (약 30~60MB, 처음 한 번만)"
            },
        )

        fun ready(): LensModelState = LensModelState(Phase.READY, "번역 모델 준비 완료")

        /** [detail] already carries the code and message; [message] is the one-line reason. */
        fun failed(detail: String, summary: String, canRetry: Boolean = true): LensModelState =
            LensModelState(
                phase = Phase.FAILED,
                message = "번역 모델을 내려받지 못했습니다 — $summary",
                detail = detail,
                canRetry = canRetry,
            )
    }
}

/**
 * Turns ML Kit's failure into the sentence the traveler can act on, and keeps the exception's code
 * and message beside it: one screenshot then says whether the phone had no network, no Play
 * services or no room, instead of "다시 열어 주세요".
 */
object LensModelFailure {
    fun summary(code: Int, message: String?): String {
        val lower = message?.lowercase().orEmpty()
        return when {
            code == MlKitException.NETWORK_ISSUE || code == 7 ->
                "네트워크가 끊겼거나 내려받기가 차단되었습니다"
            code == MlKitException.NOT_ENOUGH_SPACE || code == 101 ->
                "저장 공간이 부족합니다"
            code == MlKitException.UNAVAILABLE || lower.contains("play services") ->
                "Google Play 서비스를 쓸 수 없습니다"
            code == MlKitException.PERMISSION_DENIED || code == 16 ->
                "이 기기에서 모델 내려받기가 허용되지 않았습니다"
            code == MlKitException.RESOURCE_EXHAUSTED ->
                "잠시 뒤 다시 시도해 주세요 (요청 한도)"
            lower.contains("timeout") || lower.contains("deadline") ->
                "내려받기가 응답하지 않습니다 (시간 초과)"
            lower.contains("cancel") -> "내려받기가 취소되었습니다"
            else -> "알 수 없는 오류입니다"
        }
    }

    /** `실패: 네트워크… (코드 17: …)` — the line the card shows under the reason. */
    fun detail(code: Int, message: String?): String {
        val reason = message?.trim().orEmpty().take(120)
        return "코드 $code" + if (reason.isBlank()) "" else ": $reason"
    }
}

/** The 3-second silence rule: a frame whose translation is still missing says so instead of nothing. */
object LensDelay {
    const val NOTICE_MS = 3_000L
    const val MESSAGE = "번역 지연 — 응답을 기다리는 중입니다 (원문 표시)"
}
