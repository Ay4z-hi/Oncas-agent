package com.ahian.agent.llm

import com.ahian.agent.data.AhianMemoryDb
import com.ahian.agent.data.VaultConfig
import com.ahian.agent.tools.McpToolRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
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

    suspend fun chat(config: VaultConfig, messages: JSONArray, tools: JSONArray?): JSONObject =
        withContext(Dispatchers.IO) {
            val url = "${config.endpointBase()}/chat/completions"
            val payload = JSONObject().apply {
                put("model", config.model)
                put("messages", messages)
                put("temperature", 0.2)
                if (tools != null && tools.length() > 0) {
                    put("tools", tools)
                    put("tool_choice", "auto")
                }
            }
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${config.apiKey}")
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

    /** One tiny request to check the key, URL and model. */
    suspend fun testConnection(config: VaultConfig): Result<String> {
        if (!config.isConfigured) return Result.failure(IllegalStateException("Fill in provider, API key, base URL and model."))
        return try {
            val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "Reply with the single word: ok"))
            val payload = JSONObject()
                .put("model", config.model)
                .put("messages", messages)
                .put("temperature", 0)
                .put("max_tokens", 16)
            val request = Request.Builder()
                .url("${config.endpointBase()}/chat/completions")
                .header("Authorization", "Bearer ${config.apiKey}")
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
                        Result.success(if (reply.isEmpty()) "Connected. ${config.model} answered." else "Connected. ${config.model} said: ${reply.take(60)}")
                    }
                }
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * The agent loop: sends the system prompt (with local memory) and the user command, then
 * runs up to 8 LLM steps. Tool calls are executed through [McpToolRegistry] and every
 * step is emitted as an [AgentEvent]. Cancel the collecting coroutine to stop.
 */
class AhianAgent(
    private val llm: LlmClient,
    private val registry: McpToolRegistry,
    private val memory: AhianMemoryDb
) {

    fun run(config: VaultConfig, command: String): Flow<AgentEvent> = flow {
        registry.updateRemote(config.remoteMcpUrl)

        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", buildSystemPrompt()))
        messages.put(JSONObject().put("role", "user").put("content", command))

        val tools = registry.openAiToolSchemas()
        var step = 0

        while (step < MAX_STEPS) {
            currentCoroutineContext().ensureActive()
            step++
            emit(AgentEvent.Log("Thinking (step $step/$MAX_STEPS)..."))

            val response = llm.chat(config, messages, tools)
            val message = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: throw IOException("The provider returned no message.")
            val content = message.optString("content", "").trim()
            val toolCalls = message.optJSONArray("tool_calls")

            if (toolCalls == null || toolCalls.length() == 0) {
                emit(AgentEvent.Final(content.ifEmpty { "(Ahian finished with an empty response.)" }))
                return@flow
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

                emit(AgentEvent.Step("$name(${rawArgs.take(200)})"))
                val result = registry.execute(name, args)
                emit(AgentEvent.StepResult(name, result))

                messages.put(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", callId)
                        .put("name", name)
                        .put("content", result)
                )
            }
        }

        emit(AgentEvent.Final("I stopped after $MAX_STEPS steps. Tell me what to do next."))
    }.flowOn(Dispatchers.IO)

    private fun buildSystemPrompt(): String = buildString {
        appendLine("You are Ahian, an AI agent that controls an Android phone for its owner.")
        appendLine("You act step by step. On each step call one tool, look at the result, then decide the next step.")
        appendLine("Rules:")
        appendLine("- Use read_screen_tree to see the screen before guessing coordinates.")
        appendLine("- Use tap_text when an element has clear text. Use tap_coordinates only when needed.")
        appendLine("- Use open_app with the app name; local app aliases are resolved automatically.")
        appendLine("- Use remember_fact when the user tells you a habit, alias, nickname or preference.")
        appendLine("- High-risk actions (payments, deleting files or accounts, messages to unknown people) may be blocked until the user confirms in the app. If blocked, stop and tell the user.")
        appendLine("- Keep answers short and plain. Answer in the user's language.")
        appendLine()
        append(memory.systemPromptBlock())
    }

    companion object {
        const val MAX_STEPS = 8
    }
}
