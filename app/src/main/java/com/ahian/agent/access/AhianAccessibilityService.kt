package com.ahian.agent.access

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.ResolveInfo
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.ahian.agent.data.AppSettings
import com.ahian.agent.tools.InstalledAppsCache
import com.ahian.agent.ui.AhianOverlayService
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ahian's hands. Every phone action goes through this service: screen reading, taps,
 * typing, scrolling, app launch and the global home/back actions.
 *
 * All public methods return a short plain-text result that is fed back to the LLM.
 * Taps and scrolls also move the on-screen virtual cursor.
 */
class AhianAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AhianA11y"
        private const val NAV_GLIDE_WAIT_MS = 200L

        /** Below this score an app name is treated as unknown. */
        const val MATCH_THRESHOLD = 0.62f

        /** Duration of one swipe gesture, and of the cursor glide along it. */
        private const val SWIPE_DURATION_MS = 400L

        @Volatile
        var instance: AhianAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null

        /** Filler words that voice input adds before an app name. */
        private val FILLER_WORDS = listOf(
            "could you", "can you", "please", "would you", "go ahead and",
            "open up", "open", "launch", "start", "run", "show me", "show",
            "the app", "app", "application", "for me", "now", "quickly"
        )

        /** Small words that speech-to-text splits inside an app name. */
        private val SPLIT_WORDS = listOf(" and ", " an ", " in ")

        fun normalize(input: String): String {
            var s = input.lowercase(Locale.ROOT)
            s = s.replace(Regex("[^a-z0-9 ]"), " ")
            for (word in SPLIT_WORDS) s = s.replace(word, "")
            s = s.replace(Regex("\\s+"), " ").trim()
            for (filler in FILLER_WORDS) {
                if (s == filler) return ""
                if (s.startsWith("$filler ")) s = s.removePrefix("$filler ").trim()
            }
            return s.replace(" ", "")
        }

        /** Classic Levenshtein distance, two rows, no allocation per step. */
        fun levenshtein(a: String, b: String): Int {
            if (a == b) return 0
            if (a.isEmpty()) return b.length
            if (b.isEmpty()) return a.length
            var prev = IntArray(b.length + 1) { it }
            var curr = IntArray(b.length + 1)
            for (i in 1..a.length) {
                curr[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    curr[j] = minOf(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
                }
                val swap = prev
                prev = curr
                curr = swap
            }
            return prev[b.length]
        }

        /** 0f..1f similarity that accepts phonetic speech-to-text mistakes. */
        fun similarity(query: String, candidate: String): Float {
            val q = normalize(query)
            val c = normalize(candidate)
            if (q.isEmpty() || c.isEmpty()) return 0f
            if (q == c) return 1f
            val distance = levenshtein(q, c)
            val ratio = 1f - distance.toFloat() / maxOf(q.length, c.length)
            val substringBoost = when {
                c.contains(q) || q.contains(c) -> 0.75f
                else -> 0f
            }
            val prefixBoost = if (q.length >= 3 && c.startsWith(q.take(3))) 0.2f else 0f
            return (maxOf(ratio, substringBoost) + prefixBoost).coerceIn(0f, 1f)
        }
    }

    private val cursorShown = AtomicBoolean(false)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // Fill the shared app cache once, then keep it fresh on install/uninstall.
        InstalledAppsCache.start(this)
        Log.i(TAG, "Accessibility service connected")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    // ---------------------------------------------------------------- screen reading

    /**
     * Reads the active window into compact JSON with short keys:
     * { "package": "...", "nodes": [ {t: text, d: desc, c: clickable, e: editable, x, y}, ... ] }
     * Empty and non-interactive decorative nodes are dropped, so each cloud turn sends
     * far fewer tokens.
     */
    fun readScreenTree(maxNodes: Int = 80): JSONObject {
        val root = rootInActiveWindow
            ?: return JSONObject().put("error", "no active window")
        val nodes = JSONArray()
        val list = mutableListOf<JSONObject>()
        collectNodes(root, list, maxNodes)
        list.forEach { nodes.put(it) }
        val result = JSONObject()
        result.put("package", root.packageName?.toString().orEmpty())
        result.put("node_count", nodes.length())
        result.put("nodes", nodes)
        return result
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<JSONObject>,
        maxNodes: Int
    ) {
        if (node == null || out.size >= maxNodes) return
        val rect = Rect()
        node.getBoundsInScreen(rect)

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val clickable = node.isClickable
        val editable = node.isEditable
        // Only text, description or an interactive node is worth a token.
        val interesting = (text.isNotEmpty() || desc.isNotEmpty() || clickable || editable) &&
            rect.width() > 0 && rect.height() > 0

        if (interesting) {
            val entry = JSONObject()
            if (text.isNotEmpty()) entry.put("t", text.take(100))
            if (desc.isNotEmpty()) entry.put("d", desc.take(100))
            if (clickable) entry.put("c", true)
            if (editable) entry.put("e", true)
            entry.put("x", rect.centerX())
            entry.put("y", rect.centerY())
            out.add(entry)
        }

        for (i in 0 until node.childCount) {
            if (out.size >= maxNodes) return
            collectNodes(node.getChild(i), out, maxNodes)
        }
    }

    /** Returns the visible screen tree as a compact string for tool output. */
    fun readScreenTreeJson(maxNodes: Int = 80): String = readScreenTree(maxNodes).toString()

    /**
     * Short hash of what is on screen right now: package plus the first labels and
     * positions. The agent uses it to see that a repeated tool call changes nothing.
     */
    fun screenHash(maxNodes: Int = 40): String {
        val root = rootInActiveWindow ?: return "no-window"
        val nodes = mutableListOf<JSONObject>()
        collectNodes(root, nodes, maxNodes)
        val builder = StringBuilder(root.packageName?.toString().orEmpty())
        nodes.forEach { node ->
            builder.append(node.optString("t"))
                .append(node.optString("d"))
                .append(node.optInt("x"))
                .append(node.optInt("y"))
        }
        return builder.toString().hashCode().toString()
    }

    // ---------------------------------------------------------------- actions

    fun tapText(target: String): String {
        val wanted = target.trim()
        if (wanted.isEmpty()) return "error: empty target"
        val root = rootInActiveWindow ?: return "error: no active window"
        val match = findNode(root, wanted) ?: return "error: no node matched \"$wanted\""
        val clickable = findClickableSelfOrAncestor(match) ?: match
        val rect = Rect()
        clickable.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
            glideTo(rect.centerX().toFloat(), rect.centerY().toFloat(), ripple = true)
        }

        if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            AppSettings.tick(this)
            return "tapped \"$wanted\""
        }
        if (clickable.isEditable) {
            clickable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        if (rect.width() <= 0 || rect.height() <= 0) {
            return "error: \"$wanted\" has no visible bounds"
        }
        dispatchTap(rect.centerX(), rect.centerY())
        return "tapped \"$wanted\" by gesture at (${rect.centerX()}, ${rect.centerY()})"
    }

    fun tapCoordinates(x: Int, y: Int): String {
        glideTo(x.toFloat(), y.toFloat(), ripple = true)
        return dispatchTap(x, y)
    }

    private fun dispatchTap(x: Int, y: Int): String {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
            .build()
        val dispatched = dispatchGesture(gesture, null, null)
        // The pointer has landed and the tap fires: one crisp tick, if the user wants it.
        if (dispatched) AppSettings.tick(this)
        return if (dispatched) "tapped at ($x, $y)" else "error: gesture was not dispatched"
    }

    fun typeText(text: String): String {
        if (text.isEmpty()) return "error: empty text"
        val root = rootInActiveWindow ?: return "error: no active window"
        val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return "error: no editable field on screen"

        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        return if (ok) "typed ${text.length} characters into the focused field"
        else "error: ACTION_SET_TEXT failed"
    }

    fun scroll(direction: String): String {
        val forward = direction.trim().lowercase(Locale.ROOT) != "up" &&
            direction.trim().lowercase(Locale.ROOT) != "back"
        val root = rootInActiveWindow ?: return "error: no active window"
        val scrollable = findScrollable(root)
        val metrics = resources.displayMetrics
        val centerX = metrics.widthPixels / 2f
        val midY = metrics.heightPixels / 2f

        if (scrollable != null) {
            glideTo(centerX, midY, ripple = false)
            val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (scrollable.performAction(action)) {
                return if (forward) "scrolled down" else "scrolled up"
            }
        }
        // Gesture fallback for lists the tree does not mark as scrollable.
        val fromY = if (forward) metrics.heightPixels * 0.72f else metrics.heightPixels * 0.28f
        val toY = if (forward) metrics.heightPixels * 0.28f else metrics.heightPixels * 0.72f
        val overlay = AhianOverlayService.ensureRunning(this)
        overlay?.glideCursorToAwait(centerX, fromY, ripple = false)
        val path = Path().apply { moveTo(centerX, fromY); lineTo(centerX, toY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, SWIPE_DURATION_MS))
            .build()
        val dispatched = dispatchGesture(gesture, null, null)
        // The pointer travels along the same vector while the swipe runs.
        overlay?.glideCursorAlongAwait(
            centerX, fromY, centerX, toY, durationMs = SWIPE_DURATION_MS
        )
        return if (dispatched) {
            if (forward) "scrolled down by swipe" else "scrolled up by swipe"
        } else {
            "error: gesture was not dispatched"
        }
    }

    /** Display names of every launchable app, from the shared cache. */
    fun launchableApps(): List<String> {
        val cached = InstalledAppsCache.names()
        if (cached.isNotEmpty()) return cached
        val pm = packageManager
        return InstalledAppsCache.launchables(this).map { it.loadLabel(pm).toString().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    private fun launchables(): List<ResolveInfo> = InstalledAppsCache.launchables(this)

    /**
     * Opens an app by loose name. Handles "open gem and i", "geminai" and "son ara"
     * with substring + Levenshtein scoring, so a misheard transcript still lands.
     */
    fun openAppByName(query: String): String {
        val cleaned = normalize(query)
        if (cleaned.isEmpty()) return "error: empty app name"
        val pm = packageManager
        val apps = launchables()

        data class Candidate(val info: ResolveInfo, val label: String, val score: Float)

        val scored = apps.map { info ->
            val label = info.loadLabel(pm).toString()
            val packageName = info.activityInfo.packageName
            val labelScore = similarity(query, label)
            val packageScore = similarity(cleaned, packageName.substringAfterLast('.')) * 0.8f
            Candidate(info, label, maxOf(labelScore, packageScore))
        }.sortedByDescending { it.score }

        val exact = scored.firstOrNull { normalize(it.label) == cleaned }
        val best = exact ?: scored.firstOrNull()
        if (best == null || best.score < MATCH_THRESHOLD) {
            val close = scored.take(3).joinToString(", ") { it.label }
            return "error: no app found for \"$query\". Closest installed apps: $close"
        }

        val launch = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(best.info.activityInfo.packageName, best.info.activityInfo.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            launch.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        return try {
            startActivity(launch)
            if (best.label.equals(query.trim(), ignoreCase = true)) "opened ${best.label}"
            else "opened ${best.label} (matched from \"$query\")"
        } catch (t: Throwable) {
            "error: could not open ${best.label}: ${t.message}"
        }
    }

    fun pressHome(): String {
        val metrics = resources.displayMetrics
        val density = metrics.density
        glideTo(metrics.widthPixels / 2f, metrics.heightPixels - 48f * density, ripple = true)
        sleepQuietly(NAV_GLIDE_WAIT_MS)
        val ok = performGlobalAction(GLOBAL_ACTION_HOME)
        return if (ok) "pressed home" else "error: home action failed"
    }

    fun pressBack(): String {
        val metrics = resources.displayMetrics
        val density = metrics.density
        glideTo(metrics.widthPixels - 32f * density, metrics.heightPixels - 48f * density, ripple = true)
        sleepQuietly(NAV_GLIDE_WAIT_MS)
        val ok = performGlobalAction(GLOBAL_ACTION_BACK)
        return if (ok) "pressed back" else "error: back action failed"
    }

    fun recents(): String {
        val metrics = resources.displayMetrics
        val density = metrics.density
        glideTo(metrics.widthPixels / 2f, metrics.heightPixels - 48f * density, ripple = true)
        sleepQuietly(NAV_GLIDE_WAIT_MS)
        val ok = performGlobalAction(GLOBAL_ACTION_RECENTS)
        return if (ok) "opened recents" else "error: recents action failed"
    }

    // ---------------------------------------------------------------- cursor

    /**
     * Glides the pointer to the target and waits for it to land. Returns true when the
     * pointer reached the point, or when there is no overlay permission (the action
     * still runs, it just has no visual).
     */
    private fun glideTo(x: Float, y: Float, ripple: Boolean): Boolean {
        val overlay = AhianOverlayService.ensureRunning(this) ?: return false
        cursorShown.set(true)
        return overlay.glideCursorToAwait(x, y, ripple)
    }

    private fun sleepQuietly(ms: Long) {
        runCatching { Thread.sleep(ms) }
    }

    // ---------------------------------------------------------------- helpers

    private fun findNode(node: AccessibilityNodeInfo?, target: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        if (text.contains(target, ignoreCase = true) || desc.contains(target, ignoreCase = true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findNode(node.getChild(i), target)
            if (found != null) return found
        }
        return null
    }

    private fun findClickableSelfOrAncestor(start: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var node = start
        var depth = 0
        while (node != null && depth < 8) {
            if (node.isClickable) return node
            node = node.parent
            depth++
        }
        return null
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun findScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val found = findScrollable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

}
