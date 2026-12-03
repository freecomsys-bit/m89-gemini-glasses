package com.parkjunuk.m89assistant.live

import android.content.Context
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale

/**
 * Korean / partner-language TTS. The precise-analysis answer and the interpreter's translation
 * both go through here; the caller chooses the language and the audio stream that decides routing.
 */
object TtsSpeaker {
    private const val TAG = "TtsSpeaker"
    private var tts: TextToSpeech? = null
    private var ready = false
    private var sequence = 0
    private var pending: Pending? = null
    private var onDoneHook: (() -> Unit)? = null

    private data class Pending(val text: String, val languageTag: String, val stream: Int)

    fun speak(
        context: Context,
        text: String,
        languageTag: String = "ko-KR",
        stream: Int = AudioManager.STREAM_MUSIC,
        onDone: (() -> Unit)? = null,
    ) {
        val clean = text.trim()
        if (clean.isBlank()) {
            onDone?.invoke()
            return
        }
        runCatching { speakInternal(context.applicationContext, clean, languageTag, stream, onDone) }
            .onFailure {
                // A phone with no Korean TTS engine, not yet initialised, or busy: never let the
                // speaker take the screen down, and always release the caller's route hook.
                Log.w(TAG, "TTS failed: ${it.message}")
                onDoneHook = null
                runCatching { onDone?.invoke() }
            }
    }

    private fun speakInternal(
        context: Context,
        clean: String,
        languageTag: String,
        stream: Int,
        onDone: (() -> Unit)?,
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
                onDoneHook?.invoke()
                onDoneHook = null
                return@TextToSpeech
            }
            runCatching {
                current.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit

                    override fun onDone(utteranceId: String?) {
                        val hook = onDoneHook
                        onDoneHook = null
                        runCatching { hook?.invoke() }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        val hook = onDoneHook
                        onDoneHook = null
                        runCatching { hook?.invoke() }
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
        runCatching { engine.language = Locale.forLanguageTag(languageTag) }
        runCatching { engine.setSpeechRate(0.95f) }
        val params = android.os.Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, stream)
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        sequence++
        val result = runCatching {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, "m89-$sequence")
        }.getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) {
            val hook = onDoneHook
            onDoneHook = null
            runCatching { hook?.invoke() }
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
