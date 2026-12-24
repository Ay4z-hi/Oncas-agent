package com.ahian.agent.data

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * Small on-device settings that do not need encryption. Today it holds one quiet
 * toggle: the tactile tick that fires when the virtual cursor lands on a tap.
 */
object AppSettings {

    private const val TAG = "AhianSettings"
    private const val PREFS = "ahian_settings"
    private const val KEY_HAPTICS = "cursor_haptics_enabled"
    private const val FALLBACK_TICK_MS = 12L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Tactile cursor feedback. On by default, as asked for in Phase 4. */
    fun hapticsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HAPTICS, true)

    fun setHapticsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HAPTICS, enabled).apply()
    }

    /** One crisp tick. Safe API 29+ check, with a short pulse below that. */
    fun tick(context: Context) {
        if (!hapticsEnabled(context)) return
        val vibrator = vibrator(context) ?: return
        if (!vibrator.hasVibrator()) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vibrator.vibrate(
                    VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(FALLBACK_TICK_MS)
            }
        }.onFailure { Log.w(TAG, "Tick failed", it) }
    }

    private fun vibrator(context: Context): Vibrator? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            manager?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    } catch (t: Throwable) {
        Log.w(TAG, "No vibrator", t)
        null
    }
}
