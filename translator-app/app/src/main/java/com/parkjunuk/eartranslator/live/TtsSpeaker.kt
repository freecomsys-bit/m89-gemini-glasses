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
 */
object TtsSpeaker {
    private const val TAG = "TtsSpeaker"
    const val LANG_MISSING = "이 폰의 음성 엔진에 해당 언어 음성이 없어 글자로만 보여 줍니다."

    private var tts: TextToSpeech? = null
    private var ready = false
    private var sequence = 0
    private var pending: Pending? = null
    private var onDoneHook: ((String?) -> Unit)? = null

    private data class Pending(val text: String, val languageTag: String, val stream: Int)

    fun speak(
        context: Context,
        text: String,
        languageTag: String = "ko-KR",
        stream: Int = AudioManager.STREAM_MUSIC,
        onDone: ((String?) -> Unit)? = null,
    ) {
        val clean = text.trim()
        if (clean.isBlank()) {
            onDone?.invoke(null)
            return
        }
        runCatching { speakInternal(context.applicationContext, clean, languageTag, stream, onDone) }
            .onFailure {
                Log.w(TAG, "TTS failed: ${it.message}")
                onDoneHook = null
                runCatching { onDone?.invoke("음성 출력에 실패했습니다: ${it.message}") }
            }
    }

    private fun speakInternal(
        context: Context,
        clean: String,
        languageTag: String,
        stream: Int,
        onDone: ((String?) -> Unit)?,
    ) {
        onDoneHook = onDone
        val engine = tts
        if (engine != null && ready) {
            utter(engine, clean, languageTag, stream)
            return
        }
        pending = Pending(clean, languageTag, stream)
        if (engine != null) return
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
                runCatching { utter(current, queued.text, queued.languageTag, queued.stream) }
            }
        }
    }

    private fun utter(engine: TextToSpeech, text: String, languageTag: String, stream: Int) {
        val locale = runCatching { Locale.forLanguageTag(languageTag) }.getOrDefault(Locale.KOREAN)
        val available = runCatching { engine.isLanguageAvailable(locale) }
            .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        if (available < TextToSpeech.LANG_AVAILABLE) {
            val hook = onDoneHook
            onDoneHook = null
            runCatching { hook?.invoke(LANG_MISSING) }
            return
        }
        runCatching { engine.language = locale }
        runCatching { engine.setSpeechRate(0.95f) }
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
