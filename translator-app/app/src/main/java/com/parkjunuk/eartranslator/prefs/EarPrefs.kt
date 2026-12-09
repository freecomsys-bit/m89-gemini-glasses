package com.parkjunuk.eartranslator.prefs

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.parkjunuk.eartranslator.lens.LensEngineKind
import com.parkjunuk.eartranslator.lens.LensSource
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The personal API keys, encrypted with an Android Keystore AES-GCM key before they are written to
 * the app's preferences. The raw key never sits in a plain preference file or in a log.
 */
object SecretStore {
    private const val KEY_ALIAS = "ear_translator_api_key"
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

/** The app's settings: engine, keys, models, the language pair and the volume of the earpiece. */
class EarPrefs private constructor(context: Context) {
    companion object {
        const val DEFAULT_GEMINI_MODEL = "gemini-4-live"
        const val DEFAULT_GEMINI_VOICE = "Kore"
        const val DEFAULT_OPENAI_MODEL = "gpt-realtime"
        const val DEFAULT_OPENAI_VOICE = "marin"
        const val DEFAULT_OPENAI_TRANSCRIBE_MODEL = "gpt-4o-mini-transcribe"

        val GEMINI_MODELS = listOf(
            "gemini-4-live",
            "gemini-3.8-live",
            "gemini-3.1-flash-live-preview",
        )
        val GEMINI_VOICES = listOf(
            "Kore", "Puck", "Charon", "Sulafat", "Fenrir", "Aoede", "Leda", "Orus",
        )
        val OPENAI_MODELS = listOf(
            "gpt-realtime",
            "gpt-realtime-2.1",
            "gpt-realtime-mini",
            "gpt-realtime-2.1-mini",
        )
        val OPENAI_VOICES = listOf(
            "marin", "cedar", "alloy", "ash", "coral", "sage", "verse", "shimmer",
        )

        @Volatile
        private var instance: EarPrefs? = null

        fun get(context: Context): EarPrefs =
            instance ?: synchronized(this) {
                instance ?: EarPrefs(context.applicationContext).also { instance = it }
            }
    }

    private val prefs = context.getSharedPreferences("ear_translator", Context.MODE_PRIVATE)

    // Every read is defensive: a preference file a partial write left odd must not throw while a
    // Compose screen is reading it.
    private fun str(key: String): String? = runCatching { prefs.getString(key, null) }.getOrNull()

    private fun write(block: android.content.SharedPreferences.Editor.() -> Unit) {
        runCatching { prefs.edit().apply(block).apply() }
    }

    private fun secret(key: String): String =
        runCatching { str(key)?.let(SecretStore::decrypt) }.getOrNull().orEmpty()

    private fun putSecret(key: String, value: String) = write {
        val trimmed = value.trim()
        if (trimmed.isBlank()) remove(key) else SecretStore.encrypt(trimmed)?.let { putString(key, it) }
    }

    /** Which provider the live interpreter and the push-to-talk translation use. */
    var engine: AiEngine
        get() = runCatching { AiEngine.valueOf(str("engine") ?: "") }.getOrDefault(AiEngine.GEMINI)
        set(value) = write { putString("engine", value.name) }

    var geminiKey: String
        get() = secret("gemini_key_enc")
        set(value) = putSecret("gemini_key_enc", value)

    var openAiKey: String
        get() = secret("openai_key_enc")
        set(value) = putSecret("openai_key_enc", value)

    fun activeKey(): String = if (engine == AiEngine.OPENAI) openAiKey else geminiKey

    fun hasActiveKey(): Boolean = activeKey().isNotBlank()

    var geminiModel: String
        get() = str("gemini_model")?.takeIf { it.isNotBlank() } ?: DEFAULT_GEMINI_MODEL
        set(value) = write {
            putString("gemini_model", value.trim().removePrefix("models/").ifBlank { DEFAULT_GEMINI_MODEL })
        }

    var geminiVoice: String
        get() = str("gemini_voice")?.takeIf { it.isNotBlank() } ?: DEFAULT_GEMINI_VOICE
        set(value) = write { putString("gemini_voice", value.trim().ifBlank { DEFAULT_GEMINI_VOICE }) }

    var openAiModel: String
        get() {
            val stored = str("openai_model")?.trim().orEmpty()
            // A retired Beta-era name cannot be opened on the GA interface.
            if (stored.startsWith("gpt-4o-realtime", true) ||
                stored.startsWith("gpt-4o-mini-realtime", true)
            ) {
                return DEFAULT_OPENAI_MODEL
            }
            return stored.ifBlank { DEFAULT_OPENAI_MODEL }
        }
        set(value) = write { putString("openai_model", value.trim().ifBlank { DEFAULT_OPENAI_MODEL }) }

    var openAiVoice: String
        get() = str("openai_voice")?.takeIf { it.isNotBlank() } ?: DEFAULT_OPENAI_VOICE
        set(value) = write { putString("openai_voice", value.trim().ifBlank { DEFAULT_OPENAI_VOICE }) }

    var openAiTranscribeModel: String
        get() = str("openai_transcribe_model")?.takeIf { it.isNotBlank() } ?: DEFAULT_OPENAI_TRANSCRIBE_MODEL
        set(value) = write {
            putString("openai_transcribe_model", value.trim().ifBlank { DEFAULT_OPENAI_TRANSCRIBE_MODEL })
        }

    /** What the other person speaks; AUTO lets the model work it out. */
    var listen: ListenLanguage
        get() = runCatching { ListenLanguage.valueOf(str("listen_lang") ?: "") }
            .getOrDefault(ListenLanguage.AUTO)
        set(value) = write { putString("listen_lang", value.name) }

    /** What my own Korean is translated into for the person in front of me. */
    var myTarget: PartnerLanguage
        get() = runCatching { PartnerLanguage.valueOf(str("my_target") ?: "") }
            .getOrDefault(PartnerLanguage.JAPANESE)
        set(value) = write { putString("my_target", value.name) }

    /** Whether the live session translates the other person or talks to me as an assistant. */
    var mode: AssistantMode
        get() = runCatching { AssistantMode.valueOf(str("mode") ?: "") }
            .getOrDefault(AssistantMode.INTERPRET)
        set(value) = write { putString("mode", value.name) }

    /**
     * The language of the person wearing the LEFT earbud in 👥 동시대화통역. Both of my own Korean
     * languages are one setting each: L speaks this one, R speaks [rightLanguage], and the app plays
     * each translation into the ear of the person who does not understand it.
     */
    var leftLanguage: ConversationLanguage
        get() = runCatching { ConversationLanguage.valueOf(str("dual_left") ?: "") }
            .getOrDefault(ConversationLanguage.KOREAN)
        set(value) = write { putString("dual_left", value.name) }

    /** The language of the person wearing the RIGHT earbud in 👥 동시대화통역. */
    var rightLanguage: ConversationLanguage
        get() = runCatching { ConversationLanguage.valueOf(str("dual_right") ?: "") }
            .getOrDefault(ConversationLanguage.ENGLISH)
        set(value) = write { putString("dual_right", value.name) }

    /**
     * 1.0.23: how 👥 동시대화통역 translates — the 🧱 3단 mode (인식 → 번역 → 읽기, the default,
     * because the user chose it) or the 1.0.4 live session.
     *
     * The live speech model drifted into answering instead of translating when the same sentence was
     * repeated, and no instruction stopped it; the 3단 mode never opens that session at all. The
     * switch stays so the live mode can be brought back without a new build.
     */
    var dualEarPipeline: Boolean
        get() = runCatching { prefs.getBoolean("dual_ear_pipeline", true) }.getOrDefault(true)
        set(value) = write { putBoolean("dual_ear_pipeline", value) }

    /**
     * 1.0.5: which one-touch mode the 🤖 AI 비서 photo cards use. It survives a restart, so the
     * menu-reading mode chosen in a restaurant is still selected the next time the app opens.
     */
    var oneTouchMode: OneTouchMode
        get() = runCatching { OneTouchMode.valueOf(str("one_touch_mode") ?: "") }
            .getOrDefault(OneTouchMode.GENERAL)
        set(value) = write { putString("one_touch_mode", value.name) }

    /**
     * 1.0.12: where the conversation is taking place, which is half of what the model is told
     * about it. It survives a restart like every other setting, because the restaurant chosen at
     * lunch is still the restaurant at dinner — the user changes it when the place changes.
     */
    var situation: SituationPreset
        get() = runCatching { SituationPreset.valueOf(str("situation_preset") ?: "") }
            .getOrDefault(SituationPreset.GENERAL)
        set(value) = write { putString("situation_preset", value.name) }

    /**
     * 1.0.17: `🔉 작은 목소리도 잡기`, on by default. On, the microphone gate follows the room and
     * lifts quiet speech; off, the fixed 1.0.12 threshold comes back exactly as it was. It survives
     * a restart, because the shop counter where the partner is soft-spoken is still that counter
     * tomorrow.
     */
    var smallVoice: Boolean
        get() = runCatching { prefs.getBoolean("small_voice", true) }.getOrDefault(true)
        set(value) = write { putBoolean("small_voice", value) }

    /**
     * 1.0.17: what the 🔤 lens is pointed at — 일본어 · 영어 · 필리핀어 · 언어 감지. Kept across
     * restarts: the menu of the day is in the same language as the one yesterday.
     */
    var lensSource: LensSource
        get() = LensSource.fromName(str("lens_source"))
        set(value) = write { putString("lens_source", value.name) }

    /**
     * 1.0.19: how the lens translates — Gemini with the key already stored (the default, because
     * the user chose to judge its quality first), the on-device ML Kit model, or Google Cloud
     * Translation (kept for the next step). Stored across restarts.
     */
    var lensEngine: LensEngineKind
        get() = LensEngineKind.fromName(str("lens_engine"))
        set(value) = write { putString("lens_engine", value.name) }

    /** 1.0.19: the Cloud Translation key, kept encrypted for the next step; not called yet. */
    var googleTranslateKey: String
        get() = secret("google_translate_key_enc")
        set(value) = putSecret("google_translate_key_enc", value)

    /** 1.0.19: download the ~30 MB ML Kit model only on Wi-Fi. Off by default (data abroad). */
    var lensWifiOnly: Boolean
        get() = runCatching { prefs.getBoolean("lens_wifi_only", false) }.getOrDefault(false)
        set(value) = write { putBoolean("lens_wifi_only", value) }
}

/**
 * The three ways the one live session is used, switched by the tabs on the main screen.
 *
 * 1.0.2 adds [ASSISTANT]: the same engine, key and voice, but the model stops being a strict
 * interpreter and answers me in Korean instead of staying silent on my Korean.
 *
 * 1.0.4 adds [DUAL_EAR]: two people, one earbud each, and a translation for whichever ear did not
 * hear the sentence.
 */
enum class AssistantMode(val label: String, val emoji: String, val title: String) {
    INTERPRET("실시간 통역", "🎧", "실시간 통역"),

    /**
     * 1.0.4: two people, one earbud each. The same microphone hears both, the model tells the two
     * languages apart, and each translation is played into the ear of the person who needs it.
     */
    DUAL_EAR("동시대화통역", "👥", "동시대화통역"),
    ASSISTANT("AI 비서", "🤖", "AI 비서"),
}

/** The AI provider the app talks to. Gemini works on its free tier; OpenAI needs a paid key. */
enum class AiEngine(val label: String) {
    GEMINI("Gemini"),
    OPENAI("OpenAI (ChatGPT)"),
}

/**
 * One of the five languages a 👥 동시대화통역 side can be set to.
 *
 * It is separate from [PartnerLanguage] because Korean is a full member here — in the dual-ear
 * mode either person may be the Korean speaker, so "Korean" cannot be the fixed output language
 * the way it is in the interpreter.
 *
 * [script] is what lets the app decide the ear from the translation itself: the model is never
 * asked to write a `[TO_L]` / `[TO_R]` tag, because a tag can be read out loud, while the script of
 * the text cannot lie and is free to read.
 */
enum class ConversationLanguage(
    val label: String,
    val flag: String,
    val spoken: String,
    val script: LanguageScript,
    val ttsTags: List<String>,
) {
    KOREAN("한국어", "🇰🇷", "Korean", LanguageScript.HANGUL, listOf("ko-KR")),
    ENGLISH("영어", "🇺🇸", "English", LanguageScript.LATIN, listOf("en-US")),
    JAPANESE("일본어", "🇯🇵", "Japanese", LanguageScript.KANA, listOf("ja-JP")),
    CHINESE("중국어", "🇨🇳", "Mandarin Chinese", LanguageScript.HAN, listOf("zh-CN")),
    FILIPINO("필리핀어", "🇵🇭", "Filipino (Tagalog)", LanguageScript.LATIN, listOf("fil-PH", "tl-PH", "en-US")),
    ;

    /** The five chips, in the order the 👥 screen shows them. */
    val chip: String get() = "$flag $label"
}

/**
 * The writing system a language is read in. Two languages can share one ([ConversationLanguage.
 * ENGLISH] and [ConversationLanguage.FILIPINO]), which is exactly when the ear cannot be decided
 * from the text alone.
 */
enum class LanguageScript { HANGUL, KANA, HAN, LATIN }

/**
 * The languages the app translates into Korean, plus the automatic choice.
 *
 * 1.0.3 adds [FILIPINO]: the partner may speak Filipino/Tagalog, and the earbuds must hear the
 * Korean for it like any other partner language.
 */
enum class ListenLanguage(
    val chip: String,
    val partner: PartnerLanguage?,
    val spoken: String,
) {
    AUTO("자동(일/영/중/필)", null, "Japanese, English, Mandarin Chinese or Filipino"),
    JAPANESE("일본어", PartnerLanguage.JAPANESE, "Japanese"),
    ENGLISH("영어", PartnerLanguage.ENGLISH, "English"),
    CHINESE("중국어", PartnerLanguage.CHINESE, "Mandarin Chinese"),
    FILIPINO("필리핀어", PartnerLanguage.FILIPINO, "Filipino (Tagalog)"),
}

/**
 * The foreign languages my own Korean can be spoken back in.
 *
 * [ttsTags] are the locale tags the phone's TTS engine is asked for, in order. Filipino is the
 * reason the list exists: many engines know `fil-PH`, older ones only `tl-PH`, and a few know
 * neither — then the English voice reads the Tagalog text, which is far better than silence.
 */
enum class PartnerLanguage(
    val label: String,
    val flag: String,
    val spoken: String,
    val ttsTags: List<String>,
    val apiCode: String,
) {
    JAPANESE("일본어", "🇯🇵", "Japanese", listOf("ja-JP"), "ja"),
    ENGLISH("영어", "🇺🇸", "English", listOf("en-US"), "en"),
    CHINESE("중국어", "🇨🇳", "Mandarin Chinese", listOf("zh-CN"), "zh"),
    FILIPINO("필리핀어", "🇵🇭", "Filipino (Tagalog)", listOf("fil-PH", "tl-PH", "en-US"), "tl"),
    ;

    /** The locale asked for first: the one the translation is written for. */
    val ttsTag: String get() = ttsTags.first()

    companion object {
        /** The order the "내 말 통역하기" chips are shown in: English, Japanese, Chinese, Filipino. */
        val PTT_CHIPS: List<PartnerLanguage> =
            listOf(ENGLISH, JAPANESE, CHINESE, FILIPINO)
    }
}
