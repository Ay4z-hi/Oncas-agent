package com.ahian.agent.voice

import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.util.Locale

/**
 * Real Sherpa-ONNX backends. These classes link to the `sherpa-onnx` AAR (v2.0.4) and its
 * native `libsherpa-onnx-jni.so`.
 *
 * Nothing here runs at app start. The classes load only when [SherpaBridge] builds a
 * backend, so a phone without the native library keeps working on Android speech.
 */
class SherpaKeywordSpotter(
    private val modelDir: File,
    phrases: List<String>
) : KeywordSpotterBackend {

    private val spotter: KeywordSpotter
    private var stream: OnlineStream

    init {
        val encoder = findModelFile(modelDir, "encoder") ?: error("encoder model not found in ${modelDir.name}")
        val decoder = findModelFile(modelDir, "decoder") ?: error("decoder model not found in ${modelDir.name}")
        val joiner = findModelFile(modelDir, "joiner") ?: error("joiner model not found in ${modelDir.name}")
        val tokens = File(modelDir, "tokens.txt")
        if (!tokens.exists()) error("tokens.txt not found in ${modelDir.name}")

        val config = KeywordSpotterConfig(
            featConfig = getFeature(sampleRate = SAMPLE_RATE),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    joiner = joiner.absolutePath
                ),
                tokens = tokens.absolutePath,
                numThreads = 1,
                provider = "cpu",
                debug = false,
                modelType = "zipformer2"
            ),
            keywordsFile = keywordsFile(modelDir, phrases).absolutePath,
            keywordsScore = 2.0f,
            keywordsThreshold = 0.25f
        )
        spotter = KeywordSpotter(config = config)
        stream = spotter.createStream()
        Log.i(TAG, "Keyword spotter ready in ${modelDir.name}")
    }

    override fun accept(samples: ShortArray): Boolean {
        if (samples.isEmpty()) return false
        val float = FloatArray(samples.size) { samples[it] / 32768.0f }
        stream.acceptWaveform(float, SAMPLE_RATE)
        var detected = false
        while (spotter.isReady(stream)) {
            spotter.decode(stream)
            if (spotter.getResult(stream).keyword.isNotBlank()) {
                detected = true
                spotter.reset(stream)
            }
        }
        return detected
    }

    override fun reset() {
        runCatching { spotter.reset(stream) }
    }

    override fun release() {
        runCatching { stream.release() }
        runCatching { spotter.release() }
    }

    companion object {
        private const val TAG = "AhianSherpa"
        const val SAMPLE_RATE = 16000

        /** Prefers a small int8 model, then the shortest file name. */
        fun findModelFile(dir: File, prefix: String): File? = dir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".onnx") && it.name.startsWith(prefix, true) }
            .sortedWith(compareBy({ if (it.name.contains("int8")) 0 else 1 }, { it.name.length }))
            .firstOrNull()

        /**
         * Writes a keywords file for this model from the phrases. The keyword spotter needs
         * BPE tokens ("▁A H I A N"), not plain letters, so each phrase is turned into tokens
         * with the model's own tokens.txt. The model's own keywords.txt is the fallback.
         */
        fun keywordsFile(modelDir: File, phrases: List<String>): File {
            val existing = File(modelDir, "keywords.txt")
            val tokensFile = File(modelDir, "tokens.txt")
            val out = File(modelDir, "ahian-keywords.txt")
            if (!tokensFile.exists()) {
                if (existing.exists()) return existing
                error("tokens.txt not found in ${modelDir.name}")
            }
            val vocabulary = tokensFile.readLines()
                .mapNotNull { it.trim().substringBefore(' ').takeIf { token -> token.isNotEmpty() } }
                .toHashSet()
            val lines = phrases.mapNotNull { phrase -> tokenize(phrase, vocabulary) }
            if (lines.isEmpty()) {
                if (existing.exists()) return existing
                error("no usable wake phrase for this model")
            }
            out.writeText(lines.joinToString("\n"))
            return out
        }

        /** Greedy longest match, with the word-boundary "▁" on the first token of a word. */
        fun tokenize(phrase: String, vocabulary: Set<String>): String? {
            val parts = ArrayList<String>()
            val words = phrase.trim().uppercase(Locale.ROOT)
                .split(' ')
                .filter { it.isNotBlank() }
            if (words.isEmpty()) return null
            for (word in words) {
                var rest = word
                var wordStart = true
                while (rest.isNotEmpty()) {
                    val match = (minOf(rest.length, 10) downTo 1).firstNotNullOfOrNull { len ->
                        val token = (if (wordStart) "▁" else "") + rest.take(len)
                        token.takeIf { it in vocabulary }
                    } ?: return null
                    parts.add(match)
                    rest = rest.drop(match.length - if (wordStart) 1 else 0)
                    wordStart = false
                }
            }
            return parts.joinToString(" ")
        }
    }
}

/** Offline streaming STT: turns one captured command into text on the phone. */
class SherpaOfflineTranscriber(modelDir: File) : OfflineTranscriberBackend {

    private val recognizer: OnlineRecognizer

    init {
        val encoder = SherpaKeywordSpotter.findModelFile(modelDir, "encoder")
            ?: error("encoder model not found in ${modelDir.name}")
        val decoder = SherpaKeywordSpotter.findModelFile(modelDir, "decoder")
            ?: error("decoder model not found in ${modelDir.name}")
        val joiner = SherpaKeywordSpotter.findModelFile(modelDir, "joiner")
            ?: error("joiner model not found in ${modelDir.name}")
        val tokens = File(modelDir, "tokens.txt")
        if (!tokens.exists()) error("tokens.txt not found in ${modelDir.name}")

        val config = OnlineRecognizerConfig(
            featConfig = getFeature(sampleRate = SherpaKeywordSpotter.SAMPLE_RATE),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    joiner = joiner.absolutePath
                ),
                tokens = tokens.absolutePath,
                numThreads = 2,
                provider = "cpu",
                debug = false,
                modelType = "zipformer2"
            ),
            enableEndpoint = false,
            decodingMethod = "greedy_search"
        )
        recognizer = OnlineRecognizer(config = config)
        Log.i(TAG, "Offline transcriber ready in ${modelDir.name}")
    }

    override fun transcribe(samples: ShortArray): String {
        if (samples.isEmpty()) return ""
        val stream = recognizer.createStream()
        try {
            var offset = 0
            while (offset < samples.size) {
                val count = minOf(CHUNK, samples.size - offset)
                val chunk = FloatArray(count) { samples[offset + it] / 32768.0f }
                stream.acceptWaveform(chunk, SherpaKeywordSpotter.SAMPLE_RATE)
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                offset += count
            }
            stream.inputFinished()
            while (recognizer.isReady(stream)) recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        } finally {
            runCatching { stream.release() }
        }
    }

    override fun release() {
        runCatching { recognizer.release() }
    }

    companion object {
        private const val TAG = "AhianSherpa"
        private const val CHUNK = 1600
    }
}

/** 16 kHz, 80-dim features for both backends. */
private fun getFeature(sampleRate: Int): FeatureConfig =
    FeatureConfig(sampleRate = sampleRate, featureDim = 80, dither = 0.0f)
