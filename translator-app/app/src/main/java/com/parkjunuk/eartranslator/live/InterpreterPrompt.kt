package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ListenLanguage

/**
 * The instruction both engines get. It is one place on purpose: the Gemini setup and the OpenAI
 * session instructions must not drift apart, because the failure they prevent is the same one — a
 * model that starts talking to the other person instead of translating them.
 *
 * 1.0.1 adds the silence rule. Without it the model translated its own Korean playback back into
 * Korean (the speaker fed the phone microphone), and it filled the silence with guidance such as
 * "대기 중입니다" / "기다리는 중", which then went round the loop again.
 *
 * 1.0.2 adds [ASSISTANT], the AI 비서 mode: there the model is not an interpreter at all, so the
 * Korean-silence rule is the one thing that must *not* apply. The two instructions are kept in
 * this one object so the Gemini and OpenAI setups still cannot drift apart.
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
            "speaker - or is not meaningful speech in Japanese, English, Mandarin Chinese or " +
            "Filipino, do not translate, do not reply and stay completely silent: no text, no audio. " +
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

    /**
     * The AI 비서 instruction: the same live session, answering me instead of translating someone.
     * Korean is the conversation here, so nothing tells the model to stay silent on it; what stays
     * is the no-filler rule, because an assistant that announces itself is noise in the ear.
     *
     * 1.0.3 adds the real-time rule: the model used to answer "실시간 데이터베이스 접근 권한이 없어
     * 알려줄 수가 없다" for weather, news, exchange rates and prices. The search tool is now attached
     * to the session, and this sentence is what makes the model actually call it.
     */
    const val ASSISTANT =
        "You are a helpful, smart Korean voice AI assistant. Answer the user's questions " +
            "concisely and naturally in Korean, the way a friendly secretary talks out loud." +
            " Understand the question and answer it; never translate and never repeat the user's " +
            "words back. If the user speaks Japanese, English, Mandarin Chinese or Filipino, " +
            "understand it and still answer in Korean. Keep an answer to two or three spoken " +
            "sentences unless the user asks for more detail. Never announce that you are " +
            "listening, waiting or ready; if there is nothing to answer, stay silent. " +
            "For anything that changes with time - weather, today's date or time, news, exchange " +
            "rates, stock prices, prices, opening hours, schedules or anything happening now - " +
            "you MUST call the search tool and answer from the latest results it returns. " +
            "Never say you cannot access real-time data, and never answer such a question from " +
            "memory alone."

    /** What the instruction adds for one language choice; the strict rule itself never changes. */
    fun languageRule(listen: ListenLanguage): String = when (listen) {
        ListenLanguage.AUTO ->
            "The speaker may use Japanese, English, Mandarin Chinese or Filipino (Tagalog). " +
                "Identify the language yourself and translate it into Korean."
        ListenLanguage.JAPANESE -> "The speaker speaks Japanese. Translate Japanese into Korean."
        ListenLanguage.ENGLISH -> "The speaker speaks English. Translate English into Korean."
        ListenLanguage.CHINESE ->
            "The speaker speaks Mandarin Chinese. Translate Mandarin Chinese into Korean."
        ListenLanguage.FILIPINO ->
            "The speaker speaks Filipino (Tagalog). Translate Filipino into Korean."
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

    /** The instruction for the mode the main screen is in; the interpreter rule is unchanged. */
    fun systemInstruction(mode: AssistantMode, listen: ListenLanguage): String =
        if (mode == AssistantMode.ASSISTANT) ASSISTANT else systemInstruction(listen)
}
