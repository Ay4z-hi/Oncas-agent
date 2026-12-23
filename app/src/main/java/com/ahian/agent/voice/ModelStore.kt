package com.ahian.agent.voice

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Optional offline models for Sherpa-ONNX. Nothing is bundled in the APK. The user
 * downloads them into app-private storage with one tap in the BYOK tab.
 *
 * Budget: keyword spotting ~15 MB + streaming STT ~55 MB = about 70 MB, under 90 MB.
 */
object OfflineModels {

    data class Spec(
        val id: String,
        val label: String,
        val shortName: String,
        val approxSizeMb: Int,
        val url: String,
        val archiveName: String,
        /** The unpacked model folder name contains this word. */
        val dirKey: String
    )

    val keywordSpotting = Spec(
        id = "kws",
        label = "Wake word model (Sherpa-ONNX keyword spotting, English)",
        shortName = "KWS",
        approxSizeMb = 15,
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/" +
            "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01-mobile.tar.bz2",
        archiveName = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01-mobile.tar.bz2",
        dirKey = "kws-zipformer"
    )

    val speechToText = Spec(
        id = "stt",
        label = "Offline speech-to-text model (Sherpa-ONNX streaming Zipformer)",
        shortName = "STT",
        approxSizeMb = 55,
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06.tar.bz2",
        archiveName = "sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06.tar.bz2",
        dirKey = "zipformer-en-kroko"
    )

    val all: List<Spec> = listOf(keywordSpotting, speechToText)

    /** The phrases the keyword spotter is set to hear. */
    val wakePhrases: List<String> = listOf("ahian", "hey ahian", "ahiyan", "aayan", "ayon")

    const val TOTAL_BUDGET_MB = 90
}

/** Keeps the downloaded models in app-private storage and reports their state. */
class ModelStore(context: Context) {

    private val root = File(context.applicationContext.filesDir, "ahian/models")

    fun installedDir(spec: OfflineModels.Spec): File? {
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return null
        return dirs.firstOrNull { it.name.contains(spec.dirKey, ignoreCase = true) }
            ?: dirs.firstOrNull { File(it, "tokens.txt").exists() && it.name.contains(spec.shortName.lowercase(), ignoreCase = true) }
    }

    fun isInstalled(spec: OfflineModels.Spec): Boolean {
        val dir = installedDir(spec) ?: return false
        if (!File(dir, "tokens.txt").exists()) return false
        return dir.walkTopDown().any { it.isFile && it.name.endsWith(".onnx") }
    }

    fun sizeBytes(spec: OfflineModels.Spec): Long {
        val dir = installedDir(spec) ?: return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun sizeLabel(spec: OfflineModels.Spec): String {
        val bytes = sizeBytes(spec)
        if (bytes <= 0L) return "not installed"
        return "%.1f MB on disk".format(bytes / (1024.0 * 1024.0))
    }

    /**
     * Downloads the archive, shows real byte progress and unpacks it into app-private
     * storage. Returns the model folder on success.
     */
    suspend fun download(
        spec: OfflineModels.Spec,
        onProgress: (Float) -> Unit = {}
    ): Result<File> = withContext(Dispatchers.IO) {
        val archive = File(root, spec.archiveName)
        try {
            if (!root.exists() && !root.mkdirs()) {
                return@withContext Result.failure(IllegalStateException("Cannot create ${root.path}"))
            }
            val request = Request.Builder().url(spec.url).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${response.code}"))
                }
                val body = response.body ?: return@withContext Result.failure(IllegalStateException("Empty body"))
                val total = body.contentLength().takeIf { it > 0L } ?: (spec.approxSizeMb * 1024L * 1024L)
                body.byteStream().use { input ->
                    archive.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var downloaded = 0L
                        var lastPercent = -1
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val percent = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent / 100f * 0.85f)
                            }
                        }
                    }
                }
            }
            onProgress(0.9f)
            unpack(archive, root)
            archive.delete()
            onProgress(1f)
            val dir = installedDir(spec)
            if (dir == null) Result.failure(IllegalStateException("Unpacked files were not found"))
            else Result.success(dir)
        } catch (t: Throwable) {
            Log.e(TAG, "Model download failed for ${spec.id}", t)
            runCatching { archive.delete() }
            Result.failure(t)
        }
    }

    /** Deletes the unpacked model folder and any leftover archive. */
    fun delete(spec: OfflineModels.Spec) {
        runCatching { installedDir(spec)?.deleteRecursively() }
        runCatching { File(root, spec.archiveName).delete() }
    }

    private fun unpack(archive: File, destination: File) {
        // tar.bz2: bzip2 stream wrapped around a tar archive.
        BZip2CompressorInputStream(archive.inputStream().buffered(), true).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    val cleanName = entry.name.replace("\\", "/").trimStart('/')
                    if (cleanName.isEmpty() || cleanName.contains("..")) continue
                    val outFile = File(destination, cleanName)
                    if (!outFile.canonicalPath.startsWith(destination.canonicalPath)) continue
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = tar.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val TAG = "AhianModels"

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .build()
        }
    }
}
