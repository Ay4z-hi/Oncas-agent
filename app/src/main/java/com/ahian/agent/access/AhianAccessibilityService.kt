package com.ahian.agent.access

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * Ahian's hands. Every phone action goes through this service: screen reading, taps,
 * typing, scrolling, app launch and the global home/back actions.
 *
 * All public methods return a short plain-text result that is fed back to the LLM.
 */
class AhianAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "AhianA11y"

        @Volatile
        var instance: AhianAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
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
     * Reads the active window into compact JSON:
     * { "package": "...", "nodes": [ {text, desc, clickable, editable, cx, cy}, ... ] }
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
        val interesting = text.isNotEmpty() || desc.isNotEmpty() || editable || clickable

        if (interesting && rect.width() > 0 && rect.height() > 0) {
            val entry = JSONObject()
            entry.put("text", text.take(120))
            entry.put("desc", desc.take(120))
            entry.put("clickable", clickable)
            entry.put("editable", editable)
            entry.put("cx", rect.centerX())
            entry.put("cy", rect.centerY())
            out.add(entry)
        }

        for (i in 0 until node.childCount) {
            if (out.size >= maxNodes) return
            collectNodes(node.getChild(i), out, maxNodes)
        }
    }

    /** Returns the visible screen tree as a compact string for tool output. */
    fun readScreenTreeJson(maxNodes: Int = 80): String = readScreenTree(maxNodes).toString()

    // ---------------------------------------------------------------- actions

    fun tapText(target: String): String {
        val wanted = target.trim()
        if (wanted.isEmpty()) return "error: empty target"
        val root = rootInActiveWindow ?: return "error: no active window"
        val match = findNode(root, wanted) ?: return "error: no node matched \"$wanted\""
        val clickable = findClickableSelfOrAncestor(match) ?: match
        val rect = Rect()
        clickable.getBoundsInScreen(rect)

        if (clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return "tapped \"$wanted\""
        }
        if (clickable.isEditable) {
            clickable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        if (rect.width() <= 0 || rect.height() <= 0) {
            return "error: \"$wanted\" has no visible bounds"
        }
        tapCoordinates(rect.centerX(), rect.centerY())
        return "tapped \"$wanted\" by gesture at (${rect.centerX()}, ${rect.centerY()})"
    }

    fun tapCoordinates(x: Int, y: Int): String {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 80L))
            .build()
        val dispatched = dispatchGesture(gesture, null, null)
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
        val forward = direction.trim().lowercase() != "up" && direction.trim().lowercase() != "back"
        val root = rootInActiveWindow ?: return "error: no active window"
        val scrollable = findScrollable(root)
        if (scrollable != null) {
            val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (scrollable.performAction(action)) {
                return if (forward) "scrolled down" else "scrolled up"
            }
        }
        // Gesture fallback for lists the tree does not mark as scrollable.
        val metrics = resources.displayMetrics
        val centerX = metrics.widthPixels / 2f
        val fromY = if (forward) metrics.heightPixels * 0.72f else metrics.heightPixels * 0.28f
        val toY = if (forward) metrics.heightPixels * 0.28f else metrics.heightPixels * 0.72f
        val path = Path().apply { moveTo(centerX, fromY); lineTo(centerX, toY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 260L))
            .build()
        val dispatched = dispatchGesture(gesture, null, null)
        return if (dispatched) {
            if (forward) "scrolled down by swipe" else "scrolled up by swipe"
        } else {
            "error: gesture was not dispatched"
        }
    }

    fun openAppByName(query: String): String {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return "error: empty app name"
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

        @Suppress("DEPRECATION")
        val launchables = pm.queryIntentActivities(intent, 0)

        fun labelOf(info: android.content.pm.ResolveInfo): String =
            info.loadLabel(pm).toString()

        val match = launchables.firstOrNull { labelOf(it).lowercase() == q }
            ?: launchables.firstOrNull { labelOf(it).lowercase().startsWith(q) }
            ?: launchables.firstOrNull { labelOf(it).lowercase().contains(q) }
            ?: launchables.firstOrNull { it.activityInfo.packageName.lowercase().contains(q) }
            ?: return "error: no app found for \"$query\""

        val launch = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(match.activityInfo.packageName, match.activityInfo.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            launch.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        return try {
            startActivity(launch)
            "opened ${labelOf(match)}"
        } catch (t: Throwable) {
            "error: could not open ${labelOf(match)}: ${t.message}"
        }
    }

    fun pressHome(): String {
        val ok = performGlobalAction(GLOBAL_ACTION_HOME)
        return if (ok) "pressed home" else "error: home action failed"
    }

    fun pressBack(): String {
        val ok = performGlobalAction(GLOBAL_ACTION_BACK)
        return if (ok) "pressed back" else "error: back action failed"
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
