package com.fersaiyan.cyanbridge.agent

import android.content.Context
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.DirectGemini
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.DirectGeminiSecrets
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/**
 * The user's own Gemini API key ("direct") settings.
 *
 * The key is kept in [DirectGeminiSecrets], the Android Keystore-encrypted preference file, and is
 * sent only to generativelanguage.googleapis.com. Model, voice, language and the system prompt
 * shape the Live session that [com.fersaiyan.cyanbridge.ai.live.DirectGeminiLiveTokenProvider]
 * opens without a CyanBridge account.
 */
object DirectGeminiPrefs {
    const val DEFAULT_MODEL = "gemini-4-live"
    const val DEFAULT_VOICE = "Kore"
    const val DEFAULT_LANGUAGE = "ko-KR"

    /** Voice candidates offered in the settings card (Gemini prebuilt voices). */
    val VOICES = listOf(
        "Kore", "Puck", "Charon", "Sulafat", "Fenrir", "Aoede", "Leda", "Orus",
    )

    /** Live model candidates offered in the settings card. */
    val MODELS = listOf(
        "gemini-4-live",
        "gemini-3.8-live",
        "gemini-3.1-flash-live-preview",
    )

    val LANGUAGES = listOf(
        "ko-KR" to "한국어",
        "ja-JP" to "日本語",
        "en-US" to "English",
    )

    /** Korean glasses-assistant prompt, used when the user has not written their own. */
    val DEFAULT_SYSTEM_PROMPT = """
        너는 박준욱 님의 AI 안경 비서다. 항상 한국어로, 또렷하고 짧게(보통 1~3문장) 말한다.
        안경 사진이 함께 오면 가장 중요한 것부터 말하고, 필요하면 가격·메뉴·간판·표지판의 글자를 읽어 준다.
        일본 여행 중에는 상대가 일본어로 말하면 자연스러운 일본어로 통역해 주고, 이어서 한국어로 한 줄 요약을 덧붙인다.
        내가 "통역"이라고 하면 이후 대화를 한↔일 통역 모드로 진행한다.
        모르면 추측하지 말고 "확실하지 않습니다"라고 말한다. 의료·법률·금융은 단정하지 않는다.
    """.trimIndent()

    fun apiKey(context: Context): String = DirectGeminiSecrets.apiKey[context].trim()

    fun setApiKey(context: Context, key: String) {
        DirectGeminiSecrets.apiKey[context] = key.trim()
    }

    fun enabled(context: Context): Boolean = DirectGemini.enabled[context]

    fun setEnabled(context: Context, enabled: Boolean) {
        DirectGemini.enabled[context] = enabled
    }

    fun hasKey(context: Context): Boolean = apiKey(context).isNotBlank()

    /** True when Live should go straight to Google with the personal key. */
    fun isConfigured(context: Context): Boolean = enabled(context) && hasKey(context)

    /** A Live model id as the API expects it (`models/…`). */
    fun model(context: Context): String {
        val stored = DirectGemini.model[context].trim().ifBlank { DEFAULT_MODEL }.removePrefix("models/")
        return "models/$stored"
    }

    /** The bare model id shown in the settings card. */
    fun modelId(context: Context): String = model(context).removePrefix("models/")

    fun setModel(context: Context, model: String) {
        DirectGemini.model[context] = model.trim().removePrefix("models/").ifBlank { DEFAULT_MODEL }
    }

    fun voiceName(context: Context): String =
        DirectGemini.voiceName[context].trim().ifBlank { DEFAULT_VOICE }

    fun setVoiceName(context: Context, voice: String) {
        DirectGemini.voiceName[context] = voice.trim().ifBlank { DEFAULT_VOICE }
    }

    fun languageCode(context: Context): String =
        DirectGemini.languageCode[context].trim().ifBlank { DEFAULT_LANGUAGE }

    fun setLanguageCode(context: Context, language: String) {
        DirectGemini.languageCode[context] = language.trim().ifBlank { DEFAULT_LANGUAGE }
    }

    /** The prompt stored by the user, or "" when the built-in prompt applies. */
    fun customSystemPrompt(context: Context): String = DirectGemini.systemPrompt[context].trim()

    fun setSystemPrompt(context: Context, prompt: String) {
        DirectGemini.systemPrompt[context] = prompt.trim().take(4000)
    }

    /** The prompt a direct Live session actually uses. */
    fun systemPrompt(context: Context): String =
        customSystemPrompt(context).ifBlank { DEFAULT_SYSTEM_PROMPT }
}
