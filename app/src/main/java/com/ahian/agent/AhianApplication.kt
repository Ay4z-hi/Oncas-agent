package com.ahian.agent

import android.app.Application
import android.util.Log
import com.ahian.agent.tools.InstalledAppsCache
import com.ahian.agent.voice.SherpaBridge
import com.ahian.agent.voice.SherpaKeywordSpotter
import com.ahian.agent.voice.SherpaOfflineTranscriber

/**
 * Wires the real Sherpa-ONNX backends into [SherpaBridge] once, so the wake service can run
 * fully offline when both models are downloaded. The native library loads on first use only,
 * so a build or a phone without it still starts.
 */
class AhianApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        InstalledAppsCache.start(this)
        SherpaBridge.spotterFactory = { modelDir, phrases ->
            runCatching { SherpaKeywordSpotter(modelDir, phrases) }
                .onFailure { Log.w(TAG, "Keyword spotter failed", it) }
                .getOrNull()
        }
        SherpaBridge.transcriberFactory = { modelDir ->
            runCatching { SherpaOfflineTranscriber(modelDir) }
                .onFailure { Log.w(TAG, "Offline transcriber failed", it) }
                .getOrNull()
        }
    }

    companion object {
        private const val TAG = "AhianSherpa"
    }
}
