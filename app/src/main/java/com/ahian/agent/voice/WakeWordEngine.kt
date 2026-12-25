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
import com.ahian.agent.data.AppSettings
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
        lastWakeAt = now
        // An empty command means "the wake word alone": the service answers "Yes?" and
        // then captures the next sentence.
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
 * The Talk button: one listen that always returns a transcript. A quick tap still gets a
 * full listen window, the capture ends after a short silence, and the last partial result
 * is used when the recognizer returns no final text.
 */
class PushToTalk(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var onResult: ((String) -> Unit)? = null
    private var onError: ((String) -> Unit)? = null
    private var onPartial: ((String) -> Unit)? = null
    private var finished = false
    private var lastPartial = ""
    private var speechStarted = false
    private var startedAt = 0L
    private var finishRequested = false

    private val stopOnSilence = Runnable { endWindow() }
    private val hardTimeout = Runnable {
        if (!finished) {
            // No final result came: use the last partial text, or report a miss.
            if (lastPartial.isNotBlank()) deliver(lastPartial) else fail("I did not catch that.")
        }
    }

    fun start(
        onResult: (String) -> Unit,
        onError: (String) -> Unit = {},
        onPartial: (String) -> Unit = {}
    ) {
        this.onResult = onResult
        this.onError = onError
        this.onPartial = onPartial
        finished = false
        lastPartial = ""
        speechStarted = false
        finishRequested = false
        startedAt = System.currentTimeMillis()
        mainHandler.post {
            val created = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = created
            created.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() {
                    speechStarted = true
                }
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onError(error: Int) {
                    if (finished) return
                    // A used partial result is still a real command.
                    if (lastPartial.isNotBlank()) deliver(lastPartial) else fail(errorText(error))
                }

                override fun onResults(results: Bundle?) {
                    if (finished) return
                    val text = transcript(results).ifEmpty { lastPartial }
                    if (text.isEmpty()) fail("I did not catch that.") else deliver(text)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = transcript(partialResults)
                    if (text.isEmpty()) return
                    lastPartial = text
                    speechStarted = true
                    onPartial?.invoke(text)
                    // End the capture 1.2 s after the last words, so a tap sends itself.
                    mainHandler.removeCallbacks(stopOnSilence)
                    mainHandler.postDelayed(stopOnSilence, SILENCE_AFTER_SPEECH_MS)
                }
            })
            try {
                created.startListening(RecognizerOptions.buildIntent(context, partialResults = true))
            } catch (t: Throwable) {
                fail("The recognizer did not start: ${t.message}")
                return@post
            }
            // A release that came before the mic opened still gets a real window.
            if (finishRequested) mainHandler.postDelayed(stopOnSilence, MIN_LISTEN_MS)
            mainHandler.postDelayed(hardTimeout, HARD_TIMEOUT_MS)
        }
    }

    fun cancel() {
        finished = true
        mainHandler.removeCallbacks(stopOnSilence)
        mainHandler.removeCallbacks(hardTimeout)
        mainHandler.post { release() }
    }

    /** Release of the Talk button: end the window, but never cut a short tap off. */
    fun finish() {
        finishRequested = true
        mainHandler.post {
            val elapsed = System.currentTimeMillis() - startedAt
            if (elapsed < MIN_LISTEN_MS && !speechStarted) {
                mainHandler.removeCallbacks(stopOnSilence)
                mainHandler.postDelayed(stopOnSilence, MIN_LISTEN_MS - elapsed)
            } else {
                endWindow()
            }
        }
    }

    private fun endWindow() {
        mainHandler.removeCallbacks(stopOnSilence)
        runCatching { recognizer?.stopListening() }
    }

    private fun deliver(text: String) {
        if (finished) return
        finished = true
        val trimmed = text.trim()
        if (trimmed.isEmpty()) fail("I did not catch that.") else runCatching { onResult?.invoke(trimmed) }
        release()
    }

    private fun fail(message: String) {
        if (finished) return
        finished = true
        runCatching { onError?.invoke(message) }
        release()
    }

    private fun transcript(bundle: Bundle?): String = bundle
        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        ?.firstOrNull { it.isNotBlank() }
        ?.trim()
        .orEmpty()

    private fun release() {
        mainHandler.removeCallbacks(stopOnSilence)
        mainHandler.removeCallbacks(hardTimeout)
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

    companion object {
        /** A tap must listen at least this long, even if the finger lifts at once. */
        private const val MIN_LISTEN_MS = 1600L
        /** Capture ends this long after the last partial result. */
        private const val SILENCE_AFTER_SPEECH_MS = 1200L
        /** Hard limit, so a silent listen always ends. */
        private const val HARD_TIMEOUT_MS = 9000L
    }
}

/**
 * Shared speaking flag. The wake service reads it to mute listening while Ahian talks,
 * so its own voice never triggers the wake word.
 */
object SpeechBus {
    @Volatile
    var speaking: Boolean = false
}

/** Live voice state for the Diagnostics panel, so a fault takes 5 seconds to find. */
object VoiceDiagnostics {
    @Volatile
    var engineName: String = "not started"

    @Volatile
    var state: String = "idle"

    @Volatile
    var lastError: String = "none"

    fun record(engine: String, status: String) {
        engineName = engine
        state = status
    }

    fun error(message: String) {
        lastError = message.take(160)
    }
}

/** Spoken replies through Android TextToSpeech. */
class AhianSpeaker(context: Context) {

    private val appContext = context.applicationContext
    private var ready = false

    /** Speech rate kept here so a change before the engine is ready still applies. */
    @Volatile
    private var rate = AppSettings.ttsRate(appContext)
    private var tts: TextToSpeech? = null

    init {
        tts = TextToSpeech(appContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                try {
                    tts?.language = Locale.getDefault()
                } catch (t: Throwable) {
                    Log.w("AhianSpeaker", "Language not available", t)
                }
                tts?.setSpeechRate(rate)
                tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        SpeechBus.speaking = true
                    }

                    override fun onDone(utteranceId: String?) {
                        SpeechBus.speaking = false
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        SpeechBus.speaking = false
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        SpeechBus.speaking = false
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        SpeechBus.speaking = false
                    }
                })
            }
        }
    }

    fun speak(text: String) {
        if (!ready || text.isBlank()) return
        tts?.speak(cleanForSpeech(text).take(400), TextToSpeech.QUEUE_FLUSH, null, "ahian-speech")
    }

    /** Speech rate from the Settings tab. 1.0 is the engine default. */
    fun setRate(value: Float) {
        rate = value.coerceIn(AppSettings.MIN_TTS_RATE, AppSettings.MAX_TTS_RATE)
        if (ready) tts?.setSpeechRate(rate)
    }

    /** Short acknowledgment spoken at once, before the cloud round trip. */
    fun speakAck() {
        if (!ready) return
        if (!AppSettings.instantAcks(appContext)) return
        val line = ACKS[Random.nextInt(ACKS.size)]
        tts?.speak(line, TextToSpeech.QUEUE_ADD, null, "ahian-ack")
    }

    fun stop() {
        tts?.stop()
        SpeechBus.speaking = false
    }

    fun shutdown() {
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
        SpeechBus.speaking = false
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
