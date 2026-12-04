package com.parkjunuk.m89assistant.prefs

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.parkjunuk.m89assistant.live.TranslateLanguage
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The personal Gemini API key, encrypted with an Android Keystore AES-GCM key before it is written
 * to the app's preferences. The raw key never sits in a plain preference file or in a log.
 */
object SecretStore {
    private const val KEY_ALIAS = "m89_assistant_api_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    fun encrypt(plain: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }.getOrNull()

    fun decrypt(blob: String): String? = runCatching {
        val bytes = Base64.decode(blob, Base64.NO_WRAP)
        if (bytes.size <= IV_BYTES) {
            null
        } else {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES),
            )
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        }
    }.getOrNull()
}

/** The app's settings: personal key, Live model/voice/language, one-touch mode and prompt. */
class AppPrefs private constructor(context: Context) {
    companion object {
        const val DEFAULT_MODEL = "gemini-4-live"
        const val DEFAULT_VOICE = "Kore"
        const val DEFAULT_LANGUAGE = "ko-KR"
        const val DEFAULT_OPENAI_LIVE_MODEL = "gpt-realtime"
        const val DEFAULT_OPENAI_VISION_MODEL = "gpt-4o"
        const val DEFAULT_OPENAI_VOICE = "alloy"
        const val DEFAULT_OPENAI_TRANSCRIBE_MODEL = "gpt-4o-mini-transcribe"

        val MODELS = listOf(
            "gemini-4-live",
            "gemini-3.8-live",
            "gemini-3.1-flash-live-preview",
        )
        val VOICES = listOf("Kore", "Puck", "Charon", "Sulafat", "Fenrir", "Aoede", "Leda", "Orus")
        /** OpenAI realtime models on the GA interface (`/v1/realtime`, no Beta header). */
        val OPENAI_LIVE_MODELS = listOf(
            "gpt-realtime",
            "gpt-realtime-2.1",
            "gpt-realtime-mini",
            "gpt-realtime-2.1-mini",
        )
        /** OpenAI models for photo analysis and text translation. */
        val OPENAI_VISION_MODELS = listOf("gpt-4o", "gpt-4.1", "gpt-4o-mini")
        val OPENAI_VOICES = listOf("alloy", "ash", "coral", "sage", "verse", "shimmer", "marin", "cedar")
        val LANGUAGES = listOf(
            "ko-KR" to "한국어",
            "ja-JP" to "日本語",
            "en-US" to "English",
        )

        val DEFAULT_SYSTEM_PROMPT = """
            너는 박준욱 님의 AI 안경 비서다. 항상 한국어로, 또렷하고 짧게(보통 1~3문장) 말한다.
            안경 사진이 함께 오면 가장 중요한 것부터 말하고, 필요하면 가격·메뉴·간판·표지판의 글자를 그대로 읽어 준다.
            모르면 추측하지 말고 "확실하지 않습니다"라고 말한다. 의료·법률·금융은 단정하지 않는다.
        """.trimIndent()

        @Volatile
        private var instance: AppPrefs? = null

        fun get(context: Context): AppPrefs =
            instance ?: synchronized(this) {
                instance ?: AppPrefs(context.applicationContext).also { instance = it }
            }
    }

    private val prefs = context.getSharedPreferences("m89_assistant", Context.MODE_PRIVATE)

    // Every read is defensive: a preference file that a partial write or an OS upgrade left odd
    // must not throw while a Compose screen is reading it.
    private fun str(key: String): String? = runCatching { prefs.getString(key, null) }.getOrNull()

    private fun flag(key: String, fallback: Boolean): Boolean =
        runCatching { prefs.getBoolean(key, fallback) }.getOrDefault(fallback)

    private fun write(block: android.content.SharedPreferences.Editor.() -> Unit) {
        runCatching { prefs.edit().apply(block).apply() }
    }

    var apiKey: String
        get() = runCatching { str("api_key_enc")?.let(SecretStore::decrypt) }.getOrNull().orEmpty()
        set(value) = write {
            val trimmed = value.trim()
            if (trimmed.isBlank()) {
                remove("api_key_enc")
            } else {
                SecretStore.encrypt(trimmed)?.let { putString("api_key_enc", it) }
            }
        }

    fun hasKey(): Boolean = apiKey.isNotBlank()

    /** Which provider the realtime session, the precise photo analysis and the interpreter use. */
    var aiEngine: AiEngine
        get() = runCatching { AiEngine.valueOf(str("ai_engine") ?: "") }.getOrDefault(AiEngine.GEMINI)
        set(value) = write { putString("ai_engine", value.name) }

    /** The personal OpenAI key, encrypted with the same Android Keystore key as the Gemini key. */
    var openAiApiKey: String
        get() = runCatching { str("openai_key_enc")?.let(SecretStore::decrypt) }.getOrNull().orEmpty()
        set(value) = write {
            val trimmed = value.trim()
            if (trimmed.isBlank()) {
                remove("openai_key_enc")
            } else {
                SecretStore.encrypt(trimmed)?.let { putString("openai_key_enc", it) }
            }
        }

    fun hasOpenAiKey(): Boolean = openAiApiKey.isNotBlank()

    var openAiLiveModel: String
        get() {
            val stored = str("openai_live_model")?.trim().orEmpty()
            // A Beta-era preview name cannot be opened on the GA interface, so a settings value
            // saved by an older version quietly falls back to the GA model.
            if (stored.startsWith("gpt-4o-realtime", true) ||
                stored.startsWith("gpt-4o-mini-realtime", true)
            ) {
                return DEFAULT_OPENAI_LIVE_MODEL
            }
            return stored.ifBlank { DEFAULT_OPENAI_LIVE_MODEL }
        }
        set(value) = write { putString("openai_live_model", value.trim().ifBlank { DEFAULT_OPENAI_LIVE_MODEL }) }

    var openAiVisionModel: String
        get() = str("openai_vision_model")?.takeIf { it.isNotBlank() } ?: DEFAULT_OPENAI_VISION_MODEL
        set(value) = write { putString("openai_vision_model", value.trim().ifBlank { DEFAULT_OPENAI_VISION_MODEL }) }

    var openAiVoice: String
        get() = str("openai_voice")?.takeIf { it.isNotBlank() } ?: DEFAULT_OPENAI_VOICE
        set(value) = write { putString("openai_voice", value.trim().ifBlank { DEFAULT_OPENAI_VOICE }) }

    var openAiTranscribeModel: String
        get() = str("openai_transcribe_model")?.takeIf { it.isNotBlank() } ?: DEFAULT_OPENAI_TRANSCRIBE_MODEL
        set(value) = write {
            putString("openai_transcribe_model", value.trim().ifBlank { DEFAULT_OPENAI_TRANSCRIBE_MODEL })
        }

    /** The key the selected engine actually needs. */
    val activeKey: String
        get() = if (aiEngine == AiEngine.OPENAI) openAiApiKey else apiKey

    fun hasActiveKey(): Boolean = activeKey.isNotBlank()
    var model: String
        get() = str("model")?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL
        set(value) = write { putString("model", value.trim().removePrefix("models/").ifBlank { DEFAULT_MODEL }) }

    var voice: String
        get() = str("voice")?.takeIf { it.isNotBlank() } ?: DEFAULT_VOICE
        set(value) = write { putString("voice", value.trim().ifBlank { DEFAULT_VOICE }) }

    var language: String
        get() = str("language")?.takeIf { it.isNotBlank() } ?: DEFAULT_LANGUAGE
        set(value) = write { putString("language", value.trim().ifBlank { DEFAULT_LANGUAGE }) }

    /** [AssistantMode.name]; the one-touch mode button writes this. */
    var mode: AssistantMode
        get() = runCatching { AssistantMode.valueOf(str("mode") ?: "") }
            .getOrDefault(AssistantMode.GENERAL)
        set(value) = write { putString("mode", value.name) }

    var autoPhotoOnSpeech: Boolean
        get() = flag("auto_photo", false)
        set(value) = write { putBoolean("auto_photo", value) }

    var customPrompt: String
        get() = str("custom_prompt").orEmpty()
        set(value) = write { putString("custom_prompt", value.trim().take(4_000)) }

    /** Partner language of the interpreter tab. */
    var translateLanguage: TranslateLanguage
        get() = runCatching { TranslateLanguage.valueOf(str("translate_lang") ?: "") }
            .getOrDefault(TranslateLanguage.JAPANESE)
        set(value) = write { putString("translate_lang", value.name) }

    var lastPhotoPath: String?
        get() = str("last_photo")
        set(value) = write { putString("last_photo", value) }

    /** The prompt a Live session actually uses: the user's text plus the mode's instruction. */
    fun systemPrompt(): String {
        val base = customPrompt.ifBlank { AppPrefs.DEFAULT_SYSTEM_PROMPT }
        return (base + "\n\n" + mode.instruction()).trim()
    }

    val systemPromptBase: String get() = customPrompt.ifBlank { AppPrefs.DEFAULT_SYSTEM_PROMPT }

}

/** The AI provider the app talks to. Gemini works on its free tier; OpenAI needs a paid key. */
enum class AiEngine(val label: String, val shortLabel: String, val detail: String) {
    GEMINI(
        "Gemini",
        "Gemini (무료 가능)",
        "Google AI Studio 키로 Gemini Live. 무료 등급으로도 실시간 대화·사진·통역을 쓸 수 있습니다.",
    ),
    OPENAI(
        "OpenAI (ChatGPT)",
        "OpenAI (유료 키)",
        "OpenAI API 키로 ChatGPT 실시간 대화. 가장 똑똑하지만 키에 소액 충전이 필요합니다.",
    ),
}

/** The three one-touch modes on the main screen. */
enum class AssistantMode {
    GENERAL,
    TRANSLATE_JA,
    READ_MENU;

    fun label(): String = when (this) {
        GENERAL -> "일반 비서"
        TRANSLATE_JA -> "일본어 통역"
        READ_MENU -> "메뉴·가격 읽기"
    }

    /** Chip-sized name for the one-touch row: it has to fit on one line in a third of the screen. */
    fun shortLabel(): String = when (this) {
        GENERAL -> "일반"
        TRANSLATE_JA -> "일본어"
        READ_MENU -> "메뉴·가격"
    }

    fun emoji(): String = when (this) {
        GENERAL -> "💬"
        TRANSLATE_JA -> "🇯🇵"
        READ_MENU -> "📖"
    }

    fun instruction(): String = when (this) {
        GENERAL -> "지금은 일반 비서 모드다. 사용자의 말에 바로 답한다."
        TRANSLATE_JA -> "지금은 한↔일 통역 모드다. 일본어로 들리면 자연스러운 일본어로 답하고 이어서 한국어로 한 줄 요약을 덧붙인다. 한국어로 들리면 자연스러운 일본어로 통역해 준다."
        READ_MENU -> "지금은 메뉴·가격 읽기 모드다. 사진 속 메뉴와 가격을 위에서부터 빠짐없이 읽고, 한국어로 품목과 가격을 정리해 준다. 추천이 필요하면 가장 무난한 것 하나를 짚어 준다."
    }

    /** Prompt for the precise REST vision model: accuracy over conversation speed. */
    fun analysisPrompt(): String = """
        안경 카메라로 방금 찍은 사진이다. 사진에 실제로 보이는 것만 근거로, 한국어로 정확하고 자세하게 답해라.
        - 먼저 한 문장으로 무엇을 보고 있는지 요약한다.
        - 그다음 보이는 글자(메뉴, 가격, 간판, 안내문, 라벨)를 읽은 그대로 옮겨 적는다. 숫자와 단위를 틀리지 않는다.
        - 가격이 있으면 품목과 가격을 짝지어 정리한다. 흐리거나 잘린 글자는 추측하지 말고 "흐려서 읽기 어려움"이라고 적는다.
        - 마지막에 사용자가 바로 쓸 수 있는 핵심 조언을 한두 문장 덧붙인다.
        ${when (this) {
            GENERAL -> ""
            TRANSLATE_JA -> "일본어 글은 원문과 한국어 번역을 함께 적는다."
            READ_MENU -> "메뉴판이면 모든 항목과 가격을 빠짐없이 정리하고, 가장 무난한 메뉴 하나를 추천한다."
        }}
    """.trimIndent()

    fun imagePrompt(): String = when (this) {
        GENERAL -> "지금 안경으로 본 것을 설명해 줘."
        TRANSLATE_JA -> "이 사진에 있는 일본어를 읽고 한국어로 번역해 줘. 메뉴나 안내문이면 자연스럽게 통역해 줘."
        READ_MENU -> "이 사진의 메뉴와 가격을 읽고 한국어로 정리해 줘."
    }
}
