package com.ahian.agent.ui

import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ahian.agent.data.AhianMemoryDb
import com.ahian.agent.data.ApiKeyVault
import com.ahian.agent.data.LlmProvider
import com.ahian.agent.data.MemoryFact
import com.ahian.agent.data.VaultConfig
import com.ahian.agent.llm.AgentEvent
import com.ahian.agent.llm.AhianAgent
import com.ahian.agent.llm.LlmClient
import com.ahian.agent.tools.McpToolRegistry
import com.ahian.agent.tools.SafetyInterceptor
import com.ahian.agent.voice.AhianSpeaker
import com.ahian.agent.voice.AhianWakeService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellableContinuation
import kotlin.coroutines.resume

/** A high-risk tool call waiting for the user's yes/no. */
data class RiskRequest(
    val tool: String,
    val args: String,
    val reason: String,
    val continuation: CancellableContinuation<Boolean>
)

class AhianViewModel(app: Application) : AndroidViewModel(app) {

    private val vault = ApiKeyVault(app)
    private val memoryDb = AhianMemoryDb(app)
    private val httpClient = LlmClient.defaultClient()
    private val llm = LlmClient(httpClient)
    private val registry = McpToolRegistry(app, memoryDb, httpClient)
    private val agent = AhianAgent(llm, registry, memoryDb)
    private val speaker = AhianSpeaker(app)

    val logs = mutableStateListOf<String>()
    val facts = mutableStateListOf<MemoryFact>()

    var isRunning by mutableStateOf(false)
    var isListening by mutableStateOf(false)
    var pendingRisk by mutableStateOf<RiskRequest?>(null)
    var command by mutableStateOf("")
    var configStatus by mutableStateOf("")
    var testing by mutableStateOf(false)

    var providerLabel by mutableStateOf(LlmProvider.OPENAI.label)
    var apiKey by mutableStateOf("")
    var baseUrl by mutableStateOf(LlmProvider.OPENAI.baseUrl)
    var model by mutableStateOf(LlmProvider.OPENAI.model)
    var mcpUrl by mutableStateOf("")
    var showKey by mutableStateOf(false)

    var newFactKey by mutableStateOf("")
    var newFactValue by mutableStateOf("")

    private var agentJob: Job? = null

    init {
        loadConfig()
        refreshFacts()
        installSafetyGate()
        logLine("AHAIN", "Ready. Set up permissions, then add your API key on the BYOK tab.")
    }

    // ------------------------------------------------------------------ config

    fun loadConfig() {
        val config = vault.load()
        providerLabel = config.provider
        apiKey = config.apiKey
        baseUrl = config.baseUrl
        model = config.model
        mcpUrl = config.remoteMcpUrl
        configStatus = if (config.isConfigured) "Loaded saved settings for ${config.provider}." else "No key saved yet."
    }

    fun selectProvider(provider: LlmProvider) {
        providerLabel = provider.label
        if (provider.baseUrl.isNotEmpty()) {
            baseUrl = provider.baseUrl
            model = provider.model
        }
        if (provider == LlmProvider.CUSTOM && baseUrl.isBlank()) {
            baseUrl = ""
            model = model.ifBlank { "gpt-4o-mini" }
        }
    }

    private fun currentConfig(): VaultConfig = VaultConfig(
        provider = providerLabel,
        apiKey = apiKey.trim(),
        baseUrl = baseUrl.trim(),
        model = model.trim(),
        remoteMcpUrl = mcpUrl.trim()
    )

    fun saveConfig() {
        val config = currentConfig()
        if (config.apiKey.isBlank() || config.baseUrl.isBlank() || config.model.isBlank()) {
            configStatus = "Provider, API key, base URL and model are required."
            return
        }
        try {
            vault.save(config)
            configStatus = "Saved. The key is encrypted on this device."
        } catch (t: Throwable) {
            Log.e("AhianViewModel", "Save failed", t)
            configStatus = "Could not save: ${t.message}"
        }
    }

    fun testConnection() {
        if (testing) return
        val config = currentConfig()
        testing = true
        configStatus = "Testing ${config.model} at ${config.endpointBase()}..."
        viewModelScope.launch {
            val result = llm.testConnection(config)
            testing = false
            configStatus = result.fold(
                onSuccess = { "Connection OK. $it" },
                onFailure = { t -> "Connection failed: ${t.message}" }
            )
        }
    }

    // ------------------------------------------------------------------ memory

    fun refreshFacts() {
        facts.clear()
        facts.addAll(memoryDb.allFacts())
    }

    fun addFact() {
        val key = newFactKey.trim()
        val value = newFactValue.trim()
        if (key.isEmpty() || value.isEmpty()) {
            configStatus = "Memory needs both a key and a value."
            return
        }
        memoryDb.saveFact(key, value)
        newFactKey = ""
        newFactValue = ""
        refreshFacts()
    }

    fun deleteFact(key: String) {
        memoryDb.deleteFact(key)
        refreshFacts()
    }

    // ------------------------------------------------------------------ agent

    private fun installSafetyGate() {
        registry.confirmHighRisk = { assessment, tool, args ->
            suspendCancellableCoroutine { continuation ->
                pendingRisk = RiskRequest(
                    tool = tool,
                    args = args.toString(),
                    reason = assessment.reason,
                    continuation = continuation
                )
            }
        }
    }

    fun answerApproval(approved: Boolean) {
        val request = pendingRisk ?: return
        pendingRisk = null
        logLine("SAFETY", if (approved) "User approved ${request.tool}." else "User blocked ${request.tool}.")
        request.continuation.resume(approved)
    }

    fun runCommand(text: String = command) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || isRunning) return
        if (pendingRisk != null) {
            configStatus = "Answer the pending confirmation first."
            return
        }
        val config = currentConfig()
        if (!config.isConfigured) {
            logLine("AHAIN", "Add a provider, API key, base URL and model on the BYOK tab first.")
            return
        }
        command = ""
        isRunning = true
        logLine("YOU", trimmed)
        agentJob = viewModelScope.launch {
            try {
                agent.run(config, trimmed).collect { event ->
                    when (event) {
                        is AgentEvent.Log -> logLine("AHAIN", event.text)
                        is AgentEvent.Step -> logLine("TOOL", event.text)
                        is AgentEvent.StepResult -> logLine("RESULT", "${event.tool} -> ${event.result.take(600)}")
                        is AgentEvent.Final -> {
                            logLine("AHAIN", event.text)
                            speaker.speak(event.text)
                        }
                    }
                }
            } catch (c: CancellationException) {
                logLine("AHAIN", "Stopped.")
                throw c
            } catch (t: Throwable) {
                Log.e("AhianViewModel", "Agent run failed", t)
                logLine("ERROR", t.message ?: t.javaClass.simpleName)
            } finally {
                isRunning = false
            }
        }
    }

    fun stopAgent() {
        agentJob?.cancel()
        agentJob = null
        isRunning = false
    }

    // ------------------------------------------------------------------ voice

    fun changeListening(enabled: Boolean) {
        isListening = enabled
        try {
            if (enabled) {
                AhianWakeService.start(getApplication())
            } else {
                AhianWakeService.stop(getApplication())
            }
        } catch (t: Throwable) {
            Log.e("AhianViewModel", "Wake service toggle failed", t)
            isListening = false
            logLine("ERROR", "Voice service could not start: ${t.message}")
        }
    }

    // ------------------------------------------------------------------ log

    fun logLine(tag: String, text: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        logs.add("$time  $tag  $text")
        while (logs.size > 400) {
            logs.removeAt(0)
        }
    }

    fun clearLog() {
        logs.clear()
    }

    override fun onCleared() {
        super.onCleared()
        agentJob?.cancel()
        speaker.shutdown()
    }

    /** Used by the UI to show tool arguments in the confirmation dialog. */
    fun prettyArgs(args: JSONObject): String = args.toString(2)
}
