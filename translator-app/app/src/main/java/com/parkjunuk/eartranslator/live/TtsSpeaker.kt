package com.parkjunuk.eartranslator.live

import android.content.Context
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * Korean and partner-language speech. "내 말 통역하기" goes through here: the translation of my
 * Korean is spoken on the chosen stream (the phone's loudspeaker, so the person in front of me
 * hears it).
 *
 * A phone whose TTS engine has no voice for the language returns [LANG_MISSING]; the caller shows
 * the text instead of pretending it was spoken.
 *
 * 1.0.3 makes the first sentence arrive sooner. The engine used to be created on the first
 * [speak], so the user waited for its start-up on top of the translation itself; [prepare] now
 * warms it up as soon as the screen opens (and again when the record button is pressed), and the
 * speech rate is normal instead of slowed down. The language is tried from a list of tags, because
 * Filipino is spelled `fil-PH` on some engines, `tl-PH` on older ones, and neither on a few — there
 * the English voice reads the Tagalog text rather than saying nothing.
 */
object TtsSpeaker {
    private const val TAG = "TtsSpeaker"
    const val LANG_MISSING = "이 폰의 음성 엔진에 해당 언어 음성이 없어 글자로만 보여 줍니다."

    private var tts: TextToSpeech? = null
    private var ready = false
    private var sequence = 0
    private var pending: Pending? = null
    private var onDoneHook: ((String?) -> Unit)? = null

    private data class Pending(val text: String, val languageTags: List<String>, val stream: Int)

    /** Starts the engine early so the first translation is not delayed by its start-up. */
    fun prepare(context: Context) {
        if (tts != null) return
        runCatching { ensureEngine(context.applicationContext) }
    }

    fun speak(
        context: Context,
        text: String,
        languageTag: String = "ko-KR",
        stream: Int = AudioManager.STREAM_MUSIC,
        onDone: ((String?) -> Unit)? = null,
    ) = speak(context, text, listOf(languageTag), stream, onDone)

    /** Speaks in the first of [languageTags] the phone's engine actually has. */
    fun speak(
        context: Context,
        text: String,
        languageTags: List<String>,
        stream: Int = AudioManager.STREAM_MUSIC,
        onDone: ((String?) -> Unit)? = null,
    ) {
        val clean = text.trim()
        if (clean.isBlank()) {
            onDone?.invoke(null)
            return
        }
        val tags = languageTags.map { it.trim() }.filter { it.isNotBlank() }.ifEmpty { listOf("ko-KR") }
        runCatching { speakInternal(context.applicationContext, clean, tags, stream, onDone) }
            .onFailure {
                Log.w(TAG, "TTS failed: ${it.message}")
                onDoneHook = null
                runCatching { onDone?.invoke("음성 출력에 실패했습니다: ${it.message}") }
            }
    }

    private fun speakInternal(
        context: Context,
        clean: String,
        languageTags: List<String>,
        stream: Int,
        onDone: ((String?) -> Unit)?,
    ) {
        onDoneHook = onDone
        val engine = tts
        if (engine != null && ready) {
            utter(engine, clean, languageTags, stream)
            return
        }
        pending = Pending(clean, languageTags, stream)
        if (engine != null) return
        ensureEngine(context)
    }

    private fun ensureEngine(context: Context) {
        if (tts != null) return
        tts = TextToSpeech(context) { status ->
            ready = status == TextToSpeech.SUCCESS
            val current = tts
            if (!ready || current == null) {
                Log.w(TAG, "TTS init failed: $status")
                val hook = onDoneHook
                onDoneHook = null
                runCatching { hook?.invoke("이 폰에서 음성 출력을 쓸 수 없습니다. 글자로 보여 줍니다.") }
                return@TextToSpeech
            }
            runCatching {
                current.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit

                    override fun onDone(utteranceId: String?) {
                        val hook = onDoneHook
                        onDoneHook = null
                        runCatching { hook?.invoke(null) }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        val hook = onDoneHook
                        onDoneHook = null
                        runCatching { hook?.invoke("음성 출력에 실패했습니다.") }
                    }
                })
            }
            pending?.let { queued ->
                pending = null
                runCatching { utter(current, queued.text, queued.languageTags, queued.stream) }
            }
        }
    }

    private fun utter(engine: TextToSpeech, text: String, languageTags: List<String>, stream: Int) {
        val locale = firstAvailableLocale(engine, languageTags)
        if (locale == null) {
            val hook = onDoneHook
            onDoneHook = null
            runCatching { hook?.invoke(LANG_MISSING) }
            return
        }
        runCatching { engine.language = locale }
        // Normal rate: a slowed-down voice was part of why an answer felt late.
        runCatching { engine.setSpeechRate(1.0f) }
        val params = android.os.Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, stream)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        sequence++
        val result = runCatching {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, "ear-$sequence")
        }.getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) {
            val hook = onDoneHook
            onDoneHook = null
            runCatching { hook?.invoke("음성 출력에 실패했습니다.") }
        }
    }

    /**
     * The first tag the engine has a voice for, or null when it has none of them. Kept separate
     * from [utter] so the tag order can be read on its own.
     */
    fun firstAvailableLocale(engine: TextToSpeech, languageTags: List<String>): Locale? {
        for (tag in languageTags) {
            val locale = runCatching { Locale.forLanguageTag(tag) }.getOrNull() ?: continue
            val available = runCatching { engine.isLanguageAvailable(locale) }
                .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (available >= TextToSpeech.LANG_AVAILABLE) return locale
        }
        return null
    }

    fun stop() {
        runCatching { tts?.stop() }
        onDoneHook = null
    }

    fun shutdown() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }
}
