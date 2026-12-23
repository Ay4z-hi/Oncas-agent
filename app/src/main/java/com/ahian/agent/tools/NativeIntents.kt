package com.ahian.agent.tools

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.app.SearchManager
import android.util.Log
import java.net.URLEncoder

/**
 * Instant native Android intents. One `startActivity` call, no screen reading, no cloud
 * round trip, typically well under 200 ms.
 *
 * Every function returns the detail line for the log, or null when nothing handled it.
 */
object NativeIntents {

    private const val TAG = "AhianIntents"

    /** Google search through the system search intent, browser URL as the fallback. */
    fun webSearch(context: Context, query: String): String? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        val intent = Intent(Intent.ACTION_WEB_SEARCH).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(SearchManager.QUERY, clean)
        }
        if (start(context, intent)) return "web search: $clean"
        return openUrl(context, "https://www.google.com/search?q=${encode(clean)}")
    }

    /** Opens a URL, for example the YouTube search results page inside the YouTube app. */
    fun openUrl(context: Context, url: String): String? {
        val clean = url.trim().let { if (it.startsWith("http", true)) it else "https://$it" }
        if (clean.length < 8) return null
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(clean)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (start(context, intent)) "opened $clean" else null
    }

    fun youtubeSearch(context: Context, query: String): String? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        return openUrl(context, "https://www.youtube.com/results?search_query=${encode(clean)}")
    }

    fun googleSearchUrl(context: Context, query: String): String? =
        openUrl(context, "https://www.google.com/search?q=${encode(query.trim())}")

    /** Opens the dialer with the number filled in. It never places the call by itself. */
    fun dial(context: Context, target: String): String? {
        val digits = target.filter { it.isDigit() || it == '+' }
        if (digits.count { it.isDigit() } < 3) return null
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (start(context, intent)) "dialer: $digits" else null
    }

    /** Asks the default music app to play a search, with a YouTube search as the fallback. */
    fun playMedia(context: Context, query: String): String? {
        val clean = query.trim()
        if (clean.isEmpty()) return null
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(SearchManager.QUERY, clean)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        }
        if (start(context, intent)) return "play media: $clean"
        return youtubeSearch(context, clean)?.let { "play (YouTube): $clean" }
    }

    private fun start(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (t: ActivityNotFoundException) {
        Log.i(TAG, "No app for ${intent.action}")
        false
    } catch (t: Throwable) {
        Log.w(TAG, "Intent failed for ${intent.action}", t)
        false
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
}
