package com.parkjunuk.eartranslator.live

import android.content.Context
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 1.0.23: says one translated sentence into **one** ear, for the 🧱 3단 mode.
 *
 * The live mode asked the model for audio and laid it on the side of the stereo track its own router
 * chose ([InterpreterAudioIo.play]). This mode has no model audio: the translation is text, and the
 * phone's speech engine has to say it. `TextToSpeech.speak` has a single output for the whole phone
 * — no per-ear channel — so the clips are synthesized to a file instead (`synthesizeToFile`), read
 * back as PCM ([WavPcm]) and written through the same [InterpreterAudioIo.playToEar] the live mode's
 * audio uses. That is what keeps L and R separate.
 *
 * What the engine writes varies: 22.05 kHz or 24 kHz, mono or stereo, with or without extra chunks.
 * [WavPcm] converts what it can into the track's 24 kHz mono, and anything it cannot read falls back
 * to [TtsSpeaker.speak] (both ears, still audible) with a warning the session shows once — a
 * translation in the wrong ear is bad, but silence is worse.
 *
 * Owns its own `TextToSpeech` instance so the existing push-to-talk speech path ([TtsSpeaker]) is
 * untouched: one engine speaks to the room, this one speaks to an earbud.
 *
 * [prepare] must be called from the thread that created the player (the session's `start()`, i.e.
 * the main thread — `TextToSpeech` binds its service from there); [speakToEar] is blocking and is
 * only ever called from the session's single worker thread.
 */
class EarTtsPlayer(private val context: Context) {
    companion object {
        private const val TAG = "EarTtsPlayer"

        /** A sentence is a second or two; a longer engine start-up means something is broken. */
        private const val INIT_TIMEOUT_MS = 6_000L

        /** Long enough for the engine to render a sentence, short enough not to stall the queue. */
        private const val SYNTH_TIMEOUT_MS = 20_000L

        const val FALLBACK_WARNING =
            "폰 음성 엔진이 파일 합성을 지원하지 않아 번역을 양쪽 귀에 재생합니다."
    }

    private val engineLock = Any()
    @Volatile
    private var tts: TextToSpeech? = null
    @Volatile
    private var ready = false
    private val initLatch = CountDownLatch(1)

    /** Set by the engine's callbacks for the clip being synthesized right now. */
    @Volatile
    private var clipLatch: CountDownLatch? = null
    @Volatile
    private var clipFailed = false
    @Volatile
    private var clipDone = false
    private var sequence = 0

    /** Told once per session when the per-ear path could not be used. */
    @Volatile
    private var fallbackReported = false

    @Volatile
    private var released = false

    fun prepare() {
        synchronized(engineLock) {
            if (tts != null || released) return
            val created = runCatching { TextToSpeech(context.applicationContext) { status -> onInit(status) } }
                .getOrNull()
            tts = created
            if (created == null) {
                ready = false
                initLatch.countDown()
            }
        }
    }

    /**
     * Speaks [text] into [channel] and returns to the caller when the clip has been handed to the
     * audio track. The return value is a one-time warning to show, or null.
     */
    fun speakToEar(
        text: String,
        languageTags: List<String>,
        channel: EarChannel,
        audio: InterpreterAudioIo?,
    ): String? {
        val clean = text.trim()
        if (clean.isEmpty()) return null
        if (audio == null) return null
        val engine = engine() ?: return fallback(clean, languageTags, "음성 엔진을 열지 못했습니다.")
        val locale = TtsSpeaker.firstAvailableLocale(engine, languageTags)
        if (locale == null) {
            // No voice for that language: the subtitle is the translation, and nothing is said in
            // the wrong voice (the 1.0.21 mistake of reading Japanese with a Korean voice).
            Log.i(TAG, "no voice for $languageTags: ${TtsSpeaker.LANG_MISSING}")
            return null
        }
        runCatching { engine.language = locale }
        runCatching { engine.setSpeechRate(1.0f) }
        val clip = synthesize(engine, clean) ?: return fallback(clean, languageTags, "파일 합성 실패")
        val pcm = WavPcm.toPlaybackPcm(clip)
        if (!WavPcm.isSilent(pcm)) audio.playToEar(pcm, channel)
        return null
    }

    fun release() {
        released = true
        clipLatch?.countDown()
        synchronized(engineLock) {
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
            ready = false
        }
    }

    private fun onInit(status: Int) {
        ready = status == TextToSpeech.SUCCESS
        if (!ready) Log.w(TAG, "TTS init failed: $status")
        val engine = tts
        if (ready && engine != null) {
            runCatching {
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit

                    override fun onDone(utteranceId: String?) {
                        clipDone = true
                        clipLatch?.countDown()
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        clipFailed = true
                        clipLatch?.countDown()
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        clipFailed = true
                        clipLatch?.countDown()
                    }
                })
            }
        }
        initLatch.countDown()
    }

    private fun engine(): TextToSpeech? {
        val current = tts
        if (current != null && ready) return current
        runCatching { initLatch.await(INIT_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        return tts?.takeIf { ready }
    }

    /** One clip on disk, read back as PCM; null when the engine refused or wrote nothing usable. */
    private fun synthesize(engine: TextToSpeech, text: String): WavPcm.Clip? {
        sequence++
        val file = File(context.cacheDir, "ear-tts-$sequence.wav")
        val latch = CountDownLatch(1)
        clipFailed = false
        clipDone = false
        clipLatch = latch
        val params = android.os.Bundle()
        val started = runCatching {
            engine.synthesizeToFile(text, params, file, "ear-clip-$sequence")
        }.getOrDefault(TextToSpeech.ERROR)
        if (started != TextToSpeech.SUCCESS) {
            clipLatch = null
            runCatching { file.delete() }
            Log.w(TAG, "synthesizeToFile refused: $started")
            return null
        }
        val finished = runCatching { latch.await(SYNTH_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        clipLatch = null
        val bytes = if (finished && clipDone && !clipFailed) {
            runCatching { file.readBytes() }.getOrNull()
        } else {
            null
        }
        runCatching { file.delete() }
        if (bytes == null || bytes.isEmpty()) {
            Log.w(TAG, "no clip written (finished=$finished failed=$clipFailed)")
            return null
        }
        return WavPcm.read(bytes)
    }

    /**
     * The per-ear path did not work. The sentence still has to reach the person who needs it, so it
     * goes out over the ordinary media stream — both ears — and the user is told once per session.
     */
    private fun fallback(
        text: String,
        languageTags: List<String>,
        reason: String,
    ): String? {
        Log.w(TAG, "per-ear speech unavailable ($reason); speaking on both ears")
        TtsSpeaker.speak(
            context = context,
            text = text,
            languageTags = languageTags,
            stream = AudioManager.STREAM_MUSIC,
        )
        if (fallbackReported) return null
        fallbackReported = true
        return FALLBACK_WARNING
    }
}
