package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.ListenLanguage

/**
 * The instruction both engines get. It is one place on purpose: the Gemini setup and the OpenAI
 * session instructions must not drift apart, because the failure they prevent is the same one — a
 * model that starts talking to the other person instead of translating them.
 */
object InterpreterPrompt {
    /**
     * The rule the brief pins down word for word. It goes first in the system instruction, before
     * anything about language, so the model reads it as its role rather than as advice.
     */
    const val STRICT =
        "You are a strict simultaneous interpreter. Translate everything you hear into natural " +
            "Korean immediately and concisely. NEVER answer questions, NEVER converse, NEVER add " +
            "greetings or explanations. Output ONLY the Korean translation."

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
            "If the speech is already Korean, output it unchanged. " +
            "Keep the speaker's meaning and tone; never soften, summarize away or add content. " +
            "If a fragment is unclear, translate only what you can hear."

    /** A short version for a provider whose instruction budget is smaller. */
    fun shortInstruction(listen: ListenLanguage): String =
        "$STRICT ${languageRule(listen)}"
}
