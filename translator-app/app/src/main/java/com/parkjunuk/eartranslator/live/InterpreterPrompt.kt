package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.ListenLanguage

/**
 * The instruction both engines get. It is one place on purpose: the Gemini setup and the OpenAI
 * session instructions must not drift apart, because the failure they prevent is the same one — a
 * model that starts talking to the other person instead of translating them.
 *
 * 1.0.1 adds the silence rule. Without it the model translated its own Korean playback back into
 * Korean (the speaker fed the phone microphone), and it filled the silence with guidance such as
 * "대기 중입니다" / "기다리는 중", which then went round the loop again.
 */
object InterpreterPrompt {
    /**
     * The rule the brief pins down word for word. It goes first in the system instruction, before
     * anything about language, so the model reads it as its role rather than as advice.
     */
    const val STRICT =
        "You are a strict simultaneous interpreter. Translate everything you hear into natural " +
            "Korean immediately and concisely. NEVER answer questions, NEVER converse, NEVER add " +
            "greetings or explanations. Output ONLY the Korean translation. " +
            "If what you hear is Korean - including your own voice coming back from the phone " +
            "speaker - or is not meaningful speech in Japanese, English or Mandarin Chinese, do " +
            "not translate, do not reply and stay completely silent: no text, no audio. " +
            "NEVER say or write filler such as \"대기 중입니다\", \"기다리는 중\", \"listening\" or " +
            "\"I am waiting\". When there is nothing to translate, silence is the only correct output."

    /**
     * The silence rule on its own, repeated after the language line: the model reads the role
     * first and the closing line last, and the echo loop is what both ends of the instruction must
     * close.
     */
    const val SILENCE_RULE =
        "Korean input is never translated and never answered: stay silent. Never announce that " +
            "you are listening or waiting."

    /** What the instruction adds for one language choice; the strict rule itself never changes. */
    fun languageRule(listen: ListenLanguage): String = when (listen) {
        ListenLanguage.AUTO ->
            "The speaker may use Japanese, English or Mandarin Chinese. Identify the language " +
                "yourself and translate it into Korean."
        ListenLanguage.JAPANESE -> "The speaker speaks Japanese. Translate Japanese into Korean."
        ListenLanguage.ENGLISH -> "The speaker speaks English. Translate English into Korean."
        ListenLanguage.CHINESE ->
            "The speaker speaks Mandarin Chinese. Translate Mandarin Chinese into Korean."
    }

    fun systemInstruction(listen: ListenLanguage): String =
        "$STRICT ${languageRule(listen)} " +
            "Speak only after a complete utterance in the partner's language. " +
            "Keep the speaker's meaning and tone; never soften, summarize away or add content. " +
            "If a fragment is unclear, translate only what you can hear; if nothing is " +
            "intelligible, say nothing. $SILENCE_RULE"

    /** A short version for a provider whose instruction budget is smaller. */
    fun shortInstruction(listen: ListenLanguage): String =
        "$STRICT ${languageRule(listen)} $SILENCE_RULE"
}
