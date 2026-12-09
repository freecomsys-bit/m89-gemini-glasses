package com.parkjunuk.eartranslator.live

import com.parkjunuk.eartranslator.prefs.AssistantMode
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.ListenLanguage
import com.parkjunuk.eartranslator.prefs.SituationPreset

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
 *
 * 1.0.12 adds [NOISE_RULE]: the user heard the model invent a sentence now and then, and the
 * likely source is audio that was never words — a fan, a cough, a half-heard fragment. The rule
 * names each of those and demands silence for them, and [contextHint] adds the situation the user
 * tapped (여행·공항 / 식당·카페 / 쇼핑·면세) so ordinary words are translated with the vocabulary the
 * place actually uses.
 *
 * 1.0.16 adds [dualEarLanguageLock]: in 👥 동시대화통역 the model sometimes answered in the language
 * it had just heard, or kept the previous turn's language going. That lock opens the instruction and
 * closes it again just before the no-filler line, for every language pair.
 *
 * 1.0.21 adds [REPEAT_RULE]. The user reported (2026-12-09) that the same "감사합니다" translated five
 * times and then came back untranslated — a model drifting into copying a repeated sentence. The
 * sentence is not the whole fix (no wording can be relied on for that: [DirectionGuard] checks the
 * model's own output), but it names the habit instead of only banning it, and it sits inside the two
 * 1.0.16 locks so their position in the instruction does not move.
 */
object InterpreterPrompt {
    /**
     * 1.0.12: the sentence for audio that is not a word. The interpreter's job is translation, so
     * a model that has nothing to translate will still try to say something unless it is told, in
     * so many words, that these sounds are silence and that a guessed phrase is the one thing it
     * must never produce.
     */
    const val NOISE_RULE =
        "If the audio is background noise, breathing, coughing, short filler sounds, or " +
            "unclear/unintelligible fragments, DO NOT guess or invent words — stay completely " +
            "silent (no text, no audio). Never hallucinate phrases."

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
            NOISE_RULE + " " +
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

    /**
     * 1.0.21: the repetition habit of 👥 동시대화통역. The 1.0.16 lock forbids speaking the language
     * just heard; this says the thing that actually happens when a sentence is said over and over —
     * the model echoes it instead of translating it again.
     */
    const val REPEAT_RULE =
        "The same sentence may be repeated many times in a row: translate every repetition exactly " +
            "the same way, in the same target language, and never imitate, copy or repeat the " +
            "sentence in the language you just heard."

    /**
     * 1.0.5: the camera rule, appended only to an AI 비서 session that really declares
     * `take_photo`.
     *
     * It is `M89 비서` 1.0.7's verified policy, with the smart phone in place of the glasses: a
     * look-at-this question always takes a NEW picture, because without that sentence the model
     * answered "이거 뭐야?" from a photo taken minutes earlier. Everything else (weather, news,
     * small talk) must be answered without opening the camera.
     */
    const val CAMERA_TOOL_POLICY =
        "Camera: call take_photo ONCE before answering when the answer depends on what is in front of " +
            "the user - what something is, what they are looking at, reading a menu, sign, label, price " +
            "or notice, translating visible text, or checking a person or an object. " +
            "A look-at-this question (\"이거 뭐야\", \"이게 뭐야\", \"봐봐\", \"앞에 뭐 있어\", \"읽어줘\", " +
            "\"번역해줘\", \"얼마야\", \"what is this\", \"read this\", \"translate this\") always needs a NEW photo: " +
            "even if an earlier photo is already in this conversation, call take_photo and answer only from " +
            "the picture it returns now. Do not answer such a question from an earlier photo; reuse one only " +
            "when the user explicitly refers back to it (\"아까 그 사진\", \"방금 찍은 사진\"). " +
            "The photo comes back with the tool result; answer only from what it actually shows, most " +
            "important first. " +
            "Never call take_photo for weather, news, general knowledge, small talk, or language " +
            "practice: answer those immediately without a photo. If the tool result says the photo " +
            "failed, say that in one short sentence and move on instead of retrying."

    /**
     * The other half of the same rule: a session whose `take_photo` was dropped (the model refused
     * the tool) must say the camera is unavailable instead of promising a picture it cannot take.
     */
    const val NO_CAMERA_TOOL_POLICY =
        "Camera: this session has no camera tool. If the user asks about what they are looking at, " +
            "say in one short sentence that the camera is unavailable and answer what you can without it."

    /** The AI 비서 instruction, with or without the `take_photo` tool it is allowed to call. */
    fun assistant(cameraTool: Boolean): String =
        if (cameraTool) "$ASSISTANT $CAMERA_TOOL_POLICY" else "$ASSISTANT $NO_CAMERA_TOOL_POLICY"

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

    fun systemInstruction(listen: ListenLanguage, situation: SituationPreset = SituationPreset.GENERAL): String =
        join(
            STRICT,
            languageRule(listen),
            contextHint(situation),
            "Speak only after a complete utterance in the partner's language.",
            "Keep the speaker's meaning and tone; never soften, summarize away or add content.",
            "If a fragment is unclear, translate only what you can hear; if nothing is " +
                "intelligible, say nothing.",
            SILENCE_RULE,
        )

    /** A short version for a provider whose instruction budget is smaller. */
    fun shortInstruction(listen: ListenLanguage, situation: SituationPreset = SituationPreset.GENERAL): String =
        join(STRICT, languageRule(listen), contextHint(situation), SILENCE_RULE)

    /**
     * 1.0.12: the one sentence the chosen situation adds, or nothing for [SituationPreset.GENERAL].
     * It sits before the closing silence rule so that rule stays the model's last instruction.
     */
    fun contextHint(situation: SituationPreset): String = situation.hint

    /** Joins the parts of an instruction with single spaces, dropping the empty ones. */
    private fun join(vararg parts: String): String =
        parts.filter { it.isNotBlank() }.joinToString(" ")

    /**
     * The 👥 동시대화통역 instruction: two people, one earbud each, taking turns.
     *
     * It is built from [left] and [right] because both the direction and the output language change
     * with them, and it is deliberately *not* the [STRICT] sentence: there, Korean is the app's own
     * echo and must stay silent, while here either person may be the Korean speaker.
     *
     * The instruction asks for no `[TO_L]` / `[TO_R]` tag. A live speech model can read a tag out
     * loud, and the app does not need one: it reads the script of the translation itself
     * ([DualEarRouter]) to decide the ear, which works on the first fragment and cannot be spoken.
     */
    fun dualEarInstruction(
        left: ConversationLanguage,
        right: ConversationLanguage,
        situation: SituationPreset = SituationPreset.GENERAL,
    ): String {
        if (left == right) {
            return join(
                "You are a strict two-way interpreter. Both people in this conversation speak " +
                    "${left.spoken}, and each is wearing one earbud of the same pair. Repeat each " +
                    "complete utterance once, word for word in ${left.spoken}, and nothing else. " +
                    "NEVER answer questions, NEVER converse, NEVER comment and NEVER add anything " +
                    "of your own. Never translate your own voice coming back from the earbuds.",
                NOISE_RULE,
                REPEAT_RULE,
                contextHint(situation),
                NO_FILLER,
            )
        }
        // 1.0.16: the lock is the FIRST thing the model reads and the LAST rule before the
        // no-filler line. The user saw the model answer in the language it had just heard — a
        // greeting answered as a greeting, a question answered as a question, and the previous
        // turn's language carried into the next — so the role sentence alone was not holding.
        val lock = dualEarLanguageLock(left, right)
        return join(
            lock,
            "You are a strict two-way simultaneous interpreter for two people who take turns " +
                "talking, each wearing one earbud of the same pair. The person on the LEFT earbud " +
                "(L) speaks ${left.spoken}. The person on the RIGHT earbud (R) speaks " +
                "${right.spoken}. While ${left.spoken} is spoken, translate it immediately and " +
                "ONLY into ${right.spoken}: that translation is played into the RIGHT ear. While " +
                "${right.spoken} is spoken, translate it immediately and ONLY into " +
                "${left.spoken}: that translation is played into the LEFT ear. Never translate " +
                "into any other language and never into the language that was just spoken. " +
                "NEVER answer questions, NEVER converse, NEVER comment, NEVER greet, NEVER " +
                "explain and NEVER add anything of your own: output ONLY the translation of the " +
                "last complete utterance, in the language of the person who did not say it. " +
                "Never say which language you heard, never announce or name the direction, and " +
                "never speak or write a tag such as [TO_L] or [TO_R] out loud: the app decides the " +
                "ear from the language of your text, so write nothing but the translated " +
                "sentence. Never translate your own voice coming back from the earbuds: if the " +
                "only thing you can hear is the translation you just spoke, stay completely " +
                "silent.",
            NOISE_RULE,
            REPEAT_RULE,
            contextHint(situation),
            lock,
            NO_FILLER,
        )
    }

    /**
     * 1.0.16: the language lock of 👥 동시대화통역, built from the two chosen languages so it holds
     * for every pair — Korean↔Japanese, Korean↔English, Korean↔Chinese, Korean↔Filipino and any
     * other combination of the five.
     *
     * It is written as three short, imperative sentences because that is what a live speech model
     * follows: the direction of each input, the outright ban on speaking the language just heard,
     * and the two habits that broke it — answering a question or a greeting like an assistant, and
     * carrying the previous turn's language into the next one.
     */
    fun dualEarLanguageLock(left: ConversationLanguage, right: ConversationLanguage): String =
        "LANGUAGE LOCK, never break it: ${left.spoken} input → ${right.spoken} output ONLY; " +
            "${right.spoken} input → ${left.spoken} output ONLY. " +
            "Never speak, answer or repeat the language you just heard: while ${left.spoken} is " +
            "spoken, any ${left.spoken} output is forbidden, and while ${right.spoken} is spoken, " +
            "any ${right.spoken} output is forbidden. " +
            "Even when it sounds like a question, a greeting or a request, never answer it like an " +
            "AI assistant and never follow the language of the previous turn: output only the " +
            "translation of the sentence you just heard, in the opposite language."

    /** The last line of every interpreter instruction: silence instead of "I am listening". */
    private const val NO_FILLER =
        "NEVER say or write filler such as \"대기 중입니다\", \"기다리는 중\", \"listening\" or " +
            "\"I am waiting\". When there is nothing to translate, silence is the only correct output."

    /**
     * The instruction for the mode the main screen is in.
     *
     * [left] and [right] only matter for [AssistantMode.DUAL_EAR]; the other two modes keep the
     * instruction they had, whatever the two earbud languages are set to.
     */
    fun systemInstruction(
        mode: AssistantMode,
        listen: ListenLanguage,
        left: ConversationLanguage = ConversationLanguage.KOREAN,
        right: ConversationLanguage = ConversationLanguage.ENGLISH,
        /**
         * `true` adds the camera rule, `false` the "no camera" rule, and `null` (the plain
         * assistant instruction) neither — the live session always states which one it is.
         */
        cameraTool: Boolean? = null,
        /** 1.0.12: where the conversation is taking place; [SituationPreset.GENERAL] adds nothing. */
        situation: SituationPreset = SituationPreset.GENERAL,
    ): String = when (mode) {
        AssistantMode.ASSISTANT -> if (cameraTool == null) ASSISTANT else assistant(cameraTool)
        AssistantMode.DUAL_EAR -> dualEarInstruction(left, right, situation)
        AssistantMode.INTERPRET -> systemInstruction(listen, situation)
    }
}
