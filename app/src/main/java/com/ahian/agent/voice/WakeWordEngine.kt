package com.ahian.agent.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale

/**
 * Pluggable on-device voice front end. The zero-size default is [SystemSpeechEngine].
 * A Sherpa-ONNX or openWakeWord engine can implement this same interface without
 * touching the service.
 */
interface WakeWordEngine {
    val name: String
    fun start(onWake: (String) -> Unit, onPartial: (String) -> Unit)
    fun stop()
}

/**
 * Default engine: Android's built-in SpeechRecognizer. No model is downloaded, so it
 * adds no APK size. It listens in a restart loop and calls [onWake] when the transcript
 * contains the wake phrase.
 */
class SystemSpeechEngine(private val context: Context) : WakeWordEngine {

    override val name: String = "Android SpeechRecognizer"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var running = false
    private var wakeHandler: ((String) -> Unit)? = null
    private var partialHandler: ((String) -> Unit)? = null

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onError(error: Int) {
            if (!running) return
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                Log.w(TAG, "Microphone permission is missing, stopping")
                running = false
                return
            }
            restart(delayMs = 900L)
        }

        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull().orEmpty().trim()
            handleTranscript(text)
            if (running) restart(delayMs = 500L)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull().orEmpty().trim()
            if (text.isEmpty()) return
            partialHandler?.invoke(text)
            if (containsWakePhrase(text)) handleTranscript(text)
        }
    }

    override fun start(onWake: (String) -> Unit, onPartial: (String) -> Unit) {
        wakeHandler = onWake
        partialHandler = onPartial
        running = true
        mainHandler.post {
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(context).also {
                    it.setRecognitionListener(listener)
                }
            }
            listen()
        }
    }

    override fun stop() {
        running = false
        mainHandler.post {
            recognizer?.stopListening()
            recognizer?.cancel()
            recognizer?.destroy()
            recognizer = null
        }
    }

    private fun listen() {
        if (!running) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }
        try {
            recognizer?.startListening(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "startListening failed", t)
            restart(delayMs = 1500L)
        }
    }

    private fun restart(delayMs: Long) {
        mainHandler.postDelayed({ if (running) listen() }, delayMs)
    }

    private fun handleTranscript(text: String) {
        if (text.isEmpty() || !containsWakePhrase(text)) return
        val command = text
            .replace(WakePhraseRegex, " ")
            .trim()
            .trim(',', '.', '!', '?', ':', ';')
            .trim()
        if (command.length >= 2) {
            wakeHandler?.invoke(command)
        } else {
            wakeHandler?.invoke("")
        }
    }

    companion object {
        private const val TAG = "AhianSpeech"
        private val WakePhraseRegex = Regex("(?i)\\b(hey|hi|ok|okay)?\\s*ahian\\b")

        fun containsWakePhrase(text: String): Boolean =
            WakePhraseRegex.containsMatchIn(text.lowercase(Locale.ROOT))
    }
}

/**
 * Download slots for the optional on-device brain. Nothing here is bundled in the APK.
 * Sherpa-ONNX keyword spotting needs about 2-5 MB, a quantized offline STT model needs
 * about 40-75 MB. Reported default budget: 0 MB. Total with both: under 90 MB.
 */
object OnDeviceModelCatalog {

    const val TOTAL_BUDGET_MB = 90
    const val DEFAULT_ENGINE_SIZE_MB = 0

    data class ModelSpec(
        val id: String,
        val label: String,
        val approxSizeMb: Int,
        val downloadUrl: String,
        val fileName: String,
        val note: String
    )

    val wakeWord = ModelSpec(
        id = "sherpa-onnx-kws",
        label = "Sherpa-ONNX keyword spotter (\"Hey Ahian\")",
        approxSizeMb = 3,
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/tag/kws-models",
        fileName = "sherpa-onnx-kws.zip",
        note = "Optional. Unpack into filesDir/ahian/models and implement WakeWordEngine around Sherpa-ONNX."
    )

    val offlineStt = ModelSpec(
        id = "whisper-tiny.en-q8",
        label = "Whisper tiny.en (quantized, offline STT)",
        approxSizeMb = 45,
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models",
        fileName = "sherpa-onnx-whisper-tiny.en.tar.bz2",
        note = "Optional. 40-75 MB depending on quantization. Runs fully offline through Sherpa-ONNX."
    )

    fun budgetSummary(): String =
        "Default: ${SystemSpeechEngine::class.simpleName} (0 MB). " +
            "Optional: wake word ~${wakeWord.approxSizeMb} MB + offline STT ~${offlineStt.approxSizeMb} MB. " +
            "Budget $TOTAL_BUDGET_MB MB."
}

/** Downloads an optional model into the app's private storage. Not used by default. */
object ModelDownloader {

    private val client = OkHttpClient()

    suspend fun download(
        spec: OnDeviceModelCatalog.ModelSpec,
        destinationDir: File,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            if (!destinationDir.exists() && !destinationDir.mkdirs()) {
                return@withContext Result.failure(IllegalStateException("Cannot create ${destinationDir.path}"))
            }
            val target = File(destinationDir, spec.fileName)
            val request = Request.Builder().url(spec.downloadUrl).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${response.code}"))
                }
                val body = response.body ?: return@withContext Result.failure(IllegalStateException("Empty body"))
                val total = body.contentLength()
                body.byteStream().use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var downloaded = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded, total)
                        }
                    }
                }
            }
            Result.success(target)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }
}

/** Spoken replies through Android TextToSpeech. */
class AhianSpeaker(context: Context) {

    private var ready = false
    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                try {
                    tts?.language = Locale.getDefault()
                } catch (t: Throwable) {
                    Log.w("AhianSpeaker", "Language not available", t)
                }
            }
        }
    }

    fun speak(text: String) {
        if (!ready || text.isBlank()) return
        tts?.speak(text.take(400), TextToSpeech.QUEUE_FLUSH, null, "ahian-speech")
    }

    fun stop() {
        tts?.stop()
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
    }
}
