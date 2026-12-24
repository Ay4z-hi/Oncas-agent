package com.ahian.agent.tools

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.util.Log
import com.ahian.agent.access.AhianAccessibilityService
import com.ahian.agent.data.AhianMemoryDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Instant local router. It answers the simple, direct commands in under 5 ms with no
 * network and no API cost. Anything complex goes to the cloud agent.
 *
 * Common actions use native Android intents (search, URL, dialer, media), so they finish in
 * one step instead of a slow read-screen-and-tap loop.
 */
object OfflineCommandRouter {

    /** A local answer. [detail] goes to the live log, [reply] is what Ahian says. */
    data class Handled(val reply: String, val detail: String)

    private const val TAG = "AhianRouter"

    /**
     * Returns a result when the command was handled locally, or null when the command
     * must go to the cloud agent.
     */
    suspend fun route(context: Context, command: String): Handled? =
        routeOnce(context, command, allowRoutines = true)

    /**
     * One routing pass. [allowRoutines] is false while a routine's own actions run, so a
     * routine can never call itself again and loop.
     */
    private suspend fun routeOnce(
        context: Context,
        command: String,
        allowRoutines: Boolean
    ): Handled? = withContext(Dispatchers.Main) route@{
        val text = command
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9 ']"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.isEmpty()) return@route null

        // ---- saved routines: zero latency, zero API calls ---------------------------

        if (allowRoutines) {
            val routine = runCatching { AhianMemoryDb(context).findRoutine(text) }.getOrNull()
            if (routine != null) {
                val replies = mutableListOf<String>()
                val details = mutableListOf<String>()
                for (action in routine.actions) {
                    val handled = routeOnce(context, action, allowRoutines = false)
                    if (handled != null) {
                        replies.add(handled.reply)
                        details.add(handled.detail)
                    } else {
                        details.add("skipped: $action")
                    }
                }
                if (replies.isNotEmpty()) {
                    return@route Handled(
                        replies.joinToString(" "),
                        "routine \"${routine.trigger}\" -> ${details.joinToString("; ")}"
                    )
                }
                return@route Handled(
                    "The routine ran, but none of its actions worked.",
                    "routine \"${routine.trigger}\" -> ${details.joinToString("; ")}"
                )
            }
        }

        // ---- cursor test benchmark app ----------------------------------------------

        if (CURSOR_TEST.matches(text)) {
            if (!CursorTestRunner.isInstalled(context)) {
                return@route Handled(
                    "The Cursor Test app is not installed.",
                    "cursor test: com.ahian.cursortest not installed"
                )
            }
            CursorTestRunner.run(context)
            return@route Handled(
                "Running the cursor test.",
                "cursor test: launched and driving the course"
            )
        }

        // ---- instant native intents ------------------------------------------------

        YOUTUBE_SEARCH.matchEntire(text)?.let { match ->
            val query = cleanQuery(match.groupValues[1])
            if (query.isNotEmpty()) {
                return@route NativeIntents.youtubeSearch(context, query)?.let {
                    Handled("Searching YouTube for $query.", it)
                }
            }
        }

        GOOGLE_SEARCH.matchEntire(text)?.let { match ->
            val query = cleanQuery(match.groupValues[1].ifEmpty { match.groupValues[2] })
            if (query.isNotEmpty()) {
                return@route NativeIntents.webSearch(context, query)?.let {
                    Handled("Searching for $query.", it)
                }
            }
        }

        OPEN_AND_SEARCH.matchEntire(text)?.let { match ->
            val app = cleanQuery(match.groupValues[1])
            val query = cleanQuery(match.groupValues[2])
            if (app.isNotEmpty() && query.isNotEmpty()) {
                val target = when {
                    app.contains("youtube") -> NativeIntents.youtubeSearch(context, query)
                    app.contains("google") || app.contains("browser") || app.contains("chrome") ->
                        NativeIntents.googleSearchUrl(context, query)
                    else -> null
                }
                if (target != null) {
                    return@route Handled("Opening $app for $query.", target)
                }
            }
        }

        PLAY_MEDIA.matchEntire(text)?.let { match ->
            val query = cleanQuery(match.groupValues[1]).ifEmpty { "music" }
            return@route NativeIntents.playMedia(context, query)?.let {
                Handled("Playing $query.", it)
            }
        }

        DIAL.matchEntire(text)?.let { match ->
            val target = match.groupValues[1].trim()
            // Only digits: a contact name needs the agent, this path must never guess.
            if (target.any { it.isDigit() }) {
                return@route NativeIntents.dial(context, target)?.let {
                    Handled("Opening the dialer.", it)
                }
            }
        }

        OPEN_SITE.matchEntire(text)?.let { match ->
            val site = cleanQuery(match.groupValues[1])
            val url = SITES[site]
            if (url != null) {
                return@route NativeIntents.openUrl(context, url)?.let {
                    Handled("Opening ${site.replaceFirstChar { c -> c.uppercase() }}.", it)
                }
            }
        }

        // ---- local device actions --------------------------------------------------

        when (text) {
            "go home", "home", "go to home", "go to the home screen", "back to home" -> {
                return@route navigation { it.pressHome() }?.let {
                    Handled("Home.", "home")
                }
            }
            "go back", "back", "navigate back" -> {
                return@route navigation { it.pressBack() }?.let {
                    Handled("Back.", "back")
                }
            }
            "recents", "recent apps", "show recents", "open recents", "recent tasks" -> {
                return@route navigation { it.recents() }?.let {
                    Handled("Recent apps.", "recents")
                }
            }
        }

        SCROLL.matchEntire(text)?.let { match ->
            val direction = match.groupValues[1]
            return@route navigation { service ->
                val result = service.scroll(direction)
                if (result.startsWith("error")) null else result
            }?.let { Handled(if (direction == "down") "Scrolled down." else "Scrolled up.", it) }
        }

        VOLUME.matchEntire(text)?.let { match ->
            val direction = match.groupValues[1]
            return@route setVolume(context, direction)
        }
        if (MUTE.matches(text)) {
            return@route setVolume(context, "mute")
        }

        FLASHLIGHT.matchEntire(text)?.let { match ->
            val word = match.groupValues[1].ifEmpty { match.groupValues[2] }
            return@route flashlight(context, word == "on")
        }

        OPEN_APP.matchEntire(text)?.let { match ->
            return@route openApp(context, match.groupValues[1])
        }
    }

    /** Opens installed apps by name. Simple names only; complex requests go to the agent. */
    private fun openApp(context: Context, rawName: String): Handled? {
        val raw = rawName
            .replace(Regex("\\b(the|app|application|for me|please|now)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (raw.isEmpty()) return null
        // "open whatsapp and send a message" needs the full agent, not a local tap.
        if (raw.contains(" and ") || raw.split(' ').size > 3) return null
        SITES[raw]?.let { url ->
            return NativeIntents.openUrl(context, url)?.let { Handled("Opening $raw.", it) }
        }
        val service = AhianAccessibilityService.instance ?: return null
        val result = service.openAppByName(raw)
        if (result.startsWith("error")) {
            Log.i(TAG, "Local open failed for \"$raw\": $result")
            return null
        }
        return Handled("Opening $raw.", result)
    }

    /** Runs one accessibility call, but keeps the result only when it worked. */
    private fun navigation(action: (AhianAccessibilityService) -> String?): String? {
        val service = AhianAccessibilityService.instance ?: return null
        val result = runCatching { action(service) }.getOrNull() ?: return null
        return if (result.startsWith("error")) null else result
    }

    private fun cleanQuery(raw: String): String = raw
        .replace(Regex("^(?:for|about|the|a|an)\\s+"), "")
        .replace(Regex("\\b(?:please|for me|now|on youtube|on google|in youtube)\\b"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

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

    /** Apps that have a direct URL, so no screen tapping is needed. */
    private val SITES = mapOf(
        "youtube" to "https://www.youtube.com",
        "you tube" to "https://www.youtube.com",
        "google" to "https://www.google.com",
        "maps" to "https://maps.google.com",
        "google maps" to "https://maps.google.com",
        "gmail" to "https://mail.google.com"
    )

    private val CURSOR_TEST = Regex(
        "^(?:(?:run|start|do|launch|begin|take) )?(?:the )?cursor ?test$|^test (?:the )?cursor$"
    )
    private val OPEN_APP = Regex("^(?:please )?(?:open|launch|start|run|go to) (?:the )?(.+?)(?: app)?$")
    private val OPEN_SITE = Regex("^(?:open|launch|go to) (?:the )?(.+?)(?: app| website| site)?$")
    private val OPEN_AND_SEARCH = Regex("^(?:open|launch) (.+?) and (?:search|find|look up) (?:for )?(.+)$")
    private val YOUTUBE_SEARCH = Regex("^(?:search|find|look up|play) (.+?) (?:on|in) youtube$")
    private val GOOGLE_SEARCH = Regex("^(?:search|look up) (.+?) (?:on|in|with) google$|^google (.+)$")
    private val PLAY_MEDIA = Regex("^(?:play|put on) (?:some |the )?(?:music|song|songs)$")
    private val DIAL = Regex("^(?:call|dial|phone) (?:the number )?(.+)$")
    private val SCROLL = Regex("^(?:scroll|swipe) (up|down)$")
    private val VOLUME = Regex("^(?:turn |set )?volume (up|down)$")
    private val MUTE = Regex("^(?:mute|mute volume|volume mute|turn volume off|silence)$")
    private val FLASHLIGHT = Regex(
        "^(?:turn )?(?:the )?(?:flashlight|torch|light) (on|off)$|^(on|off) (?:the )?(?:flashlight|torch)$"
    )
}
