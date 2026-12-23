package com.ahian.agent.ui

import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.ahian.agent.agent.AgentController
import com.ahian.agent.data.AhianMemoryDb
import com.ahian.agent.data.ApiKeyVault
import com.ahian.agent.data.LlmProvider
import com.ahian.agent.data.MemoryFact
import com.ahian.agent.data.VaultConfig
import com.ahian.agent.llm.AhianAgent
import com.ahian.agent.llm.LlmClient
import com.ahian.agent.tools.McpToolRegistry
import com.ahian.agent.tools.SafetyInterceptor
import com.ahian.agent.voice.AhianSpeaker
import com.ahian.agent.voice.AhianWakeService
import com.ahian.agent.voice.PushToTalk
import com.ahian.agent.voice.SystemSpeechEngine
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

/** A high-risk tool call waiting for the user's yes/no. */
data class RiskRequest(
    val tool: String,
    val args: String,
    val reason: String,
    val continuation: CancellableContinuation<Boolean>
)

class AhianViewModel(app: Application) : AndroidViewModel(app), AgentController.Listener {

    private val vault = ApiKeyVault(app)
    private val memoryDb = AhianMemoryDb(app)
    private val httpClient = LlmClient.defaultClient()
    private val llm = LlmClient(httpClient)
    private val registry = McpToolRegistry(app, memoryDb, httpClient)
    private val agent = AhianAgent(llm, registry, memoryDb) { registry.installedAppSummary() }
    private val speaker = AhianSpeaker(app)
    private val pushToTalk = PushToTalk(app)

    val logs = mutableStateListOf<String>()
    val facts = mutableStateListOf<MemoryFact>()
    val models = mutableStateListOf<String>()

    var isRunning by mutableStateOf(false)
    var isListening by mutableStateOf(false)
    var pendingRisk by mutableStateOf<RiskRequest?>(null)
    var command by mutableStateOf("")
    var configStatus by mutableStateOf("")
    var testing by mutableStateOf(false)
    var fetchingModels by mutableStateOf(false)
    var showModelSheet by mutableStateOf(false)
    var isPushingToTalk by mutableStateOf(false)
    var liveTranscript by mutableStateOf("")

    var providerLabel by mutableStateOf(LlmProvider.OPENAI.label)
    var apiKey by mutableStateOf("")
    var baseUrl by mutableStateOf(LlmProvider.OPENAI.baseUrl)
    var model by mutableStateOf(LlmProvider.OPENAI.model)
    var mcpUrl by mutableStateOf("")
    var showKey by mutableStateOf(false)

    var newFactKey by mutableStateOf("")
    var newFactValue by mutableStateOf("")

    init {
        loadConfig()
        refreshFacts()
        installSafetyGate()
        // One runner for the Run button, push-to-talk and the wake service.
        AgentController.configure(app, agent, speaker)
        AgentController.addListener(this)
        logLine("AHAIN", "Ready. Set up permissions, then add your API key on the BYOK tab.")
    }

    override fun onLog(tag: String, text: String) {
        logLine(tag, text)
    }

    override fun onRunning(running: Boolean) {
        isRunning = running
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
        models.clear()
    }

    /** Cleans the live text fields so a stray space cannot break a request. */
    private fun sanitizeFields() {
        apiKey = VaultConfig.cleanToken(apiKey)
        baseUrl = VaultConfig.cleanToken(baseUrl)
        model = VaultConfig.cleanToken(model)
        mcpUrl = mcpUrl.trim()
    }

    private fun currentConfig(): VaultConfig = VaultConfig(
        provider = providerLabel,
        apiKey = apiKey,
        baseUrl = baseUrl,
        model = model,
        remoteMcpUrl = mcpUrl
    ).sanitized()

    fun saveConfig(): Boolean {
        sanitizeFields()
        val config = currentConfig()
        if (config.apiKey.isBlank() || config.baseUrl.isBlank() || config.model.isBlank()) {
            configStatus = "Provider, API key, base URL and model are required."
            return false
        }
        return try {
            vault.save(config)
            configStatus = "Saved. The key is encrypted on this device."
            true
        } catch (t: Throwable) {
            Log.e("AhianViewModel", "Save failed", t)
            configStatus = "Could not save: ${t.message}"
            false
        }
    }

    /** Saves the live field values first, then tests exactly those values. */
    fun testConnection() {
        if (testing) return
        if (!saveConfig()) {
            configStatus = "Fix the settings first: ${configStatus}"
            return
        }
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

    /** Loads {baseUrl}/models (or Gemini's model list) into the picker. */
    fun fetchModels() {
        if (fetchingModels) return
        sanitizeFields()
        val config = currentConfig()
        if (config.apiKey.isBlank()) {
            configStatus = "Add your API key before fetching models."
            return
        }
        fetchingModels = true
        configStatus = "Fetching models from ${config.provider}..."
        viewModelScope.launch {
            val result = llm.fetchModels(config)
            fetchingModels = false
            result.fold(
                onSuccess = { list ->
                    models.clear()
                    models.addAll(list)
                    showModelSheet = true
                    configStatus = "Found ${list.size} models. Pick one."
                },
                onFailure = { t ->
                    configStatus = "Model list failed: ${t.message}"
                }
            )
        }
    }

    fun applyModel(name: String) {
        model = VaultConfig.cleanToken(name)
        showModelSheet = false
        configStatus = "Model set to $model. Tap Save to keep it."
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

    /** Typed Run button and voice both land here, then in the shared runner. */
    fun runCommand(text: String = command, spoken: Boolean = false) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || AgentController.isRunning) return
        if (pendingRisk != null) {
            configStatus = "Answer the pending confirmation first."
            return
        }
        if (command == trimmed) command = ""
        AgentController.runCommand(trimmed, currentConfig(), spoken)
    }

    fun stopAgent() {
        AgentController.stop()
    }

    // ------------------------------------------------------------------ voice

    fun changeListening(enabled: Boolean) {
        isListening = enabled
        try {
            if (enabled) {
                AhianWakeService.start(getApplication())
                AhianOverlayService.instance?.setStatus(AhianOverlayService.Status.LISTENING)
            } else {
                AhianWakeService.stop(getApplication())
                AhianOverlayService.instance?.setStatus(AhianOverlayService.Status.IDLE)
            }
        } catch (t: Throwable) {
            Log.e("AhianViewModel", "Wake service toggle failed", t)
            isListening = false
            logLine("ERROR", "Voice service could not start: ${t.message}")
        }
    }

    /** Push-to-talk: one listen, then the transcript runs as a command. */
    fun startPushToTalk() {
        if (isPushingToTalk || AgentController.isRunning) return
        isPushingToTalk = true
        liveTranscript = ""
        logLine("VOICE", "Listening. Speak your command.")
        AhianOverlayService.ensureRunning(getApplication())
            ?.setStatus(AhianOverlayService.Status.LISTENING)
        pushToTalk.start(
            onResult = { text ->
                isPushingToTalk = false
                val cleaned = SystemSpeechEngine.stripWakePhrase(text)
                val spokenCommand = cleaned.ifBlank { text.trim() }
                liveTranscript = ""
                logLine("VOICE", "Heard: $text")
                if (spokenCommand.length < 2) {
                    logLine("VOICE", "No command in that transcript.")
                    AhianOverlayService.instance?.setStatus(AhianOverlayService.Status.IDLE)
                } else {
                    runCommand(spokenCommand, spoken = true)
                }
            },
            onError = { message ->
                isPushingToTalk = false
                liveTranscript = ""
                logLine("VOICE", message)
                AhianOverlayService.instance?.setStatus(AhianOverlayService.Status.IDLE)
            },
            onPartial = { partial ->
                liveTranscript = partial
            }
        )
    }

    /** Release of the hold-to-talk button: end the window, keep waiting for the text. */
    fun stopPushToTalk() {
        // Keep the "Listening" state until the recognizer returns the final text.
        if (!isPushingToTalk) return
        pushToTalk.finish()
    }

    fun cancelPushToTalk() {
        if (!isPushingToTalk) return
        isPushingToTalk = false
        liveTranscript = ""
        pushToTalk.cancel()
        AhianOverlayService.instance?.setStatus(AhianOverlayService.Status.IDLE)
    }

    // ------------------------------------------------------------------ overlay

    fun previewOverlay(): Boolean {
        val started = AhianOverlayService.showPreview(getApplication())
        if (started) logLine("OVERLAY", "Preview shown. The overlay ignores all touches.")
        else logLine("OVERLAY", "Allow \"Display over other apps\" first.")
        return started
    }

    fun showCursor() {
        AhianOverlayService.ensureRunning(getApplication())?.beginSession()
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
        AgentController.removeListener(this)
        pushToTalk.cancel()
        AgentController.stop()
    }

    /** Used by the UI to show tool arguments in the confirmation dialog. */
    fun prettyArgs(args: JSONObject): String = args.toString(2)
}
