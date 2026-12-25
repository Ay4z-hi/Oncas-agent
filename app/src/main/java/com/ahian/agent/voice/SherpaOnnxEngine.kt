package com.ahian.agent.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Small interface over the Sherpa-ONNX keyword spotter, so the audio loop never depends
 * on the native library at compile time.
 */
interface KeywordSpotterBackend {
    /** Feeds 16 kHz mono samples. Returns true when a wake phrase was heard. */
    fun accept(samples: ShortArray): Boolean
    fun reset()
    fun release()
}

/** Small interface over the offline speech recognizer. */
interface OfflineTranscriberBackend {
    /** Turns one captured command into text. */
    fun transcribe(samples: ShortArray): String
    fun release()
}

/**
 * Bridge to the optional Sherpa-ONNX native library. Add the Sherpa-ONNX Android AAR and
 * set [spotterFactory] and [transcriberFactory] once in a `ContentProvider` or the
 * `Application` class; the engine then runs fully offline. Without the library the wake
 * service stays on Android's `SpeechRecognizer`.
 */
object SherpaBridge {

    @Volatile
    var spotterFactory: ((modelDir: File, keywords: List<String>) -> KeywordSpotterBackend?)? = null

    @Volatile
    var transcriberFactory: ((modelDir: File) -> OfflineTranscriberBackend?)? = null

    val isAvailable: Boolean
        get() = spotterFactory != null && transcriberFactory != null

    fun spotter(modelDir: File): KeywordSpotterBackend? =
        runCatching { spotterFactory?.invoke(modelDir, OfflineModels.wakePhrases) }.getOrNull()

    fun transcriber(modelDir: File): OfflineTranscriberBackend? =
        runCatching { transcriberFactory?.invoke(modelDir) }.getOrNull()
}

/**
 * Primary voice engine: true offline keyword spotting plus offline streaming STT.
 *
 * One `AudioRecord` stream at 16 kHz feeds the keyword spotter. When "ahian" or one of
 * its phonetic aliases fires, the engine records the command until about 800 ms of
 * silence, transcribes it locally, closes the recognizer and hands the words to
 * [WakeWordEngine.start]'s wake callback. No Google speech beeps, no network.
 */
class SherpaOnnxEngine(
    context: Context,
    private val store: ModelStore = ModelStore(context)
) : WakeWordEngine {

    override val name: String = "Sherpa-ONNX offline (KWS + STT)"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    @Volatile
    private var running = false

    private var record: AudioRecord? = null
    private var spotter: KeywordSpotterBackend? = null
    private var transcriber: OfflineTranscriberBackend? = null

    override fun start(
        onWake: (String) -> Unit,
        onPartial: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (running) return
        val kwsDir = store.installedDir(OfflineModels.keywordSpotting)
        if (kwsDir == null || !store.isInstalled(OfflineModels.keywordSpotting)) {
            onError("$UNAVAILABLE wake word model is not downloaded")
            return
        }
        val sttDir = store.installedDir(OfflineModels.speechToText)
        if (sttDir == null || !store.isInstalled(OfflineModels.speechToText)) {
            onError("$UNAVAILABLE offline speech-to-text model is not downloaded")
            return
        }
        if (!SherpaBridge.isAvailable) {
            onError("$UNAVAILABLE Sherpa-ONNX native library is not in this build")
            return
        }
        spotter = SherpaBridge.spotter(kwsDir) ?: run {
            onError("$UNAVAILABLE keyword spotter did not start")
            return
        }
        transcriber = SherpaBridge.transcriber(sttDir) ?: run {
            spotter?.release()
            spotter = null
            onError("$UNAVAILABLE speech-to-text model did not load")
            return
        }

        running = true
        job = scope.launch {
            captureLoop(onWake, onPartial, onError)
        }
    }

    override fun stop() {
        running = false
        job?.cancel()
        job = null
        scope.coroutineContext[Job]?.children?.forEach { it.cancel() }
        releaseAudio()
        runCatching { spotter?.release() }
        runCatching { transcriber?.release() }
        spotter = null
        transcriber = null
    }

    // ------------------------------------------------------------------ audio

    @SuppressLint("MissingPermission")
    private fun captureLoop(
        onWake: (String) -> Unit,
        onPartial: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            onError("The microphone does not support 16 kHz capture")
            return
        }
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, FRAME_SAMPLES * 2 * 8)
            )
        } catch (t: Throwable) {
            Log.e(TAG, "AudioRecord failed", t)
            onError("Microphone is not available: ${t.message}")
            return
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            onError("Microphone could not start")
            return
        }
        record = recorder
        val frame = ShortArray(FRAME_SAMPLES)
        try {
            recorder.startRecording()
            while (running) {
                val read = recorder.read(frame, 0, frame.size)
                if (read <= 0) continue
                val samples = if (read == frame.size) frame else frame.copyOf(read)
                val woke = spotter?.accept(samples) == true
                if (!woke) continue

                // Wake phrase heard: record the command until 800 ms of silence.
                spotter?.reset()
                val command = captureCommand(recorder)
                if (command.isNotEmpty()) {
                    val text = transcriber?.transcribe(command).orEmpty().trim()
                    // An empty transcript still means "the wake word alone": the service
                    // answers "Yes?" and captures the next sentence.
                    onWake(text)
                } else {
                    onWake("")
                }
                if (!running) break
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Capture loop failed", t)
            onError("Microphone stopped: ${t.message}")
        } finally {
            releaseAudio()
        }
    }

    /** Records one command, ends on [SILENCE_MS] of quiet or at the hard time limit. */
    private fun captureCommand(recorder: AudioRecord): ShortArray {
        val collected = ArrayList<Short>(SAMPLE_RATE * 8)
        val frame = ShortArray(FRAME_SAMPLES)
        var quietMs = 0L
        var spoken = false
        val startedAt = System.currentTimeMillis()
        while (running) {
            val read = recorder.read(frame, 0, frame.size)
            if (read <= 0) continue
            for (i in 0 until read) collected.add(frame[i])
            val loud = rms(frame, read) > SILENCE_RMS
            if (loud) {
                spoken = true
                quietMs = 0L
            } else if (spoken) {
                quietMs += (read * 1000L) / SAMPLE_RATE
                if (quietMs >= SILENCE_MS) break
            }
            if (System.currentTimeMillis() - startedAt > MAX_COMMAND_MS) break
        }
        if (!spoken) return ShortArray(0)
        val out = ShortArray(collected.size)
        for (i in collected.indices) out[i] = collected[i]
        return out
    }

    private fun releaseAudio() {
        val recorder = record ?: return
        record = null
        runCatching { recorder.stop() }
        runCatching { recorder.release() }
    }

    private fun rms(samples: ShortArray, count: Int): Double {
        if (count <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until count) {
            val value = abs(samples[i].toInt()).toDouble()
            sum += value * value
        }
        return sqrt(sum / count)
    }

    companion object {
        private const val TAG = "AhianSherpa"
        const val UNAVAILABLE = "Offline voice unavailable:"
        const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 512
        /** About 800 ms of quiet ends the command. */
        private const val SILENCE_MS = 800L
        private const val MAX_COMMAND_MS = 9000L
        private const val SILENCE_RMS = 700.0
    }
}
