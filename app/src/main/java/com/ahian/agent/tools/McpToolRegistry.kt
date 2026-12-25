package com.ahian.agent.tools

import android.content.Context
import android.util.Log
import com.ahian.agent.access.AhianAccessibilityService
import com.ahian.agent.data.AhianMemoryDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Safety gate. Any tool call that looks like a payment, a deletion, or a message to a
 * person who is not in local memory must be confirmed by the user in the app first.
 */
class SafetyInterceptor {

    enum class Risk { LOW, HIGH }

    data class Assessment(val risk: Risk, val reason: String)

    private val highRiskWords = listOf(
        "pay", "payment", "transfer", "send", "delete", "remove", "uninstall",
        "purchase", "buy", "checkout", "order", "withdraw", "bank", "wallet",
        "otp", "password", "pin", "confirm", "subscribe", "donate"
    )

    private val riskyToolNameHints = listOf(
        "pay", "transfer", "delete", "remove", "send", "purchase", "checkout", "withdraw"
    )

    fun assess(toolName: String, args: JSONObject): Assessment {
        // These open a search, a page, the dialer or the music app. They never act by themselves.
        if (toolName in SAFE_TOOLS) return Assessment(Risk.LOW, "")
        val nameLower = toolName.lowercase()
        val argText = args.toString().lowercase()

        val nameHit = riskyToolNameHints.firstOrNull { nameLower.contains(it) }
        if (nameHit != null) {
            return Assessment(Risk.HIGH, "tool name suggests \"$nameHit\"")
        }
        val wordHit = highRiskWords.firstOrNull { word ->
            Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(argText)
        }
        if (wordHit != null) {
            return Assessment(Risk.HIGH, "arguments mention \"$wordHit\"")
        }
        return Assessment(Risk.LOW, "")
    }

    companion object {
        private val SAFE_TOOLS = setOf("web_search", "open_url", "dial_number", "play_media")
    }
}

/**
 * Tool registry. Exposes OpenAI-compatible JSON schemas for the built-in phone tools and
 * can also proxy tools from an optional remote MCP server (HTTP POST, JSON-RPC 2.0).
 */
class McpToolRegistry(
    context: Context,
    private val memory: AhianMemoryDb,
    private val httpClient: OkHttpClient,
    private val safety: SafetyInterceptor = SafetyInterceptor()
) {
    private val appContext = context.applicationContext

    @Volatile
    private var remoteMcpUrl: String = ""

    /**
     * Called before any high-risk tool runs. Return true to allow, false to block.
     * The UI installs this to show a confirmation dialog. Default is "block".
     */
    @Volatile
    var confirmHighRisk: suspend (assessment: SafetyInterceptor.Assessment, tool: String, args: JSONObject) -> Boolean =
        { _, _, _ -> false }

    fun updateRemote(mcpUrl: String) {
        remoteMcpUrl = mcpUrl.trim()
    }

    /** Hash of the screen as it looked after the last tool call. */
    @Volatile
    private var lastScreenHash: String = ""

    fun currentScreenHash(): String = lastScreenHash

    fun hasRemoteMcp(): Boolean = remoteMcpUrl.isNotBlank()

    // ---------------------------------------------------------------- installed apps

    /**
     * Display names of launchable apps, comma separated. Read from the shared in-memory
     * cache that refreshes on app install and uninstall.
     */
    fun installedAppSummary(): String {
        val cached = InstalledAppsCache.summary()
        if (cached.isNotEmpty()) return cached
        InstalledAppsCache.start(appContext)
        return InstalledAppsCache.summary()
    }

    fun launchableApps(): List<String> {
        val names = InstalledAppsCache.names()
        if (names.isNotEmpty()) return names
        val pm = appContext.packageManager
        return InstalledAppsCache.launchables(appContext)
            .map { it.loadLabel(pm).toString().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
    }

    // ---------------------------------------------------------------- schemas

    fun openAiToolSchemas(): JSONArray {
        val tools = JSONArray()
        tools.put(tool("read_screen_tree", "Read the current screen as compact JSON with visible/clickable/editable nodes.", props { it.put("max_nodes", intProp("Maximum nodes to return (default 80, max 80).")) }, JSONArray()))
        tools.put(tool("open_app", "Open an installed app by its name or alias. Fuzzy matching accepts speech-to-text typos.", props { it.put("name", stringProp("App name or alias, e.g. Firefox")) }, JSONArray().put("name")))
        tools.put(tool("open_url", "Open a URL at once with ACTION_VIEW. A YouTube search URL opens inside the YouTube app. Fastest option for a site or a video.", props { it.put("url", stringProp("Full URL, e.g. https://www.youtube.com/results?search_query=news")) }, JSONArray().put("url")))
        tools.put(tool("web_search", "Search the web at once with ACTION_WEB_SEARCH. Use this for a question or a lookup instead of opening a browser and typing.", props { it.put("query", stringProp("What to search for.")) }, JSONArray().put("query")))
        tools.put(tool("dial_number", "Open the dialer with a number filled in. It never places the call. For a contact by name use the screen tools.", props { it.put("number", stringProp("Phone number, digits only.")) }, JSONArray().put("number")))
        tools.put(tool("play_media", "Ask the music app to play a song or artist at once with MEDIA_PLAY_FROM_SEARCH.", props { it.put("query", stringProp("Song, artist or playlist.")) }, JSONArray().put("query")))
        tools.put(tool("list_installed_apps", "List every installed app display name on this phone.", props { }, JSONArray()))
        tools.put(tool("tap_text", "Tap the first UI element whose text or description contains the target.", props { it.put("target", stringProp("Visible text or content description to tap.")) }, JSONArray().put("target")))
        tools.put(tool("tap_coordinates", "Tap a screen point in pixels.", props { it.put("x", intProp("Horizontal pixel.")).put("y", intProp("Vertical pixel.")) }, JSONArray().put("x").put("y")))
        tools.put(tool("type_text", "Type text into the focused editable field using ACTION_SET_TEXT.", props { it.put("text", stringProp("Text to type.")) }, JSONArray().put("text")))
        tools.put(tool("scroll", "Scroll the screen up or down.", props { it.put("direction", enumStringProp("Scroll direction: up or down.", "up", "down")) }, JSONArray().put("direction")))
        tools.put(tool("wait_ms", "Wait a short moment for an app to load or a screen to change, then read the screen. Use this instead of calling read_screen_tree again and again.", props { it.put("ms", intProp("Milliseconds to wait (200-2000, default 600).")) }, JSONArray()))
        tools.put(tool("press_home", "Go to the device home screen.", props { }, JSONArray()))
        tools.put(tool("press_back", "Send the global back action.", props { }, JSONArray()))
        tools.put(tool("remember_fact", "Save a durable fact about the user, such as an app alias, a contact nickname or a preference.", props { it.put("key", stringProp("Short key, e.g. Browser")).put("value", stringProp("Value, e.g. Firefox")) }, JSONArray().put("key").put("value")))
        tools.put(tool("forget_fact", "Delete a saved fact by key (or by a word in its key or value).", props { it.put("key", stringProp("The fact key or a word from it.")) }, JSONArray().put("key")))
        return tools
    }

    private fun props(build: (JSONObject) -> Unit): JSONObject =
        JSONObject().put("type", "object").apply {
            val p = JSONObject()
            build(p)
            put("properties", p)
            put("additionalProperties", false)
        }

    private fun stringProp(description: String) = JSONObject().put("type", "string").put("description", description)

    private fun intProp(description: String) = JSONObject().put("type", "integer").put("description", description)

    private fun enumStringProp(description: String, vararg values: String) =
        JSONObject().put("type", "string").put("description", description).put("enum", JSONArray().apply { values.forEach { put(it) } })

    private fun tool(name: String, description: String, parameters: JSONObject, required: JSONArray): JSONObject =
        JSONObject().put("type", "function").put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", description)
                .put("parameters", parameters.apply { if (required.length() > 0) put("required", required) })
        )

    // ---------------------------------------------------------------- execute

    /**
     * Runs one tool call. Returns a plain string that is sent back to the LLM as the
     * tool result. Never throws: errors become "error: ..." text.
     */
    suspend fun execute(name: String, args: JSONObject): String {
        val assessment = safety.assess(name, args)
        if (assessment.risk == SafetyInterceptor.Risk.HIGH) {
            val allowed = confirmHighRisk(assessment, name, args)
            if (!allowed) {
                return "blocked: the user did not confirm this high-risk action (${assessment.reason})"
            }
        }

        return try {
            if (name in BUILT_IN_TOOLS) {
                withContext(Dispatchers.Main) {
                    val result = runBuiltIn(name, args)
                    // Freshen the screen hash on the main thread, after the action.
                    lastScreenHash = AhianAccessibilityService.instance?.screenHash().orEmpty()
                    result
                }
            } else if (hasRemoteMcp()) {
                callRemoteTool(name, args)
            } else {
                "error: unknown tool \"$name\""
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Tool $name failed", t)
            "error: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    private suspend fun runBuiltIn(name: String, args: JSONObject): String {
        if (name == "remember_fact") {
            val key = args.optString("key")
            val value = args.optString("value")
            return if (memory.saveFact(key, value)) "remembered: $key -> $value"
            else "error: key and value must not be empty"
        }
        if (name == "forget_fact") {
            val key = args.optString("key").trim()
            if (key.isEmpty()) return "error: key must not be empty"
            val removed = memory.deleteFact(key) || memory.forgetFactFuzzy(key)
            return if (removed) "forgotten: $key" else "error: no fact matched \"$key\""
        }

        // Direct intents need no accessibility service.
        when (name) {
            "open_url" -> {
                val url = args.optString("url").trim()
                if (url.isEmpty()) return "error: url must not be empty"
                return NativeIntents.openUrl(appContext, url)
                    ?: "error: no app can open $url"
            }
            "web_search" -> {
                val query = args.optString("query").trim()
                if (query.isEmpty()) return "error: query must not be empty"
                return NativeIntents.webSearch(appContext, query)
                    ?: "error: no app can search the web"
            }
            "dial_number" -> {
                val number = args.optString("number").trim()
                return NativeIntents.dial(appContext, number)
                    ?: "error: \"$number\" is not a dialable number"
            }
            "play_media" -> {
                val query = args.optString("query").trim()
                return NativeIntents.playMedia(appContext, query)
                    ?: "error: no music app accepted \"$query\""
            }
            "wait_ms" -> {
                val ms = args.optInt("ms", DEFAULT_WAIT_MS).coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)
                delay(ms.toLong())
                return "waited $ms ms"
            }
        }

        val service = AhianAccessibilityService.instance
            ?: return "error: the Ahian Accessibility Service is not enabled. Ask the user to turn it on in Settings > Accessibility."
        return when (name) {
            "read_screen_tree" -> {
                val max = args.optInt("max_nodes", 80).coerceIn(10, 80)
                service.readScreenTreeJson(max)
            }
            "list_installed_apps" -> installedAppSummary().ifEmpty { "error: no launchable apps found" }
            "open_app" -> {
                var query = args.optString("name").trim()
                if (query.isEmpty()) return "error: name must not be empty"
                // Resolve app aliases from local memory first, e.g. "Browser -> Firefox".
                val alias = memory.allFacts().firstOrNull {
                    it.key.equals(query, ignoreCase = true) || it.key.equals("app:$query", ignoreCase = true)
                }
                if (alias != null) query = alias.value
                service.openAppByName(query)
            }
            "tap_text" -> service.tapText(args.optString("target"))
            "tap_coordinates" -> service.tapCoordinates(args.optInt("x"), args.optInt("y"))
            "type_text" -> service.typeText(args.optString("text"))
            "scroll" -> service.scroll(args.optString("direction", "down"))
            "press_home" -> service.pressHome()
            "press_back" -> service.pressBack()
            else -> "error: unknown tool \"$name\""
        }
    }

    // ---------------------------------------------------------------- remote MCP (JSON-RPC 2.0 over HTTP)

    suspend fun listRemoteTools(): String = withContext(Dispatchers.IO) {
        mcpRpc("tools/list", JSONObject()).toString()
    }

    private suspend fun callRemoteTool(name: String, args: JSONObject): String = withContext(Dispatchers.IO) {
        val params = JSONObject().put("name", name).put("arguments", args)
        val response = mcpRpc("tools/call", params)
        val result = response.optJSONObject("result")
        val content = result?.optJSONArray("content")
        if (content != null) {
            val texts = mutableListOf<String>()
            for (i in 0 until content.length()) {
                val item = content.optJSONObject(i) ?: continue
                val text = item.optString("text")
                if (text.isNotEmpty()) texts.add(text)
            }
            if (texts.isNotEmpty()) return@withContext texts.joinToString("\n")
        }
        val error = response.optJSONObject("error")
        if (error != null) return@withContext "error: MCP ${error.optInt("code")} ${error.optString("message")}"
        response.opt("result")?.toString() ?: "error: empty MCP response"
    }

    private fun mcpRpc(method: String, params: JSONObject): JSONObject {
        val url = remoteMcpUrl.trim()
        if (url.isEmpty()) return JSONObject().put("error", JSONObject().put("code", -1).put("message", "no remote MCP URL"))
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", nextId())
            .put("method", method)
            .put("params", params)
        val request = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        httpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                return JSONObject().put(
                    "error",
                    JSONObject().put("code", response.code).put("message", body.take(300))
                )
            }
            return try {
                JSONObject(body)
            } catch (t: Throwable) {
                JSONObject().put("error", JSONObject().put("code", -2).put("message", "invalid JSON: ${body.take(200)}"))
            }
        }
    }

    private val idCounter = java.util.concurrent.atomic.AtomicInteger(1)
    private fun nextId(): Int = idCounter.getAndIncrement()

    companion object {
        private const val TAG = "AhianTools"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val MIN_WAIT_MS = 200
        private const val MAX_WAIT_MS = 2000
        private const val DEFAULT_WAIT_MS = 600

        val BUILT_IN_TOOLS = setOf(
            "read_screen_tree", "open_app", "list_installed_apps", "tap_text", "tap_coordinates",
            "type_text", "scroll", "press_home", "press_back", "remember_fact", "forget_fact",
            "open_url", "web_search", "dial_number", "play_media", "wait_ms"
        )
    }
}
