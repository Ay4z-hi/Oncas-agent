package com.ahian.agent.llm

import com.ahian.agent.data.AhianMemoryDb
import com.ahian.agent.data.VaultConfig
import com.ahian.agent.tools.McpToolRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Live events from the agent loop, shown in the UI log. */
sealed interface AgentEvent {
    data class Log(val text: String) : AgentEvent
    data class Step(val text: String) : AgentEvent
    data class StepResult(val tool: String, val result: String) : AgentEvent
    data class Final(val text: String) : AgentEvent
}

/** Thin OpenAI-compatible chat-completions client (BYOK). */
class LlmClient(private val client: OkHttpClient = defaultClient()) {

    suspend fun chat(config: VaultConfig, messages: JSONArray, tools: JSONArray?): JSONObject {
        val clean = config.sanitized()
        return withContext(Dispatchers.IO) {
            val url = "${clean.endpointBase()}/chat/completions"
            val payload = JSONObject().apply {
                put("model", clean.model)
                put("messages", messages)
                put("temperature", 0.2)
                // Short tool-calling JSON and one or two spoken sentences only.
                put("max_tokens", MAX_TOKENS)
                if (tools != null && tools.length() > 0) {
                    put("tools", tools)
                    put("tool_choice", "auto")
                }
            }
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${clean.apiKey}")
                .header("Content-Type", "application/json")
                .header("HTTP-Referer", "https://github.com/Ay4z-hi/Oncas-agent")
                .header("X-Title", "Ahian")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code}: ${body.take(400)}")
                }
                try {
                    JSONObject(body)
                } catch (t: Throwable) {
                    throw IOException("Invalid JSON from provider: ${body.take(200)}")
                }
            }
        }
    }

    /** One tiny request to check the key, URL and model. */
    suspend fun testConnection(config: VaultConfig): Result<String> {
        val clean = config.sanitized()
        if (!clean.isConfigured) return Result.failure(IllegalStateException("Fill in provider, API key, base URL and model."))
        return try {
            val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with the single word: ok"))
            val payload = JSONObject()
                .put("model", clean.model)
                .put("messages", messages)
                .put("temperature", 0)
                .put("max_tokens", 16)
            val request = Request.Builder()
                .url("${clean.endpointBase()}/chat/completions")
                .header("Authorization", "Bearer ${clean.apiKey}")
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            withContext(Dispatchers.IO) {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        Result.failure(IOException("HTTP ${response.code}: ${body.take(300)}"))
                    } else {
                        val reply = JSONObject(body)
                            .optJSONArray("choices")?.optJSONObject(0)
                            ?.optJSONObject("message")?.optString("content").orEmpty().trim()
                        Result.success(if (reply.isEmpty()) "Connected. ${clean.model} answered." else "Connected. ${clean.model} said: ${reply.take(60)}")
                    }
                }
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Lists the models the key can use.
     *
     * Gemini needs its own endpoint (/v1beta/models?key=...); every other
     * OpenAI-compatible provider exposes {baseUrl}/models.
     */
    suspend fun fetchModels(config: VaultConfig): Result<List<String>> {
        val clean = config.sanitized()
        if (clean.apiKey.isBlank()) return Result.failure(IllegalStateException("Add your API key first."))
        return withContext(Dispatchers.IO) {
            try {
                val url = if (clean.isGemini) {
                    "$GEMINI_MODELS_URL?key=${clean.apiKey}"
                } else {
                    "${clean.endpointBase()}/models"
                }
                if (clean.isGemini.not() && clean.endpointBase().isBlank()) {
                    return@withContext Result.failure(IllegalStateException("Add the base URL first."))
                }
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer ${clean.apiKey}")
                    .header("Content-Type", "application/json")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(IOException("HTTP ${response.code}: ${body.take(300)}"))
                    }
                    val parsed = parseModels(body, clean.isGemini)
                    if (parsed.isEmpty()) {
                        Result.failure(IOException("The provider returned no usable models. Type the model name by hand."))
                    } else {
                        Result.success(parsed)
                    }
                }
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }
    }

    private fun parseModels(body: String, gemini: Boolean): List<String> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val data = root.optJSONArray("data") ?: root.optJSONArray("models") ?: return emptyList()
        val names = mutableListOf<String>()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val raw = if (gemini) {
                item.optString("name").removePrefix("models/")
            } else {
                item.optString("id")
            }.trim()
            if (raw.isEmpty()) continue
            if (gemini && !raw.contains("gemini")) continue
            names.add(raw)
        }
        return names.distinct().sorted()
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private const val GEMINI_MODELS_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        // 256 cut long tool-call JSON in half on multi-step requests.
        const val MAX_TOKENS = 1024

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * The agent loop: sends the system prompt (with local memory and installed apps) and the
 * user command, then runs up to [VaultConfig.maxSteps] LLM steps (30 by default). Tool
 * calls are executed through [McpToolRegistry] and every step is emitted as an
 * [AgentEvent]. Cancel the collecting coroutine to stop.
 *
 * When the loop stops before the model is done (step limit or a repeated tool), it keeps
 * the conversation and [resume] continues it, so a long task is never restarted.
 */
class AhianAgent(
    private val llm: LlmClient,
    private val registry: McpToolRegistry,
    private val memory: AhianMemoryDb,
    private val installedApps: () -> String = { "" }
) {

    private val pauseLock = Any()

    /** The exact conversation that stopped, kept so Continue resumes it. */
    @Volatile
    private var pausedMessages: JSONArray? = null

    /** Alias kept for callers that read better as "runCommand". */
    fun runCommand(config: VaultConfig, command: String): Flow<AgentEvent> = run(config, command)

    fun run(config: VaultConfig, command: String): Flow<AgentEvent> = flow {
        registry.updateRemote(config.remoteMcpUrl)
        clearPause()

        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", buildSystemPrompt()))
        messages.put(JSONObject().put("role", "user").put("content", command))

        runLoop(config, messages, config.maxSteps, this)
    }.flowOn(Dispatchers.IO)

    /**
     * Continues the paused conversation exactly where the last run stopped: the whole
     * message list goes back to the model, so the task is not restarted.
     */
    fun resume(config: VaultConfig): Flow<AgentEvent> = flow {
        val saved = takePausedMessages()
        if (saved == null) {
            emit(AgentEvent.Final("There is nothing to continue."))
            return@flow
        }
        registry.updateRemote(config.remoteMcpUrl)
        runLoop(config, saved, config.maxSteps, this)
    }.flowOn(Dispatchers.IO)

    /** True while a paused conversation waits for Continue. */
    fun hasPausedTask(): Boolean = synchronized(pauseLock) { pausedMessages != null }

    fun clearPause() {
        synchronized(pauseLock) { pausedMessages = null }
    }

    private fun storePause(messages: JSONArray) {
        synchronized(pauseLock) { pausedMessages = JSONArray(messages.toString()) }
    }

    private fun takePausedMessages(): JSONArray? = synchronized(pauseLock) {
        pausedMessages.also { pausedMessages = null }
    }

    private suspend fun runLoop(
        config: VaultConfig,
        messages: JSONArray,
        maxSteps: Int,
        out: FlowCollector<AgentEvent>
    ) {
        val tools = registry.openAiToolSchemas()
        var step = 0
        var lastSignature = ""
        var repeatCount = 0

        while (step < maxSteps) {
            currentCoroutineContext().ensureActive()
            step++
            out.emit(AgentEvent.Log("Thinking (step $step/$maxSteps)..."))

            val response = llm.chat(config, messages, tools)
            val message = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: throw IOException("The provider returned no message.")
            val content = message.optString("content", "").trim()
            val toolCalls = message.optJSONArray("tool_calls")

            if (toolCalls == null || toolCalls.length() == 0) {
                out.emit(AgentEvent.Final(content.ifEmpty { "I did not get an answer. Try again." }))
                return
            }

            val assistantEcho = JSONObject().put("role", "assistant")
            if (content.isNotEmpty()) assistantEcho.put("content", content)
            assistantEcho.put("tool_calls", toolCalls)
            messages.put(assistantEcho)

            for (i in 0 until toolCalls.length()) {
                currentCoroutineContext().ensureActive()
                val call = toolCalls.optJSONObject(i) ?: continue
                val callId = call.optString("id")
                val function = call.optJSONObject("function")
                val name = function?.optString("name").orEmpty()
                val rawArgs = function?.optString("arguments").orEmpty().ifBlank { "{}" }
                val args = runCatching { JSONObject(rawArgs) }.getOrElse { JSONObject() }

                out.emit(AgentEvent.Step("$name(${rawArgs.take(200)})"))
                val result = registry.execute(name, args)
                out.emit(AgentEvent.StepResult(name, result))

                messages.put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", callId)
                        .put("name", name)
                        .put("content", result)
                )

                // Loop guard: same tool, same arguments, same screen three times in a
                // row means the model is stuck. Pause instead of burning the budget.
                val signature = "$name|${args.toString()}|${registry.currentScreenHash()}"
                if (signature == lastSignature) {
                    repeatCount++
                } else {
                    lastSignature = signature
                    repeatCount = 1
                }
                if (repeatCount >= REPEAT_LIMIT) {
                    storePause(messages)
                    out.emit(AgentEvent.Final("Stuck repeating $name. Tap Continue to keep going."))
                    return
                }
            }
        }

        storePause(messages)
        out.emit(AgentEvent.Final("Paused at step limit ($step steps). Tap Continue to keep going."))
    }

    private fun buildSystemPrompt(): String = buildString {
        appendLine("You are Ahian, an AI agent that controls an Android phone for its owner.")
        appendLine("You act step by step. On each step call one tool, look at the result, then decide the next step.")
        appendLine("Voice input may contain phonetic speech-to-text typos (e.g., 'gem and i' = 'Gemini', 'son ara' = 'Sonara'). Infer the user's intended installed app/action confidently and execute the tool instead of repeating the words back.")
        appendLine("Rules:")
        appendLine("- Prefer one direct intent tool over slow manual tapping: open_url for a site or a YouTube search, web_search for a question, play_media for music, dial_number for the dialer, open_app for a plain app launch. These finish in one step.")
        appendLine("- Only use read_screen_tree and tap_text/tap_coordinates for navigation inside an app, for example tapping a specific WhatsApp contact or a button with no direct intent.")
        appendLine("- If the user asks to open an app, call open_app at once with the best matching name. Do not ask first.")
        appendLine("- Use read_screen_tree to see the screen before guessing coordinates, and never call it more than twice in a row.")
        appendLine("- After open_app, or after a tap that starts a screen change, call wait_ms with about 600 ms once, then read the screen. Do not loop read_screen_tree to wait for a slow app.")
        appendLine("- Use tap_text when an element has clear text. Use tap_coordinates only when needed.")
        appendLine("- Use list_installed_apps only when you are not sure what is installed.")
        appendLine("- For a multi-step task (for example: open WhatsApp, search for a contact, tap the call button), work step by step: open_app or press_home, then read_screen_tree, then tap_text or type_text, then scroll when the target is not on screen. Check the result of each step before the next one.")
        appendLine("- Every tap, type and scroll moves an on-screen pointer first, so the user sees each action. Prefer tap_text over tap_coordinates, and never skip read_screen_tree before guessing a coordinate.")
        appendLine("- Placing a call or sending a message to a new or risky contact needs the user's confirmation. Ask first, then act.")
        appendLine("- Use remember_fact when the user tells you a habit, alias, nickname or preference.")
        appendLine("- If the user asks to run, start or do the cursor test, or to test the cursor, call open_app with name \"Cursor Test\". Ahian drives the benchmark, reads the scorecard and reports the time and grade.")
        appendLine("- High-risk actions (payments, deleting files or accounts, messages to unknown people) may be blocked until the user confirms in the app. If blocked, stop and tell the user.")
        appendLine("- Reply in 1-2 very short, natural sentences (under about 12 words). No markdown, no bullet lists, never read raw JSON or tool output aloud.")
        appendLine("- Answer in the user's language.")
        appendLine()
        append(memory.systemPromptBlock())
        val apps = installedApps()
        if (apps.isNotBlank()) {
            appendLine()
            appendLine("Installed apps (display names): $apps")
        }
    }

    companion object {
        /** Fires the loop guard on the third identical call in a row. */
        private const val REPEAT_LIMIT = 3
    }
}
