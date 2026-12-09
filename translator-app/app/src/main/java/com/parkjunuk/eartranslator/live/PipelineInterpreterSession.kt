package com.parkjunuk.eartranslator.live

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.parkjunuk.eartranslator.prefs.ConversationLanguage
import com.parkjunuk.eartranslator.prefs.EarPrefs
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 1.0.23: 👥 동시대화통역 in the 🧱 3단 (인식 → 번역 → 읽기) mode.
 *
 * Why this exists: the live session is a speech-to-speech model, and given the same sentence five
 * times it eventually answers it — in a voice of its own ("갑자기 여자 목소리"). Instructions were
 * tightened twice (1.0.16 language lock, 1.0.21 direction repair) and it still drifted. This mode
 * removes the possibility instead of arguing with it:
 *
 * 1. **인식** — the microphone stream is cut into single utterances by [UtteranceSegmenter], so a
 *    sentence is a file, not a stream the model can talk back into.
 * 2. **번역** — one REST request carries the WAV and asks for `{source_language, transcript,
 *    translation}` ([Translator.translateDialogue]). There is no turn to answer; a text model fills
 *    a document.
 * 3. **읽기** — the translation is synthesized by the phone's speech engine and written into the
 *    ear of the person who does not understand the sentence ([EarTtsPlayer]).
 *
 * No websocket, no audio to any speech model, and [PipelineMode.kindOf] is what the controller asks
 * before building a run — so turning the toggle on cannot open one by accident.
 *
 * What it costs: one second or so of extra wait. The live mode started speaking while the sentence
 * was still being heard; here the sentence has to end (0.7 s of silence), the request has to come
 * back, and the clip has to be synthesized. That trade was the user's choice (2026-12-09 20:59).
 *
 * Failures are per sentence and never stop the session: one line on the subtitle, and after three
 * consecutive failures a single notice on screen, because by then nothing is being translated.
 */
class PipelineInterpreterSession(
    private val context: Context,
    private val prefs: EarPrefs,
    private val listener: InterpreterSession.Listener,
) : InterpreterSession {
    companion object {
        private const val TAG = "PipelineSession"

        /** How many sentences may wait for the request/TTS worker before new ones are dropped. */
        private const val MAX_PENDING = 3

        /** The status line, so the screen never leaves the mode ambiguous. */
        const val STATUS_LISTENING = "3단으로 듣고 있어요"
        const val STATUS_SETTING_UP = "3단 준비 중"
    }

    private val left: ConversationLanguage = prefs.leftLanguage
    private val right: ConversationLanguage = prefs.rightLanguage
    private val router = DualEarRouter(left, right)
    private val segmenter = UtteranceSegmenter()
    private val pending = AtomicInteger(0)

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ear-3step").apply { isDaemon = true }
    }

    @Volatile
    private var audio: InterpreterAudioIo? = null

    @Volatile
    private var tts: EarTtsPlayer? = null

    @Volatile
    private var active = false

    @Volatile
    private var muted = false

    @Volatile
    private var sessionState: InterpreterSession.State = InterpreterSession.State.IDLE

    /** Consecutive failed sentences; reset by the next good one. */
    private val consecutiveFailures = AtomicInteger(0)

    override val state: InterpreterSession.State get() = sessionState

    override fun start() {
        if (active) return
        active = true
        setState(InterpreterSession.State.CONNECTING, STATUS_SETTING_UP)
        val player = EarTtsPlayer(context)
        tts = player
        // TextToSpeech binds its service from the thread that builds it; the screen is where that
        // belongs. start() is on the main thread when the user presses 시작, but a restart after a
        // toggle runs on the controller's IO scope, so the engine is always prepared on the main one.
        Handler(Looper.getMainLooper()).post { runCatching { player.prepare() } }
        val io = InterpreterAudioIo(
            context = context,
            // No live session reads the stream; the tap below is the only consumer.
            onChunk = {},
            onError = { detail -> listener.onError(detail) },
            dualEar = router,
        )
        io.muted = muted
        io.micTap = { chunk -> onMicFrame(chunk) }
        audio = io
        io.startCapture()
        setState(InterpreterSession.State.LISTENING, STATUS_LISTENING)
        Log.i(TAG, "3단 mode started: L=${left.spoken} R=${right.spoken}")
    }

    override fun stop(reason: String?) {
        if (!active) return
        active = false
        segmenter.reset()
        runCatching { audio?.release() }
        audio = null
        runCatching { tts?.release() }
        tts = null
        worker.shutdownNow()
        setState(InterpreterSession.State.IDLE, reason.orEmpty())
        Log.i(TAG, "3단 mode stopped")
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        audio?.muted = muted
    }

    /** Typed turns belong to the AI 비서, which is a live session; nothing to send here. */
    override fun sendText(text: String) = Unit

    override fun askAboutPhoto(jpeg: ByteArray, question: String) = Unit

    private fun onMicFrame(chunk: ByteArray) {
        if (!active) return
        val utterance = segmenter.accept(chunk) ?: return
        enqueue(utterance)
    }

    private fun enqueue(utterance: UtteranceSegmenter.Utterance) {
        if (pending.get() >= MAX_PENDING) {
            // Both people are talking faster than one request per sentence comes back. Dropping the
            // newest keeps the queue from turning into minutes of stale speech.
            Log.w(TAG, "3단 queue full (${pending.get()}): dropping ${utterance.speechMs} ms")
            return
        }
        pending.incrementAndGet()
        try {
            worker.execute {
                try {
                    translateAndSpeak(utterance)
                } finally {
                    pending.decrementAndGet()
                }
            }
        } catch (error: RejectedExecutionException) {
            pending.decrementAndGet()
            Log.w(TAG, "3단 worker refused the sentence: ${error.message}")
        }
    }

    /** 인식 → 번역 → 읽기 for one sentence. Runs on [worker]. */
    private fun translateAndSpeak(utterance: UtteranceSegmenter.Utterance) {
        if (!active) return
        val wav = WavPcm.wrap(utterance.pcm, InterpreterAudioIo.INPUT_RATE)
        val startedAt = System.currentTimeMillis()
        val result = Translator.translateDialogue(prefs, wav, left, right)
        if (!active) return
        if (!result.ok || result.translation.isBlank() || result.target == null) {
            onSentenceFailed(result.error)
            return
        }
        consecutiveFailures.set(0)
        val target = result.target ?: return
        Log.i(
            TAG,
            "3단 turn ok (${System.currentTimeMillis() - startedAt} ms, model=${result.model}, " +
                "target=${target.spoken}): ${result.translation.take(80)}",
        )
        listener.onOriginalDelta(result.transcript)
        listener.onTranslationDelta(result.translation)
        listener.onTurnFinished()
        // Same language on both sides: the transcript is the whole answer, nothing to say back.
        if (DialogueTurn.isSameLanguage(left, right)) return
        if (muted) return
        val channel = DialogueTurn.earOf(target, left, right)
        val warning = tts?.speakToEar(result.translation, target.ttsTags, channel, audio)
        if (warning != null) listener.onError(warning)
    }

    /**
     * One sentence that could not be translated. The session keeps listening; this is only a line
     * of subtitle — until the third one in a row, which means nothing is getting through.
     */
    private fun onSentenceFailed(reason: String?) {
        val count = consecutiveFailures.incrementAndGet()
        Log.w(TAG, "3단 turn failed #$count: $reason")
        listener.onTranslationDelta(PipelineMode.failureLine(reason))
        listener.onTurnFinished()
        if (PipelineMode.shouldWarn(count)) listener.onError(PipelineMode.FAILURE_NOTICE)
    }

    private fun setState(state: InterpreterSession.State, detail: String) {
        sessionState = state
        listener.onState(state, detail)
    }
}
