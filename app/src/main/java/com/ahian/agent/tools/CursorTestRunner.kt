package com.ahian.agent.tools

import android.content.Context
import android.content.Intent
import android.util.Log
import com.ahian.agent.access.AhianAccessibilityService
import com.ahian.agent.agent.AgentController
import com.ahian.agent.voice.AhianSpeaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

/**
 * Runs the standalone Cursor Test benchmark app (`com.ahian.cursortest`) with the real
 * virtual cursor, then reads the scorecard out loud.
 *
 * The app is a second APK, so Ahian cannot call it in-process. It launches the app and
 * drives it through the AccessibilityService, exactly like a user would.
 */
object CursorTestRunner {

    const val PACKAGE = "com.ahian.cursortest"

    private const val TAG = "AhianCursorTest"
    private const val STEP_DELAY_MS = 420L
    private const val LAUNCH_DELAY_MS = 1800L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    }.getOrDefault(false)

    /** Opens the benchmark app. Returns the log line, or null when it is not installed. */
    fun launch(context: Context): String? {
        val intent = context.packageManager.getLaunchIntentForPackage(PACKAGE)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        } ?: Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            "opened $PACKAGE"
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot open the Cursor Test app", t)
            null
        }
    }

    /**
     * Starts the benchmark and drives the whole course in the background, then speaks
     * one short sentence with the time and the grade.
     */
    fun run(context: Context) {
        val app = context.applicationContext
        scope.launch {
            val service = AhianAccessibilityService.instance
            if (service == null) {
                speak(app, "Turn on the Ahian Accessibility Service first.")
                AgentController.log("ERROR", "Cursor test needs the Accessibility Service.")
                return@launch
            }
            if (launch(app) == null) {
                speak(app, "The Cursor Test app is not installed.")
                AgentController.log("ERROR", "Cursor Test app not installed.")
                return@launch
            }
            AgentController.log("CURSOR TEST", "Started the benchmark. Driving the course now.")
            delay(LAUNCH_DELAY_MS)

            if (!tapWhenVisible(service, "Start Test", 4000L)) {
                speak(app, "I could not start the cursor test.")
                return@launch
            }
            for (target in 1..3) {
                tapWhenVisible(service, "Target $target", 4000L)
            }

            // Text input: focus the field, set the exact code, then verify.
            if (tapWhenVisible(service, "Type code", 3000L)) {
                service.typeText("ahian")
                delay(STEP_DELAY_MS)
            } else {
                service.typeText("ahian")
            }
            tapWhenVisible(service, "Verify", 3000L)

            // Toggle: the switch may need a second nudge when Compose exposes no click.
            tapWhenVisible(service, "Enable Boost", 3000L)
            if (!screenTexts(service).any { it.contains("Boost on", true) }) {
                tapWhenVisible(service, "Enable Boost", 1500L)
            }
            tapWhenVisible(service, "Continue", 3000L)

            // Scroll hunt: swipe down until the finish button is on screen.
            var reachedFinish = false
            for (step in 0 until 8) {
                if (tapWhenVisible(service, "Finish Test", 600L)) {
                    reachedFinish = true
                    break
                }
                service.scroll("down")
                delay(STEP_DELAY_MS)
            }
            if (!reachedFinish) {
                speak(app, "I could not reach the Finish Test button.")
                AgentController.log("ERROR", "Cursor test did not reach the finish button.")
                return@launch
            }

            delay(900L)
            val text = screenTexts(service).joinToString(" ")
            val grade = Regex("Grade\\s*([SABC])").find(text)?.groupValues?.get(1)
            val ms = Regex("(\\d+)\\s*ms").find(text)?.groupValues?.get(1)?.toLongOrNull()
            val seconds = ms?.let { String.format(Locale.US, "%.2f", it / 1000.0) }

            val reply = when {
                grade != null && seconds != null ->
                    "Cursor test finished in $seconds seconds, grade $grade."
                grade != null -> "Cursor test finished. Grade $grade."
                else -> "The cursor test finished, but I could not read the score."
            }
            AgentController.log("CURSOR TEST", reply)
            speak(app, reply)
        }
    }

    /** Taps the first visible element whose text or description contains [label]. */
    private suspend fun tapWhenVisible(
        service: AhianAccessibilityService,
        label: String,
        timeoutMs: Long
    ): Boolean {
        var waited = 0L
        while (waited <= timeoutMs) {
            if (screenTexts(service).any { it.contains(label, ignoreCase = true) }) {
                val result = service.tapText(label)
                delay(STEP_DELAY_MS)
                if (!result.startsWith("error")) return true
            }
            delay(200L)
            waited += 200L
        }
        return false
    }

    /** All visible text and descriptions, read from the compact screen tree. */
    private fun screenTexts(service: AhianAccessibilityService): List<String> {
        val tree = runCatching { JSONObject(service.readScreenTreeJson(80)) }.getOrNull()
            ?: return emptyList()
        val nodes = tree.optJSONArray("nodes") ?: return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until nodes.length()) {
            val node = nodes.optJSONObject(i) ?: continue
            node.optString("t").takeIf { it.isNotBlank() }?.let { out.add(it) }
            node.optString("d").takeIf { it.isNotBlank() }?.let { out.add(it) }
        }
        return out
    }

    private fun speak(context: Context, text: String) {
        runCatching { AhianSpeaker(context).speak(text) }
            .onFailure { Log.w(TAG, "Speech failed", it) }
    }
}
