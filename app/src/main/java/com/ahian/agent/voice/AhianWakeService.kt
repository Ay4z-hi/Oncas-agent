package com.ahian.agent.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ahian.agent.MainActivity
import com.ahian.agent.R
import com.ahian.agent.agent.AgentController
import com.ahian.agent.data.AhianMemoryDb
import com.ahian.agent.data.ApiKeyVault
import com.ahian.agent.llm.AhianAgent
import com.ahian.agent.llm.LlmClient
import com.ahian.agent.tools.InstalledAppsCache
import com.ahian.agent.tools.McpToolRegistry
import com.ahian.agent.ui.AhianOverlayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Always-on "Hey Ahian" listener. Runs as a microphone foreground service with a
 * persistent notification.
 *
 * Engine choice: the offline Sherpa-ONNX engine (keyword spotting plus offline STT) is
 * used when its two models are downloaded. Otherwise Android's `SpeechRecognizer` runs,
 * so voice works before any model is downloaded.
 *
 * A heard command is not echoed back. It goes straight into [AgentController], the same
 * runner the typed Run button uses.
 */
class AhianWakeService : Service(), AgentController.Listener {

    private lateinit var engine: WakeWordEngine
    private lateinit var speaker: AhianSpeaker
    private lateinit var vault: ApiKeyVault
    private lateinit var memory: AhianMemoryDb
    private lateinit var registry: McpToolRegistry
    private lateinit var agent: AhianAgent
    private lateinit var models: ModelStore

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var restartJob: Job? = null
    private var followUpJob: Job? = null
    private lateinit var followUp: PushToTalk

    override fun onCreate() {
        super.onCreate()
        createChannel()
        speaker = AhianSpeaker(this)
        models = ModelStore(this)
        engine = SystemSpeechEngine(this)
        followUp = PushToTalk(this)
        vault = ApiKeyVault(this)
        memory = AhianMemoryDb(this)
        val client = LlmClient.defaultClient()
        registry = McpToolRegistry(this, memory, client)
        agent = AhianAgent(LlmClient(client), registry, memory) { registry.installedAppSummary() }

        InstalledAppsCache.start(this)

        // Both the UI and this service use the same command runner.
        AgentController.configure(this, agent, speaker)
        AgentController.addListener(this)
        Log.i(TAG, "Wake service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        startInForeground()
        isRunning = true

        startListening()

        return START_STICKY
    }

    // ------------------------------------------------------------------ listening

    private fun startListening() {
        restartJob?.cancel()
        restartJob = null
        releaseMicLock()

        // Offline engine when both models are on the phone, Android speech otherwise.
        val offlineReady = models.isInstalled(OfflineModels.keywordSpotting) &&
            models.isInstalled(OfflineModels.speechToText) &&
            SherpaBridge.isAvailable
        if (offlineReady) {
            engine = SherpaOnnxEngine(this, models)
        } else if (engine !is SystemSpeechEngine) {
            engine = SystemSpeechEngine(this)
        }

        VoiceDiagnostics.record(
            engine.name,
            if (offlineReady) "listening offline" else "listening (fallback: models not ready)"
        )
        engine.start(
            onWake = { command ->
                Log.i(TAG, "Wake phrase detected, command=\"$command\"")
                handleCommand(command)
            },
            onPartial = { partial ->
                if (partial.isNotBlank()) updateNotification("Heard: ${partial.take(48)}")
            },
            onError = { message ->
                Log.w(TAG, message)
                VoiceDiagnostics.error(message)
                updateNotification(message.take(80))
                // A missing offline model or native library must not kill voice.
                if (engine !is SystemSpeechEngine &&
                    message.startsWith(SherpaOnnxEngine.UNAVAILABLE)
                ) {
                    engine = SystemSpeechEngine(this)
                    VoiceDiagnostics.record(engine.name, "fallback after: $message")
                    scheduleRestart(400L)
                }
            }
        )
        updateNotification(getString(R.string.notification_listening))
    }

    /** Stops the recognizer so it no longer holds the microphone, and stops TTS. */
    private fun releaseMicLock() {
        runCatching { engine.stop() }
        runCatching { speaker.stop() }
    }

    /** Strips the wake phrase, then runs the shared agent runner on the heard command. */
    private fun handleCommand(raw: String) {
        AgentController.log("VOICE", "STT_RAW: \"${raw}\"")
        val filtered = SystemSpeechEngine.stripWakePhrase(raw).ifBlank { raw.trim() }
        AgentController.log("VOICE", "FILTERED: \"${filtered}\"")
        if (filtered.isBlank()) {
            askAgain()
            return
        }
        runCommand(filtered)
    }

    /** One command into the shared runner, so voice and typed commands behave the same. */
    private fun runCommand(command: String) {
        if (AgentController.isRunning) {
            Log.i(TAG, "Already working, ignoring \"$command\"")
            return
        }
        releaseMicLock()
        VoiceDiagnostics.record(engine.name, "command: ${command.take(60)}")
        updateNotification("Working on: ${command.take(60)}")

        val started = AgentController.runCommand(command, vault.load(), spoken = true)
        if (!started) {
            Log.w(TAG, "Command was not started")
            scheduleRestart()
        }
    }

    /** The user said only the wake word: beep, say "Yes?" and capture the next sentence. */
    private fun askAgain() {
        if (AgentController.isRunning) return
        releaseMicLock()
        beep()
        speaker.speak("Yes?")
        updateNotification("Yes? Listening for your command...")
        VoiceDiagnostics.record(engine.name, "waiting for the command after the wake word")
        followUpJob?.cancel()
        followUpJob = scope.launch {
            delay(400L)
            var guard = 0
            while (SpeechBus.speaking && guard < 40) {
                delay(100L)
                guard++
            }
            if (!isRunning || AgentController.isRunning) return@launch
            followUp.start(
                onResult = { text ->
                    AgentController.log("VOICE", "STT_RAW: \"$text\"")
                    val filtered = SystemSpeechEngine.stripWakePhrase(text).ifBlank { text.trim() }
                    AgentController.log("VOICE", "FILTERED: \"$filtered\"")
                    if (filtered.isBlank()) scheduleRestart() else runCommand(filtered)
                },
                onError = { message ->
                    VoiceDiagnostics.error(message)
                    updateNotification(message.take(80))
                    scheduleRestart()
                },
                onPartial = { partial ->
                    if (partial.isNotBlank()) updateNotification("Heard: ${partial.take(48)}")
                }
            )
        }
    }

    /** Very short beep, so the user knows Ahian is ready for the command. */
    private fun beep() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 40)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            scope.launch {
                delay(300L)
                runCatching { tone.release() }
            }
        }
    }

    /** Restarts after Ahian finished speaking, plus a 400 ms cooldown. */
    private fun scheduleRestart(delayMs: Long = RESTART_LISTEN_DELAY_MS) {
        restartJob?.cancel()
        restartJob = scope.launch {
            delay(delayMs)
            // Mute listening while Ahian's own TTS speaks, so it never hears itself.
            var guard = 0
            while (SpeechBus.speaking && guard < 100) {
                delay(150L)
                guard++
            }
            delay(TTS_COOLDOWN_MS)
            if (isRunning && !AgentController.isRunning) startListening()
        }
    }

    // ------------------------------------------------------------------ runner events

    override fun onLog(tag: String, text: String) {
        if (tag == "AHAIN" || tag == "TOOL" || tag == "LOCAL") updateNotification(text.take(60))
    }

    override fun onRunning(running: Boolean) {
        if (!running && isRunning) scheduleRestart()
    }

    override fun onFinal(text: String) {
        updateNotification(text.take(80))
    }

    // ------------------------------------------------------------------ foreground

    private fun startInForeground() {
        val notification = buildNotification(getString(R.string.notification_listening))
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            }
        )
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AhianWakeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_listening),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_listening)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        try {
            engine.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "Engine stop failed", t)
        }
        AgentController.removeListener(this)
        restartJob?.cancel()
        followUpJob?.cancel()
        runCatching { followUp.cancel() }
        scope.cancel()
        speaker.shutdown()
        isListening = false
        isRunning = false
        VoiceDiagnostics.state = "stopped"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AhianWake"
        private const val RESTART_LISTEN_DELAY_MS = 600L
        private const val TTS_COOLDOWN_MS = 400L
        const val CHANNEL_ID = "ahian_listening"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.ahian.agent.action.START_LISTENING"
        const val ACTION_STOP = "com.ahian.agent.action.STOP_LISTENING"
        const val EXTRA_VOICE_PROMPT = "voice_prompt"

        @Volatile
        var isRunning: Boolean = false
            private set

        /** True while the microphone loop is running, as opposed to a busy command. */
        @Volatile
        var isListening: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, AhianWakeService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, AhianWakeService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(intent)
            } catch (t: Throwable) {
                Log.w(TAG, "Stop failed, stopping service directly", t)
                context.stopService(Intent(context, AhianWakeService::class.java))
            }
        }

        /** Quick Settings tile and the UI both flip this. */
        fun toggle(context: Context): Boolean {
            return if (isRunning) {
                stop(context)
                false
            } else {
                start(context)
                true
            }
        }
    }
}
