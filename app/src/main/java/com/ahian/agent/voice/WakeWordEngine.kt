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
import kotlin.random.Random

/**
 * Pluggable on-device voice front end. The zero-size default is [SystemSpeechEngine].
 * A Sherpa-ONNX or openWakeWord engine can implement this same interface without
 * touching the service.
 */
interface WakeWordEngine {
    val name: String
    fun start(
        onWake: (String) -> Unit,
        onPartial: (String) -> Unit,
        onError: (String) -> Unit = {}
    )
    fun stop()
}

/**
 * Settings that make Android's SpeechRecognizer as accurate as the network allows.
 * Shared by the wake loop and push-to-talk.
 */
object RecognizerOptions {

    const val COMPLETE_SILENCE_MS = 1500L
    const val POSSIBLY_COMPLETE_SILENCE_MS = 800L
    const val MINIMUM_LENGTH_MS = 1200L

    fun buildIntent(context: Context, partialResults: Boolean): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, partialResults)
            // Online recognition is far more accurate. Keep it on unless the user has no network.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                COMPLETE_SILENCE_MS
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                POSSIBLY_COMPLETE_SILENCE_MS
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                MINIMUM_LENGTH_MS
            )
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }
}

/**
 * Default engine: Android's built-in SpeechRecognizer. No model is downloaded, so it
 * adds no APK size. It listens in a restart loop, retries transient errors and calls
 * [onWake] with the words spoken after the wake phrase.
 */
class SystemSpeechEngine(private val context: Context) : WakeWordEngine {

    override val name: String = "Android SpeechRecognizer"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var running = false
    private var wakeHandler: ((String) -> Unit)? = null
    private var partialHandler: ((String) -> Unit)? = null
    private var errorHandler: ((String) -> Unit)? = null
    private var lastWakeAt = 0L

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit

        override fun onError(error: Int) {
            if (!running) return
            val label = errorLabel(error)
            errorHandler?.invoke("Speech recognizer error: $label")
            Log.w(TAG, "Recognizer error: $label")
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                Log.w(TAG, "Microphone permission is missing, stopping")
                running = false
                return
            }
            val delay = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 250L
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 700L
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> 1500L
                else -> 900L
            }
            restart(delay)
        }

        override fun onResults(results: Bundle?) {
            val text = bestTranscript(results)
            handleTranscript(text)
            if (running) restart(delayMs = 250L)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = bestTranscript(partialResults)
            if (text.isEmpty()) return
            partialHandler?.invoke(text)
            if (containsWakePhrase(text)) handleTranscript(text)
        }
    }

    private fun bestTranscript(bundle: Bundle?): String {
        val list = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?: return ""
        return list.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }

    override fun start(
        onWake: (String) -> Unit,
        onPartial: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        wakeHandler = onWake
        partialHandler = onPartial
        errorHandler = onError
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

    /** Stops and destroys the recognizer on the main looper, releasing the microphone. */
    override fun stop() {
        running = false
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post {
            runCatching { recognizer?.stopListening() }
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    private fun listen() {
        if (!running) return
        val intent = RecognizerOptions.buildIntent(context, partialResults = true)
        try {
            recognizer?.startListening(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "startListening failed", t)
            restart(delayMs = 1200L)
        }
    }

    private fun restart(delayMs: Long) {
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({ if (running) listen() }, delayMs)
    }

    private fun handleTranscript(text: String) {
        if (text.isEmpty() || !containsWakePhrase(text)) return
        val now = System.currentTimeMillis()
        if (now - lastWakeAt < WAKE_DEBOUNCE_MS) return
        val command = stripWakePhrase(text)
        if (command.length < 2) return
        lastWakeAt = now
        wakeHandler?.invoke(command)
    }

    companion object {
        private const val TAG = "AhianSpeech"
        private const val WAKE_DEBOUNCE_MS = 2500L

        /**
         * Every common speech-to-text spelling of the name, with an optional greeting.
         * "hey ahian", "ahiyan", "aayan", "ayon", "hey iyan" and "hi ahian" all wake it.
         */
        private val WakePhraseRegex = Regex(
            "(?i)\\b(?:(?:hey|hi|ok|okay|hello)\\s+)?" +
                "(?:ahian|aahian|ahiyaan|ahiyan|ahyan|aayan|aaiyan|aiyan|ayon|eyon|iyan|ayaan)\\b"
        )

        fun containsWakePhrase(text: String): Boolean =
            WakePhraseRegex.containsMatchIn(text)

        /** Removes the wake phrase and trims what the user actually asked. */
        fun stripWakePhrase(text: String): String = text
            .replace(WakePhraseRegex, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim(',', '.', '!', '?', ':', ';', '-')
            .trim()

        fun errorLabel(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "audio recording error ($error)"
            SpeechRecognizer.ERROR_CLIENT -> "client side error ($error)"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "microphone permission missing ($error)"
            SpeechRecognizer.ERROR_NETWORK -> "network error ($error)"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network timeout ($error)"
            SpeechRecognizer.ERROR_NO_MATCH -> "no match ($error)"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "recognizer busy ($error)"
            SpeechRecognizer.ERROR_SERVER -> "server error ($error)"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "speech timeout ($error)"
            else -> "error code $error"
        }
    }
}

/**
 * Push-to-talk: one short listen that returns a single transcript. This is the reliable
 * fallback when the always-on loop misses a command.
 */
class PushToTalk(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var onResult: ((String) -> Unit)? = null
    private var onError: ((String) -> Unit)? = null
    private var onPartial: ((String) -> Unit)? = null
    private var finished = false

    fun start(
        onResult: (String) -> Unit,
        onError: (String) -> Unit = {},
        onPartial: (String) -> Unit = {}
    ) {
        this.onResult = onResult
        this.onError = onError
        this.onPartial = onPartial
        finished = false
        mainHandler.post {
            val created = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = created
            created.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onError(error: Int) {
                    if (finished) return
                    finished = true
                    onError(errorText(error))
                    release()
                }

                override fun onResults(results: Bundle?) {
                    if (finished) return
                    finished = true
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull { it.isNotBlank() }
                        ?.trim()
                        .orEmpty()
                    if (text.isEmpty()) onError("I did not catch that.") else onResult(text)
                    release()
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull { it.isNotBlank() }
                        ?.trim()
                        .orEmpty()
                    if (text.isNotEmpty()) onPartial?.invoke(text)
                }
            })
            try {
                created.startListening(RecognizerOptions.buildIntent(context, partialResults = true))
            } catch (t: Throwable) {
                if (!finished) {
                    finished = true
                    onError("The recognizer did not start: ${t.message}")
                }
                release()
            }
        }
    }

    fun cancel() {
        finished = true
        mainHandler.post { release() }
    }

    /** Ends the listen window, so results arrive now. */
    fun finish() {
        mainHandler.post {
            runCatching { recognizer?.stopListening() }
        }
    }

    private fun release() {
        recognizer?.let {
            runCatching { it.stopListening() }
            runCatching { it.cancel() }
            runCatching { it.destroy() }
        }
        recognizer = null
        onPartial = null
    }

    private fun errorText(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH -> "I did not catch that. Hold the button and speak again."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I heard nothing. Hold the button and speak again."
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "Network problem. Check your connection."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is missing."
        else -> "Voice input failed (code $error)."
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
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-tiny.en",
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
        tts?.speak(cleanForSpeech(text).take(400), TextToSpeech.QUEUE_FLUSH, null, "ahian-speech")
    }

    /** Short acknowledgment spoken at once, before the cloud round trip. */
    fun speakAck() {
        if (!ready) return
        val line = ACKS[Random.nextInt(ACKS.size)]
        tts?.speak(line, TextToSpeech.QUEUE_ADD, null, "ahian-ack")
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

    companion object {
        private val ACKS = listOf("All right, sure.", "On it.", "Sure thing.", "Okay, one moment.")

        /** Drops markdown and JSON decoration so replies sound natural. */
        fun cleanForSpeech(text: String): String = text
            .replace(Regex("[`*#>_\\[\\]]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
