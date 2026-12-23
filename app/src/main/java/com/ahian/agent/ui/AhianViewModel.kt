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
import com.ahian.agent.voice.PushToTalk
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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

class AhianViewModel(app: Application) : AndroidViewModel(app) {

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

    var providerLabel by mutableStateOf(LlmProvider.OPENAI.label)
    var apiKey by mutableStateOf("")
    var baseUrl by mutableStateOf(LlmProvider.OPENAI.baseUrl)
    var model by mutableStateOf(LlmProvider.OPENAI.model)
    var mcpUrl by mutableStateOf("")
    var showKey by mutableStateOf(false)

    var newFactKey by mutableStateOf("")
    var newFactValue by mutableStateOf("")

    private var agentJob: Job? = null
    private var hideCursorJob: Job? = null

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

    fun runCommand(text: String = command, spoken: Boolean = false) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || isRunning) return
        if (pendingRisk != null) {
            configStatus = "Answer the pending confirmation first."
            return
        }
        val config = currentConfig()
        if (!config.isConfigured) {
            val message = "Add a provider, API key, base URL and model on the BYOK tab first."
            logLine("AHAIN", message)
            if (spoken) speaker.speak(message)
            return
        }
        command = ""
        isRunning = true
        logLine("YOU", trimmed)

        // Short local acknowledgment in parallel with the cloud call.
        if (spoken) speaker.speakAck()
        AhianOverlayService.instance?.setStatus(AhianOverlayService.Status.THINKING)
        showCursor()

        agentJob = viewModelScope.launch {
            try {
                agent.runCommand(config, trimmed).collect { event ->
                    when (event) {
                        is AgentEvent.Log -> logLine("AHAIN", event.text)
                        is AgentEvent.Step -> logLine("TOOL", event.text)
                        is AgentEvent.StepResult -> logLine("RESULT", "${event.tool} -> ${event.result.take(600)}")
                        is AgentEvent.Final -> {
                            logLine("AHAIN", event.text)
                            AhianOverlayService.instance?.setStatus(AhianOverlayService.Status.SPEAKING)
                            AhianOverlayService.instance?.showCaption(event.text)
                            speaker.speak(event.text)
                            hideCursorSoon()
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
                hideCursorSoon()
                AhianOverlayService.instance?.setStatus(AhianOverlayService.Status.IDLE)
            }
        }
    }

    fun stopAgent() {
        agentJob?.cancel()
        agentJob = null
        isRunning = false
        AhianOverlayService.instance?.setStatus(AhianOverlayService.Status.IDLE)
        AhianOverlayService.instance?.hideCursor()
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
        if (isPushingToTalk || isRunning) return
        isPushingToTalk = true
        logLine("VOICE", "Listening. Speak your command.")
        AhianOverlayService.instance?.setStatus(AhianOverlayService.Status.LISTENING)
        pushToTalk.start(
            onResult = { text ->
                isPushingToTalk = false
                logLine("VOICE", "Heard: $text")
                runCommand(text, spoken = true)
            },
            onError = { message ->
                isPushingToTalk = false
                logLine("VOICE", message)
                AhianOverlayService.instance?.setStatus(AhianOverlayService.Status.IDLE)
            }
        )
    }

    /** Release of the hold-to-talk button: end the window, keep waiting for the text. */
    fun stopPushToTalk() {
        if (!isPushingToTalk) return
        pushToTalk.finish()
    }

    fun cancelPushToTalk() {
        if (!isPushingToTalk) return
        isPushingToTalk = false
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
        hideCursorJob?.cancel()
        val width = getApplication<Application>().resources.displayMetrics.widthPixels
        val height = getApplication<Application>().resources.displayMetrics.heightPixels
        AhianOverlayService.ensureRunning(getApplication())
            ?.animateCursorTo(width * 0.5f, height * 0.5f, showRipple = false)
    }

    private fun hideCursorSoon() {
        val overlay = AhianOverlayService.instance ?: return
        hideCursorJob?.cancel()
        hideCursorJob = viewModelScope.launch {
            kotlinx.coroutines.delay(1400L)
            overlay.hideCursor()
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
        pushToTalk.cancel()
        speaker.shutdown()
    }

    /** Used by the UI to show tool arguments in the confirmation dialog. */
    fun prettyArgs(args: JSONObject): String = args.toString(2)
}
