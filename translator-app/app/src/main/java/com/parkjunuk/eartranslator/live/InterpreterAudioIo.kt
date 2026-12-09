package com.parkjunuk.eartranslator.live

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The earbud interpreter's two audio paths.
 *
 * Capture is the phone's own microphone at 16 kHz mono PCM16, opened as [MediaRecorder.AudioSource.VOICE_RECOGNITION].
 * That source is deliberate: `VOICE_COMMUNICATION` tells the platform this is a phone call, which
 * on many phones switches the connected earbuds into HFP/SCO — the microphone narrows to call
 * quality and the earbud stops taking the media route, so the translation could not be heard in
 * the earbud. `VOICE_RECOGNITION` keeps full-band audio, keeps A2DP in place, and does not apply
 * the call echo canceller that would eat the other person's voice.
 *
 * Playback is 24 kHz mono PCM16 as [AudioAttributes.USAGE_MEDIA] with the audio mode left at
 * MODE_NORMAL, so the Korean translation comes out of whatever the phone is playing media on —
 * the connected earbuds. When an earbud is connected, the track is pinned to its media route as a
 * preferred device so a speaker/headset change cannot move the translation away mid-sentence.
 * [AudioRouting] never offers the headset's SCO call route for that pin: a media track pinned to
 * SCO plays nothing (the 1.0.1 silence bug). When earbuds come or go while the track is running,
 * the device callback re-pins it instead of waiting for the next sentence.
 *
 * [muted] drops microphone chunks without closing the device (the push-to-talk button uses it so
 * the live interpreter does not translate my own Korean into the earbud).
 *
 * The echo gate is the second, continuous reason to drop microphone chunks: while a translation is
 * queued or playing, and for [AudioRouting.HEADSET_ECHO_TAIL_MS] / [AudioRouting.SPEAKER_ECHO_TAIL_MS]
 * after it, the microphone is still hearing the app's own Korean and must not forward it. Silence of
 * the same length is sent instead of nothing, so the server keeps seeing a live stream at real-time
 * pace and its voice-activity detector never mistakes the gap for the end of the conversation.
 *
 * 1.0.12 adds the second, level-based reason to replace a microphone chunk with silence: the
 * room itself. [noiseGate] is asked after the echo gate, on the way out, and hands back digital
 * silence for anything that is not speech, plus a 500 ms hangover so a sentence's quiet ending is
 * not cut off. Room noise forwarded as audio is a sentence a speech model can be talked into
 * inventing; silence cannot be.
 *
 * 1.0.4 adds the 👥 동시대화통역 output: with a [dualEar] router the track is opened as 24 kHz
 * **stereo**, and every translated line is written with the sample on one side and silence on the
 * other ([StereoPcm]), so the person wearing L hears one language and the person wearing R hears
 * the other. The line waits in [DualEarPlayback] for at most 350 ms while its transcript decides
 * the ear, which keeps the first syllable from leaking into the wrong ear. Without a router
 * (🎧 실시간 통역 and 🤖 AI 비서) playback is the 1.0.3 mono track, unchanged.
 */
class InterpreterAudioIo(
    private val context: Context,
    private val onChunk: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
    /** DUAL_EAR only: which ear each translated line goes to; null plays into both ears. */
    private val dualEar: DualEarRouter? = null,
    /**
     * 1.0.17: the `🔉 작은 목소리도 잡기` setting, read from the preferences on every frame so the
     * switch takes effect in a running conversation instead of after a restart.
     */
    private val smallVoice: () -> Boolean = {
        runCatching { com.parkjunuk.eartranslator.prefs.EarPrefs.get(context).smallVoice }
            .getOrDefault(true)
    },
) {
    companion object {
        private const val TAG = "InterpreterAudioIo"
        const val INPUT_RATE = 16_000
        const val OUTPUT_RATE = 24_000

        /** 100 ms of 16 kHz mono PCM16: 1,600 samples, 3,200 bytes per Live frame. */
        private const val CHUNK_SAMPLES = 1_600

        /** How often the echo tail and the pinned device are re-read while running. */
        private const val ROUTING_REFRESH_MS = 1_000L

        /** How much of the input transcript is remembered to read whose turn it is. */
        private const val ROUTING_TEXT_LIMIT = 400
    }

    val sampleRate: Int get() = INPUT_RATE

    /**
     * The dual-ear output gate, or null for the ordinary mono track. It holds the opening of a line
     * until the transcript says which ear it belongs to.
     */
    private val dualPlayback: DualEarPlayback? = dualEar?.let { router ->
        DualEarPlayback(fallback = { router.fallbackChannel() })
    }

    /** What the person who is speaking right now said, for [DualEarRouter.noteSpeaker]. */
    private val spokenOriginal = StringBuilder()

    /** The translation of the line being played, for [DualEarRouter.translationChannel]. */
    private val spokenTranslation = StringBuilder()

    @Volatile
    var muted: Boolean = false

    /**
     * 1.0.23: every frame that leaves the gates, for the 🧱 3단 mode's utterance detector.
     *
     * A gate-closed frame arrives as digital silence rather than not arriving at all, exactly as it
     * does for the live session: [UtteranceSegmenter] then measures the pause between two sentences
     * on the same stream the words came from, instead of on a clock that skips the quiet parts.
     */
    @Volatile
    var micTap: ((ByteArray) -> Unit)? = null

    /**
     * 1.0.12: room noise never leaves the phone. It is applied to the microphone chunk that has
     * already passed the echo gate, so the app's own translation is never mistaken for speech and
     * never re-opened the gate.
     */
    private val noiseGate = AudioNoiseGate()

    /**
     * 1.0.17: the adaptive gate, the pre-roll and the leveler that replace the fixed threshold while
     * `🔉 작은 목소리도 잡기` is on. The 1.0.12 gate stays above, untouched, for when it is off.
     */
    private val smallGate = SmallVoiceGate()
    private val micLeveler = VoiceLeveler()

    /** One leveler per ear, so a quiet speaker's translation is lifted on its own side. */
    private val earLevelers = EarLevelers()

    private val captureRunning = AtomicBoolean(false)
    @Volatile
    private var record: AudioRecord? = null
    @Volatile
    private var track: AudioTrack? = null
    private var captureThread: Thread? = null
    private val playback = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ear-interpreter-playback").apply { isDaemon = true }
    }
    private var focusRequest: android.media.AudioFocusRequest? = null

    /** Chunks handed to [play] that have not finished being written yet. */
    private val pendingPlayback = AtomicInteger(0)

    /** Elapsed realtime of the last finished write; the echo tail counts from here. */
    @Volatile
    private var lastPlaybackEndAtMillis = 0L

    /** Tail for the current output: long on the phone speaker, short in an earbud. */
    @Volatile
    private var echoTailMillis = AudioRouting.SPEAKER_ECHO_TAIL_MS

    /** The ear device the track should currently be pinned to; null = system media routing. */
    @Volatile
    private var preferredDevice: AudioDeviceInfo? = null

    /** [AudioDeviceInfo.id] of the device the running track is pinned to (null when unpinned). */
    @Volatile
    private var pinnedDeviceId: Int? = null

    /** Keeps the routing current the moment earbuds are plugged in or taken out. */
    private var deviceWatch: (() -> Unit)? = null

    @Volatile
    private var lastRoutingReadMillis = 0L

    @Volatile
    private var gateLogged = false

    /** True while the noise gate's closed stretch has already been logged. */
    @Volatile
    private var noiseLogged = false

    @SuppressLint("MissingPermission")
    fun startCapture() {
        if (captureRunning.getAndSet(true)) return
        val minBuffer = AudioRecord.getMinBufferSize(
            INPUT_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(CHUNK_SAMPLES * 4)
        val created = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(INPUT_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(minBuffer * 2)
                .build()
        }.getOrElse { error ->
            captureRunning.set(false)
            onError("마이크를 열지 못했습니다: ${error.message}")
            return
        }
        if (created.state != AudioRecord.STATE_INITIALIZED) {
            created.release()
            captureRunning.set(false)
            onError("마이크를 초기화하지 못했습니다")
            return
        }
        record = created
        val started = runCatching { created.startRecording() }
        if (started.isFailure) {
            captureRunning.set(false)
            runCatching { created.release() }
            record = null
            onError("마이크 녹음을 시작하지 못했습니다: ${started.exceptionOrNull()?.message}")
            return
        }
        noiseGate.reset()
        smallGate.reset()
        micLeveler.reset()
        earLevelers.reset()
        refreshRouting(SystemClock.elapsedRealtime(), force = true)
        deviceWatch = AudioRouting.watchDevices(context) {
            refreshRouting(SystemClock.elapsedRealtime(), force = true)
        }
        requestAudioFocus()
        val thread = Thread({ captureLoop(created) }, "ear-interpreter-mic").apply { isDaemon = true }
        captureThread = thread
        thread.start()
    }

    private fun captureLoop(audioRecord: AudioRecord) {
        val samples = ShortArray(CHUNK_SAMPLES)
        val bytes = ByteArray(CHUNK_SAMPLES * 2)
        while (captureRunning.get()) {
            val read = runCatching { audioRecord.read(samples, 0, samples.size) }.getOrDefault(-1)
            if (read <= 0) {
                if (read < 0) {
                    Log.w(TAG, "AudioRecord read failed: $read")
                    break
                }
                continue
            }
            if (muted) continue
            val now = SystemClock.elapsedRealtime()
            if (EchoGate.shouldMute(now, lastPlaybackEndAtMillis, pendingPlayback.get(), echoTailMillis)) {
                // Sending silence keeps the 100 ms stream ticking without feeding the app's own voice
                // back to the server.
                if (!gateLogged) {
                    gateLogged = true
                    Log.i(TAG, "echo gate closed (tail ${echoTailMillis}ms)")
                }
                forward(ByteArray(read * 2))
                continue
            }
            if (gateLogged) {
                gateLogged = false
                Log.i(TAG, "echo gate open")
            }
            for (index in 0 until read) {
                val value = samples[index].toInt()
                bytes[index * 2] = (value and 0xFF).toByte()
                bytes[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
            }
            // 1.0.12/1.0.17: the last step before the server. A frame below the speech level, and
            // outside the hangover, goes out as digital silence instead of room noise.
            if (smallVoice()) {
                // 1.0.17: adaptive threshold + pre-roll + loudness leveling, so a partner speaking
                // softly is still heard (and still translated).
                val chunks = smallGate.filter(bytes.copyOf(read * 2), now)
                for (chunk in chunks) {
                    forward(if (VoiceLevel.isSilent(chunk)) chunk else micLeveler.process(chunk))
                }
                if (smallGate.isOpen) {
                    noiseLogged = false
                } else if (!noiseLogged) {
                    noiseLogged = true
                    Log.i(
                        TAG,
                        "small-voice gate closed (rms ${smallGate.lastRms.toInt()}, " +
                            "floor ${smallGate.noiseFloorRms.toInt()})",
                    )
                }
            } else {
                val forwarded = noiseGate.filter(bytes.copyOf(read * 2), now)
                if (noiseGate.isOpen) {
                    noiseLogged = false
                } else if (!noiseLogged) {
                    noiseLogged = true
                    Log.i(TAG, "noise gate closed (rms ${noiseGate.lastRms.toInt()})")
                }
                forward(forwarded)
            }
        }
    }

    fun stopCapture() {
        captureRunning.set(false)
        deviceWatch?.invoke()
        deviceWatch = null
        captureThread?.let { thread -> runCatching { thread.join(500) } }
        captureThread = null
        record?.let { audioRecord ->
            runCatching { audioRecord.stop() }
            runCatching { audioRecord.release() }
        }
        record = null
        abandonAudioFocus()
    }

    /**
     * One gated microphone frame: to the live session (if one is open) and to the 3단 detector (if
     * that is what is running). The two never run together — the pipeline opens no session.
     */
    private fun forward(chunk: ByteArray) {
        onChunk(chunk)
        micTap?.invoke(chunk)
    }

    /** Plays one 24 kHz PCM16 chunk of speech, into the ear the dual-ear router asks for. */
    fun play(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        refreshRouting(SystemClock.elapsedRealtime())
        if (ensureTrack() == null) return
        val gate = dualPlayback
        if (gate == null) {
            writeFrame(pcm, null)
            return
        }
        gate.onAudio(pcm, SystemClock.elapsedRealtime()).forEach { frame ->
            writeFrame(frame.pcm, frame.channel)
        }
    }

    /**
     * 1.0.23: one finished sentence, straight into one ear.
     *
     * The 🧱 3단 mode has no model audio to route: it synthesizes the translation itself, and the
     * ear was already decided from the language the person spoke. [EarChannel.BOTH] is the ordinary
     * one-phone interpreter and plays without a side. The echo gate counts the write like any other
     * playback, so the microphone stays closed while the app is talking.
     */
    fun playToEar(pcm: ByteArray, channel: EarChannel) {
        if (pcm.isEmpty()) return
        refreshRouting(SystemClock.elapsedRealtime())
        if (ensureTrack() == null) return
        writeFrame(pcm, channel)
    }

    /**
     * A fragment of what the person in front said, in their own language. In 👥 동시대화통역 this is
     * what tells the router whose turn it is, which is the fallback when the translation's own
     * language is ambiguous.
     */
    fun noteOriginalDelta(text: String) {
        val router = dualEar ?: return
        spokenOriginal.append(text)
        if (spokenOriginal.length > ROUTING_TEXT_LIMIT) {
            spokenOriginal.delete(0, spokenOriginal.length - ROUTING_TEXT_LIMIT)
        }
        router.noteSpeaker(spokenOriginal.toString())
    }

    /**
     * A fragment of the translation. The moment its language is clear, the audio held by
     * [DualEarPlayback] goes into that ear in one write.
     */
    fun noteTranslationDelta(text: String) {
        val router = dualEar ?: return
        val gate = dualPlayback ?: return
        spokenTranslation.append(text)
        if (spokenTranslation.length > ROUTING_TEXT_LIMIT) {
            spokenTranslation.delete(0, spokenTranslation.length - ROUTING_TEXT_LIMIT)
        }
        val channel = router.translationChannel(spokenTranslation.toString())
        gate.onTranscript(channel, SystemClock.elapsedRealtime()).forEach { frame ->
            writeFrame(frame.pcm, frame.channel)
        }
    }

    /**
     * One utterance is over. Anything the gate still holds is played now (rather than dropped), and
     * the next line starts with a clean ear decision.
     */
    fun finishUtterance() {
        val gate = dualPlayback ?: return
        gate.flush(SystemClock.elapsedRealtime()).forEach { frame -> writeFrame(frame.pcm, frame.channel) }
        gate.reset()
        clearRoutingText()
    }

    private fun clearRoutingText() {
        spokenOriginal.setLength(0)
        spokenTranslation.setLength(0)
    }

    /**
     * Writes one chunk on the playback thread. [channel] null is the 1.0.3 mono track; a channel
     * means the chunk is first laid out as interleaved stereo.
     */
    private fun writeFrame(pcm: ByteArray, channel: EarChannel?) {
        val output = track ?: return
        // 1.0.17: lift a quietly generated translation to a comfortable level, each ear on its own
        // state, before it is laid out as stereo.
        val leveled = if (smallVoice() && !VoiceLevel.isSilent(pcm)) {
            earLevelers.process(pcm, channel ?: EarChannel.BOTH)
        } else {
            pcm
        }
        val bytes = if (channel == null) leveled else StereoPcm.interleave(leveled, channel)
        if (bytes.isEmpty()) return
        pendingPlayback.incrementAndGet()
        val queued = runCatching {
            playback.execute {
                try {
                    if (output.playState != AudioTrack.PLAYSTATE_PLAYING) output.play()
                    output.write(bytes, 0, bytes.size)
                } catch (error: Throwable) {
                    Log.w(TAG, "AudioTrack write failed: ${error.message}")
                } finally {
                    lastPlaybackEndAtMillis = SystemClock.elapsedRealtime()
                    pendingPlayback.decrementAndGet()
                }
            }
        }
        if (queued.isFailure) {
            // The session was released under a late frame: nothing will play, so nothing to gate.
            pendingPlayback.decrementAndGet()
            Log.w(TAG, "playback rejected: ${queued.exceptionOrNull()?.message}")
        }
    }

    /** Drops the queued translation after the speaker interrupted the model. */
    fun interrupt() {
        dualPlayback?.reset()
        clearRoutingText()
        val output = track ?: return
        runCatching {
            output.pause()
            output.flush()
        }
    }

    fun release() {
        stopCapture()
        track?.let { output ->
            runCatching { output.pause() }
            runCatching { output.flush() }
            runCatching { output.release() }
        }
        track = null
        pinnedDeviceId = null
        preferredDevice = null
        pendingPlayback.set(0)
        lastPlaybackEndAtMillis = 0L
        gateLogged = false
        noiseLogged = false
        noiseGate.reset()
        smallGate.reset()
        micLeveler.reset()
        earLevelers.reset()
        dualPlayback?.reset()
        clearRoutingText()
        playback.shutdownNow()
    }

    /**
     * Re-reads where the translation comes out: the echo tail that matches it, and the device the
     * track is pinned to. [force] skips the throttle for a device callback, which is the moment
     * the answer changed.
     */
    private fun refreshRouting(nowMillis: Long, force: Boolean = false) {
        if (!force && nowMillis - lastRoutingReadMillis < ROUTING_REFRESH_MS) return
        lastRoutingReadMillis = nowMillis
        val output = runCatching { AudioRouting.output(context) }.getOrNull()
        echoTailMillis = when {
            output == null -> AudioRouting.SPEAKER_ECHO_TAIL_MS
            output.headset -> AudioRouting.HEADSET_ECHO_TAIL_MS
            else -> AudioRouting.SPEAKER_ECHO_TAIL_MS
        }
        preferredDevice = output?.device
        pinTrack()
    }

    /** Moves a running track onto the current ear device, or back to the system default. */
    private fun pinTrack() {
        val current = track ?: return
        val wanted = preferredDevice
        if (deviceIdOf(wanted) == pinnedDeviceId) return
        runCatching { current.setPreferredDevice(wanted) }
            .onSuccess {
                pinnedDeviceId = deviceIdOf(wanted)
                Log.i(TAG, "preferred device -> " + (wanted?.let { "type ${it.type} #${it.id}" } ?: "system default"))
            }
            .onFailure { Log.w(TAG, "preferred device change failed: ${it.message}") }
    }

    private fun deviceIdOf(device: AudioDeviceInfo?): Int? = device?.id

    private fun ensureTrack(): AudioTrack? {
        track?.let { return it }
        // The dual-ear mode needs the two channels a stereo track gives; everything else keeps the
        // mono track 1.0.0 shipped.
        val channelMask = if (dualPlayback != null) {
            AudioFormat.CHANNEL_OUT_STEREO
        } else {
            AudioFormat.CHANNEL_OUT_MONO
        }
        val minBuffer = AudioTrack.getMinBufferSize(
            OUTPUT_RATE,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4_800)
        val created = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUTPUT_RATE)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBuffer * 2)
                .build()
        }.getOrElse { error ->
            onError("이어폰 출력을 열지 못했습니다: ${error.message}")
            return null
        }
        track = created
        // A fresh track has no preferred device yet; play() read the routing just before this.
        pinnedDeviceId = null
        pinTrack()
        return created
    }

    // ── audio focus ──────────────────────────────────────────────────────────

    private fun requestAudioFocus() {
        val manager = runCatching {
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull() ?: return
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = request
        runCatching { manager.requestAudioFocus(request) }
    }

    private fun abandonAudioFocus() {
        val manager = runCatching {
            context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        }.getOrNull()
        focusRequest?.let { request ->
            manager?.let { runCatching { it.abandonAudioFocusRequest(request) } }
        }
        focusRequest = null
    }
}
