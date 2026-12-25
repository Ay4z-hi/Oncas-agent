package com.ahian.agent.data

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/** How fast the virtual pointer travels. The factor multiplies the glide time. */
enum class CursorSpeed(val label: String, val factor: Float) {
    FAST("Fast", 0.62f),
    BALANCED("Balanced", 1f),
    HUMAN("Human", 1.45f);

    companion object {
        fun fromName(name: String): CursorSpeed =
            values().firstOrNull { it.name.equals(name.trim(), ignoreCase = true) } ?: BALANCED
    }
}

/**
 * Small on-device settings that do not need encryption: the look of the shell, the
 * cursor motion, the agent behaviour switches and the voice options. The API key stays
 * in the encrypted vault.
 */
object AppSettings {

    private const val TAG = "AhianSettings"
    private const val PREFS = "ahian_settings"
    private const val KEY_HAPTICS = "cursor_haptics_enabled"
    private const val KEY_GLASS = "liquid_glass_enabled"
    private const val KEY_CURSOR = "cursor_enabled"
    private const val KEY_CURVE = "cursor_curved_path"
    private const val KEY_SPEED = "cursor_speed"
    private const val KEY_LABEL = "cursor_label_enabled"
    private const val KEY_ACKS = "instant_spoken_acks"
    private const val KEY_SAFETY = "safety_confirm_dialog"
    private const val KEY_WAKE = "wake_word_enabled"
    private const val KEY_TTS_RATE = "tts_speech_rate"
    private const val FALLBACK_TICK_MS = 12L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------ appearance

    /** Liquid Glass on by default. False draws the matte flat shell. */
    fun glassEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_GLASS, true)

    fun setGlassEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_GLASS, enabled).apply()
    }

    // ------------------------------------------------------------------ cursor

    fun cursorEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_CURSOR, true)

    fun setCursorEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CURSOR, enabled).apply()
    }

    /** Curved Bézier travel. False moves the pointer on a straight line. */
    fun curvedPath(context: Context): Boolean = prefs(context).getBoolean(KEY_CURVE, true)

    fun setCurvedPath(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CURVE, enabled).apply()
    }

    fun cursorSpeed(context: Context): CursorSpeed =
        CursorSpeed.fromName(prefs(context).getString(KEY_SPEED, CursorSpeed.BALANCED.name).orEmpty())

    fun setCursorSpeed(context: Context, speed: CursorSpeed) {
        prefs(context).edit().putString(KEY_SPEED, speed.name).apply()
    }

    /** The small "ahian" label above the pointer tip. */
    fun labelEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_LABEL, true)

    fun setLabelEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LABEL, enabled).apply()
    }

    /** Tactile cursor feedback. On by default, as asked for in Phase 4. */
    fun hapticsEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_HAPTICS, true)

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

    // ------------------------------------------------------------------ agent behaviour

    /** A short spoken "On it" before the cloud round trip. */
    fun instantAcks(context: Context): Boolean = prefs(context).getBoolean(KEY_ACKS, true)

    fun setInstantAcks(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ACKS, enabled).apply()
    }

    /** Ask before a high-risk tool call. */
    fun safetyConfirm(context: Context): Boolean = prefs(context).getBoolean(KEY_SAFETY, true)

    fun setSafetyConfirm(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SAFETY, enabled).apply()
    }

    // ------------------------------------------------------------------ voice

    fun wakeWordEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_WAKE, false)

    fun setWakeWordEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WAKE, enabled).apply()
    }

    /** Text-to-speech rate. 1.0 is the engine default. */
    fun ttsRate(context: Context): Float =
        prefs(context).getFloat(KEY_TTS_RATE, 1f).coerceIn(MIN_TTS_RATE, MAX_TTS_RATE)

    fun setTtsRate(context: Context, rate: Float) {
        prefs(context).edit().putFloat(KEY_TTS_RATE, rate.coerceIn(MIN_TTS_RATE, MAX_TTS_RATE)).apply()
    }

    const val MIN_TTS_RATE = 0.6f
    const val MAX_TTS_RATE = 1.8f
}
