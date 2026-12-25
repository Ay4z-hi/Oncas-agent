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
import com.ahian.agent.data.AppSettings
import com.ahian.agent.data.CursorSpeed
import com.ahian.agent.data.LlmProvider
import com.ahian.agent.data.MemoryFact
import com.ahian.agent.data.Routine
import com.ahian.agent.data.VaultConfig
import com.ahian.agent.llm.AhianAgent
import com.ahian.agent.llm.LlmClient
import com.ahian.agent.tools.McpToolRegistry
import com.ahian.agent.tools.SafetyInterceptor
import com.ahian.agent.voice.AhianSpeaker
import com.ahian.agent.voice.AhianWakeService
import com.ahian.agent.voice.ModelStore
import com.ahian.agent.voice.OfflineModels
import com.ahian.agent.voice.PushToTalk
import com.ahian.agent.voice.SherpaBridge
import com.ahian.agent.voice.SystemSpeechEngine
import com.ahian.agent.voice.VoiceDiagnostics
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

/** One row in the model manager. */
data class ModelUi(
    val id: String,
    val label: String,
    val approxSizeMb: Int,
    val installed: Boolean,
    val onDisk: String,
    val progress: Float,
    val busy: Boolean
)

/** One finished command with its measured speed and its source. */
data class CommandRecord(
    val command: String,
    val durationMs: Long,
    val source: String,
    val reply: String
)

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
    private val modelStore = ModelStore(app)

    val logs = mutableStateListOf<String>()
    val facts = mutableStateListOf<MemoryFact>()
    val routines = mutableStateListOf<Routine>()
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
    var modelUi by mutableStateOf<List<ModelUi>>(emptyList())

    var providerLabel by mutableStateOf(LlmProvider.OPENAI.label)
    var apiKey by mutableStateOf("")
    var baseUrl by mutableStateOf(LlmProvider.OPENAI.baseUrl)
    var model by mutableStateOf(LlmProvider.OPENAI.model)
    var mcpUrl by mutableStateOf("")
    var showKey by mutableStateOf(false)

    /** Step budget for one command: 15, 30 or 50. */
    var maxSteps by mutableStateOf(VaultConfig.DEFAULT_MAX_STEPS)

    /** True while a paused command waits for Continue. */
    var canContinue by mutableStateOf(false)

    var newFactKey by mutableStateOf("")
    var newFactValue by mutableStateOf("")

    var newRoutineTrigger by mutableStateOf("")
    var newRoutineActions by mutableStateOf("")

    /** Last 10 finished commands, newest first, with their exact speed. */
    var history by mutableStateOf<List<CommandRecord>>(emptyList())

    /** Quiet tactile tick when the cursor lands on a tap. */
    var hapticsEnabled by mutableStateOf(true)

    // ------------------------------------------------------- Phase 5 settings state

    /** Liquid Glass shell. False shows the matte flat shell. */
    var glassEnabled by mutableStateOf(true)

    var cursorEnabled by mutableStateOf(true)

    /** Curved Bézier travel for the virtual pointer. */
    var curvedPath by mutableStateOf(true)

    var cursorSpeed by mutableStateOf(CursorSpeed.BALANCED)

    /** The small "ahian" label above the pointer tip. */
    var showLabel by mutableStateOf(true)

    var instantAcks by mutableStateOf(true)

    var safetyConfirm by mutableStateOf(true)

    var wakeWord by mutableStateOf(false)

    var ttsRate by mutableStateOf(1f)

    init {
        loadConfig()
        refreshFacts()
        refreshRoutines()
        hapticsEnabled = AppSettings.hapticsEnabled(app)
        glassEnabled = AppSettings.glassEnabled(app)
        cursorEnabled = AppSettings.cursorEnabled(app)
        curvedPath = AppSettings.curvedPath(app)
        cursorSpeed = AppSettings.cursorSpeed(app)
        showLabel = AppSettings.labelEnabled(app)
        instantAcks = AppSettings.instantAcks(app)
        safetyConfirm = AppSettings.safetyConfirm(app)
        wakeWord = AppSettings.wakeWordEnabled(app)
        ttsRate = AppSettings.ttsRate(app)
        speaker.setRate(ttsRate)
        refreshModels()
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

    override fun onFinal(text: String) {
        canContinue = text.startsWith("Paused at step limit") || text.startsWith("Stuck repeating")
    }

    override fun onCommandDone(command: String, durationMs: Long, source: String, reply: String) {
        history = (listOf(CommandRecord(command, durationMs, source, reply)) + history).take(10)
    }

    // ------------------------------------------------------------------ config

    fun loadConfig() {
        val config = vault.load()
        providerLabel = config.provider
        apiKey = config.apiKey
        baseUrl = config.baseUrl
        model = config.model
        mcpUrl = config.remoteMcpUrl
        maxSteps = config.maxSteps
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
        remoteMcpUrl = mcpUrl,
        maxSteps = maxSteps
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

    /** Changes the step budget and saves it with the rest of the BYOK settings. */
    fun chooseMaxSteps(steps: Int) {
        maxSteps = VaultConfig.coerceSteps(steps)
        if (currentConfig().isConfigured) saveConfig()
    }

    fun applyModel(name: String) {
        model = VaultConfig.cleanToken(name)
        showModelSheet = false
        configStatus = "Model set to $model. Tap Save to keep it."
    }

    // ------------------------------------------------------------------ offline models

    fun refreshModels() {
        modelUi = OfflineModels.all.map { spec ->
            val existing = modelUi.firstOrNull { it.id == spec.id }
            ModelUi(
                id = spec.id,
                label = spec.label,
                approxSizeMb = spec.approxSizeMb,
                installed = modelStore.isInstalled(spec),
                onDisk = modelStore.sizeLabel(spec),
                progress = if (modelStore.isInstalled(spec)) 1f else 0f,
                busy = existing?.busy == true
            )
        }
    }

    fun downloadModel(id: String) {
        val spec = OfflineModels.all.firstOrNull { it.id == id } ?: return
        if (modelUi.firstOrNull { it.id == id }?.busy == true) return
        modelUi = modelUi.map { if (it.id == id) it.copy(busy = true, progress = 0f) else it }
        logLine("MODEL", "Downloading ${spec.shortName} (~${spec.approxSizeMb} MB)...")
        viewModelScope.launch {
            val result = modelStore.download(spec) { progress ->
                modelUi = modelUi.map { if (it.id == id) it.copy(progress = progress) else it }
            }
            result.fold(
                onSuccess = { dir ->
                    logLine("MODEL", "${spec.shortName} ready in ${dir.name}.")
                    configStatus = "${spec.shortName} model installed."
                },
                onFailure = { t ->
                    logLine("MODEL", "${spec.shortName} download failed: ${t.message}")
                    configStatus = "${spec.shortName} download failed: ${t.message}"
                }
            )
            modelUi = modelUi.map { if (it.id == id) it.copy(busy = false) else it }
            refreshModels()
        }
    }

    fun deleteModel(id: String) {
        val spec = OfflineModels.all.firstOrNull { it.id == id } ?: return
        modelStore.delete(spec)
        logLine("MODEL", "${spec.shortName} model deleted.")
        refreshModels()
    }

    /** Exact voice state, shown in the collapsed Diagnostics section. */
    fun diagnostics(): List<Pair<String, String>> {
        val offlineReady = modelStore.isInstalled(OfflineModels.keywordSpotting) &&
            modelStore.isInstalled(OfflineModels.speechToText)
        return listOf(
            "Listening" to if (AhianWakeService.isRunning) "on" else "off",
            "Wake engine" to VoiceDiagnostics.engineName,
            "Engine state" to VoiceDiagnostics.state,
            "Last voice error" to VoiceDiagnostics.lastError,
            "Wake word model" to modelStore.sizeLabel(OfflineModels.keywordSpotting),
            "Speech-to-text model" to modelStore.sizeLabel(OfflineModels.speechToText),
            "Offline path" to if (offlineReady && SherpaBridge.isAvailable) "ready" else "not active",
            "Command runner" to if (AgentController.isRunning) "running" else "idle"
        )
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

    // ------------------------------------------------------------------ routines

    fun refreshRoutines() {
        routines.clear()
        routines.addAll(memoryDb.allRoutines())
    }

    /** Adds a macro such as "night mode" -> "flashlight off, volume down, go home". */
    fun addRoutine() {
        val trigger = newRoutineTrigger.trim()
        val actions = newRoutineActions.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (trigger.isEmpty() || actions.isEmpty()) {
            configStatus = "A routine needs a trigger and at least one action, separated by commas."
            return
        }
        memoryDb.saveRoutine(trigger, actions)
        newRoutineTrigger = ""
        newRoutineActions = ""
        refreshRoutines()
    }

    fun deleteRoutine(trigger: String) {
        memoryDb.deleteRoutine(trigger)
        refreshRoutines()
    }

    // ------------------------------------------------------------------ haptics

    fun setHaptics(enabled: Boolean) {
        hapticsEnabled = enabled
        AppSettings.setHapticsEnabled(getApplication(), enabled)
    }

    // ------------------------------------------------------------------ settings tab

    fun useGlass(enabled: Boolean) {
        glassEnabled = enabled
        AppSettings.setGlassEnabled(getApplication(), enabled)
    }

    fun useCursor(enabled: Boolean) {
        cursorEnabled = enabled
        AppSettings.setCursorEnabled(getApplication(), enabled)
    }

    fun useCurvedPath(enabled: Boolean) {
        curvedPath = enabled
        AppSettings.setCurvedPath(getApplication(), enabled)
    }

    fun chooseCursorSpeed(speed: CursorSpeed) {
        cursorSpeed = speed
        AppSettings.setCursorSpeed(getApplication(), speed)
    }

    fun useLabel(enabled: Boolean) {
        showLabel = enabled
        AppSettings.setLabelEnabled(getApplication(), enabled)
    }

    fun useAcks(enabled: Boolean) {
        instantAcks = enabled
        AppSettings.setInstantAcks(getApplication(), enabled)
    }

    fun useSafetyConfirm(enabled: Boolean) {
        safetyConfirm = enabled
        AppSettings.setSafetyConfirm(getApplication(), enabled)
    }

    fun useWakeWord(enabled: Boolean) {
        wakeWord = enabled
        AppSettings.setWakeWordEnabled(getApplication(), enabled)
        changeListening(enabled)
    }

    fun chooseTtsRate(rate: Float) {
        ttsRate = rate
        AppSettings.setTtsRate(getApplication(), rate)
        speaker.setRate(rate)
    }

    /** Runs a past command again, so two speeds are easy to compare. */
    fun rerun(record: CommandRecord) {
        if (AgentController.isRunning) return
        runCommand(record.command)
    }

    // ------------------------------------------------------------------ agent

    private fun installSafetyGate() {
        registry.confirmHighRisk = { assessment, tool, args ->
            if (!safetyConfirm) {
                // The user turned the dialog off in Settings.
                true
            } else {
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
        canContinue = false
        AgentController.runCommand(trimmed, currentConfig(), spoken)
    }

    /** Continues the paused task from the exact step where it stopped. */
    fun continueAgent() {
        if (AgentController.isRunning) return
        if (!AgentController.canContinue()) {
            canContinue = false
            logLine("AHAIN", "There is nothing to continue.")
            return
        }
        canContinue = false
        AgentController.continueCommand(currentConfig())
    }

    fun stopAgent() {
        AgentController.stop()
    }

    // ------------------------------------------------------------------ voice

    fun changeListening(enabled: Boolean) {
        isListening = enabled
        wakeWord = enabled
        AppSettings.setWakeWordEnabled(getApplication(), enabled)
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

    /** Push-to-talk: one listen, then the transcript runs as a command. */
    fun startPushToTalk() {
        if (isPushingToTalk || AgentController.isRunning) return
        isPushingToTalk = true
        liveTranscript = ""
        logLine("VOICE", "Listening. Speak your command.")
        // The command is triggered, so the ring and the cursor fade in now.
        AhianOverlayService.ensureRunning(getApplication())
            ?.beginSession()
        pushToTalk.start(
            onResult = { text ->
                isPushingToTalk = false
                logLine("VOICE", "STT_RAW: \"$text\"")
                // The user tapped Talk, so no wake word is needed. The wake phrase is
                // removed only when it is really there.
                val spokenCommand = SystemSpeechEngine.stripWakePhrase(text).ifBlank { text.trim() }
                logLine("VOICE", "FILTERED: \"$spokenCommand\"")
                liveTranscript = ""
                if (spokenCommand.length < 2) {
                    logLine("VOICE", "No command in that transcript.")
                    AhianOverlayService.instance?.endSession()
                } else {
                    // Straight into the shared runner, exactly like a typed command.
                    runCommand(spokenCommand, spoken = true)
                }
            },
            onError = { message ->
                isPushingToTalk = false
                liveTranscript = ""
                VoiceDiagnostics.error(message)
                logLine("VOICE", message)
                AhianOverlayService.instance?.endSession()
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
        AhianOverlayService.instance?.endSession()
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
