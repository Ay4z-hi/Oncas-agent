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

/**
 * Always-on "Hey Ahian" listener. Runs as a microphone foreground service with a
 * persistent notification. The wake engine is pluggable; the default is the on-device
 * Android SpeechRecognizer.
 */
class AhianWakeService : Service() {

    private lateinit var engine: WakeWordEngine
    private lateinit var speaker: AhianSpeaker

    override fun onCreate() {
        super.onCreate()
        createChannel()
        speaker = AhianSpeaker(this)
        engine = SystemSpeechEngine(this)
        Log.i(TAG, "Wake service created with ${engine.name}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        startInForeground()
        isRunning = true

        engine.start(
            onWake = { command ->
                Log.i(TAG, "Wake phrase detected, command=\"$command\"")
                speaker.speak(if (command.isBlank()) "Yes?" else "On it.")
                openAppWithCommand(command)
            },
            onPartial = { partial ->
                if (partial.isNotBlank()) updateNotification("Heard: ${partial.take(48)}")
            }
        )

        return START_STICKY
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

    private fun openAppWithCommand(command: String) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_VOICE_PROMPT, command)
        }
        try {
            startActivity(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "Could not open MainActivity", t)
        }
    }

    override fun onDestroy() {
        try {
            engine.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "Engine stop failed", t)
        }
        speaker.shutdown()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "AhianWake"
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
