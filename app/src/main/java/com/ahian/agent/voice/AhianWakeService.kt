package com.ahian.agent.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ahian.agent.MainActivity
import com.ahian.agent.R
import com.ahian.agent.data.AhianMemoryDb
import com.ahian.agent.data.ApiKeyVault
import com.ahian.agent.llm.AgentEvent
import com.ahian.agent.llm.AhianAgent
import com.ahian.agent.llm.LlmClient
import com.ahian.agent.tools.McpToolRegistry
import com.ahian.agent.ui.AhianOverlayService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Always-on "Hey Ahian" listener. Runs as a microphone foreground service with a
 * persistent notification.
 *
 * A heard command is not echoed back. It goes straight into the agent loop, so Ahian
 * really acts on it. A short spoken acknowledgment plays at once while the cloud call
 * starts, and the final answer is spoken when the work is done.
 */
class AhianWakeService : Service() {

    private lateinit var engine: WakeWordEngine
    private lateinit var speaker: AhianSpeaker
    private lateinit var vault: ApiKeyVault
    private lateinit var memory: AhianMemoryDb
    private lateinit var registry: McpToolRegistry
    private lateinit var agent: AhianAgent
    private lateinit var llm: LlmClient

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var commandJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        speaker = AhianSpeaker(this)
        engine = SystemSpeechEngine(this)
        vault = ApiKeyVault(this)
        memory = AhianMemoryDb(this)
        llm = LlmClient(LlmClient.defaultClient())
        registry = McpToolRegistry(this, memory, LlmClient.defaultClient())
        agent = AhianAgent(llm, registry, memory) { registry.installedAppSummary() }
        Log.i(TAG, "Wake service created with ${engine.name}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        startInForeground()
        isRunning = true
        AhianOverlayService.ensureRunning(this)

        startListening()

        return START_STICKY
    }

    private fun startListening() {
        engine.start(
            onWake = { command ->
                Log.i(TAG, "Wake phrase detected, command=\"$command\"")
                handleCommand(command)
            },
            onPartial = { partial ->
                if (partial.isNotBlank()) updateNotification("Heard: ${partial.take(48)}")
            }
        )
    }

    /** Stops the mic, acknowledges, then runs the agent loop on the heard command. */
    private fun handleCommand(command: String) {
        if (command.isBlank()) {
            speaker.speak("Yes?")
            return
        }
        if (commandJob?.isActive == true) {
            Log.i(TAG, "Already working, ignoring \"$command\"")
            return
        }

        engine.stop()
        val overlay = AhianOverlayService.instance
        overlay?.setStatus(AhianOverlayService.Status.THINKING)
        // Parallel short ack: the user hears something at once, the cloud call runs.
        speaker.speakAck()
        updateNotification("Working on: ${command.take(60)}")

        commandJob = scope.launch {
            val config = vault.load()
            if (!config.isConfigured) {
                speaker.speak("Add your API key in the Ahian app first.")
                return@launch
            }
            var finalText = ""
            try {
                agent.runCommand(config, command).collect { event ->
                    when (event) {
                        is AgentEvent.Log -> updateNotification("Thinking...")
                        is AgentEvent.Step -> updateNotification("Working: ${event.text.take(56)}")
                        is AgentEvent.StepResult -> Unit
                        is AgentEvent.Final -> {
                            finalText = event.text
                            overlay?.setStatus(AhianOverlayService.Status.SPEAKING)
                            overlay?.showCaption(event.text)
                            speaker.speak(event.text)
                            updateNotification(event.text.take(80))
                        }
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Voice command failed", t)
                val message = "Something went wrong. ${t.message ?: ""}".trim()
                speaker.speak(message)
                updateNotification(message.take(80))
            } finally {
                commandJob = null
                overlay?.setStatus(AhianOverlayService.Status.IDLE)
                if (isRunning) {
                    // Wait a moment so Ahian does not hear its own reply.
                    scope.launch {
                        kotlinx.coroutines.delay(RESTART_LISTEN_DELAY_MS)
                        if (isRunning && commandJob == null) startListening()
                    }
                }
            }
        }
    }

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
        commandJob?.cancel()
        scope.cancel()
        speaker.shutdown()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AhianWake"
        private const val RESTART_LISTEN_DELAY_MS = 1400L
        const val CHANNEL_ID = "ahian_listening"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.ahian.agent.action.START_LISTENING"
        const val ACTION_STOP = "com.ahian.agent.action.STOP_LISTENING"
        const val EXTRA_VOICE_PROMPT = "voice_prompt"

        @Volatile
        var isRunning: Boolean = false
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
    }
}
