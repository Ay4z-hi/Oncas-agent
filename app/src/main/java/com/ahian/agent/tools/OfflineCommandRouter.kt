package com.ahian.agent.tools

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.util.Log
import com.ahian.agent.access.AhianAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Instant local router. It answers the simple, direct commands in under 5 ms with no
 * network and no API cost. Anything complex goes to the cloud agent.
 */
object OfflineCommandRouter {

    /** A local answer. [detail] goes to the live log, [reply] is what Ahian says. */
    data class Handled(val reply: String, val detail: String)

    private const val TAG = "AhianRouter"

    /**
     * Returns a result when the command was handled locally, or null when the command
     * must go to the cloud agent.
     */
    suspend fun route(context: Context, command: String): Handled? = withContext(Dispatchers.Main) {
        val text = command
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9 ']"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isEmpty()) return@withContext null

        when (text) {
            "go home", "home", "go to home", "go to the home screen", "back to home" -> {
                return@withContext navigation(context) { it.pressHome() }?.let {
                    Handled("Home.", "home")
                }
            }
            "go back", "back", "navigate back" -> {
                return@withContext navigation(context) { it.pressBack() }?.let {
                    Handled("Back.", "back")
                }
            }
            "recents", "recent apps", "show recents", "open recents", "recent tasks" -> {
                return@withContext navigation(context) { it.recents() }?.let {
                    Handled("Recent apps.", "recents")
                }
            }
        }

        SCROLL.matchEntire(text)?.let { match ->
            val direction = match.groupValues[1]
            return@withContext navigation(context) { service ->
                val result = service.scroll(direction)
                if (result.startsWith("error")) null else result
            }?.let { Handled(if (direction == "down") "Scrolled down." else "Scrolled up.", it) }
        }

        VOLUME.matchEntire(text)?.let { match ->
            val direction = match.groupValues[1]
            return@withContext setVolume(context, direction)
        }
        if (MUTE.matches(text)) {
            return@withContext setVolume(context, "mute")
        }

        FLASHLIGHT.matchEntire(text)?.let { match ->
            val word = match.groupValues[1].ifEmpty { match.groupValues[2] }
            return@withContext flashlight(context, word == "on")
        }

        OPEN_APP.matchEntire(text)?.let { match ->
            val raw = match.groupValues[1]
                .replace(Regex("\\b(the|app|application|for me|please|now)\\b"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (raw.isEmpty()) return@withContext null
            // "open whatsapp and send a message" needs the full agent, not a local tap.
            if (raw.contains(" and ") || raw.split(' ').size > 3) return@withContext null
            val service = AhianAccessibilityService.instance ?: return@withContext null
            val result = service.openAppByName(raw)
            if (result.startsWith("error")) {
                Log.i(TAG, "Local open failed for \"$raw\": $result")
                null
            } else {
                Handled("Opening $raw.", result)
            }
        }
    }

    /** Runs one accessibility call, but keeps the result only when it worked. */
    private fun navigation(
        context: Context,
        action: (AhianAccessibilityService) -> String?
    ): String? {
        val service = AhianAccessibilityService.instance ?: return null
        val result = runCatching { action(service) }.getOrNull() ?: return null
        return if (result.startsWith("error")) null else result
    }

    private fun setVolume(context: Context, direction: String): Handled? {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return try {
            when (direction) {
                "up" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    Handled("Volume up.", "volume up -> ${audio.getStreamVolume(AudioManager.STREAM_MUSIC)}")
                }
                "down" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    Handled("Volume down.", "volume down -> ${audio.getStreamVolume(AudioManager.STREAM_MUSIC)}")
                }
                else -> {
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                    Handled("Muted.", "volume muted")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Volume command failed", t)
            null
        }
    }

    private fun flashlight(context: Context, on: Boolean): Handled? {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return null
        return try {
            val id = manager.cameraIdList.firstOrNull { cameraId ->
                val characteristics = manager.getCameraCharacteristics(cameraId)
                characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    characteristics.get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()
            if (id == null) return null
            manager.setTorchMode(id, on)
            if (on) Handled("Light on.", "torch on") else Handled("Light off.", "torch off")
        } catch (t: Throwable) {
            Log.w(TAG, "Torch command failed", t)
            null
        }
    }

    private val OPEN_APP = Regex("^(?:please )?(?:open|launch|start|run|go to) (?:the )?(.+?)(?: app)?$")
    private val SCROLL = Regex("^(?:scroll|swipe) (up|down)$")
    private val VOLUME = Regex("^(?:turn |set )?volume (up|down)$")
    private val MUTE = Regex("^(?:mute|mute volume|volume mute|turn volume off|silence)$")
    private val FLASHLIGHT = Regex(
        "^(?:turn )?(?:the )?(?:flashlight|torch|light) (on|off)$|^(on|off) (?:the )?(?:flashlight|torch)$"
    )
}
