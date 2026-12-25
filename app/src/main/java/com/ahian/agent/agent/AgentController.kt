package com.ahian.agent.agent

import android.content.Context
import android.util.Log
import com.ahian.agent.data.VaultConfig
import com.ahian.agent.llm.AgentEvent
import com.ahian.agent.llm.AhianAgent
import com.ahian.agent.tools.InstalledAppsCache
import com.ahian.agent.tools.OfflineCommandRouter
import com.ahian.agent.ui.AhianOverlayService
import com.ahian.agent.voice.AhianSpeaker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One command runner for the whole app. The Run button, push-to-talk and the wake
 * service all call [runCommand], so typed and spoken commands take the exact same path:
 * local fast path, overlay session, short ack, cloud agent loop and tool calls.
 */
object AgentController {

    interface Listener {
        /** A new line for the live log. */
        fun onLog(tag: String, text: String) = Unit

        /** The agent started or stopped. */
        fun onRunning(running: Boolean) = Unit

        /** The agent spoke its final answer. */
        fun onFinal(text: String) = Unit

        /**
         * One finished command with its speed metrics.
         *
         * @param source "Offline" for the local fast path, "Cloud" for the agent loop.
         */
        fun onCommandDone(command: String, durationMs: Long, source: String, reply: String) = Unit
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var agent: AhianAgent? = null

    @Volatile
    private var speaker: AhianSpeaker? = null

    @Volatile
    private var job: Job? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    /** Wires the current agent, speaker and application context. */
    fun configure(context: Context, agent: AhianAgent, speaker: AhianSpeaker) {
        appContext = context.applicationContext
        this.agent = agent
        this.speaker = speaker
        InstalledAppsCache.start(context.applicationContext)
    }

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun log(tag: String, text: String) {
        Log.i(TAG, "$tag: $text")
        listeners.forEach { listener -> runCatching { listener.onLog(tag, text) } }
    }

    /**
     * Runs one command. Returns false when a command is already running or the runner is
     * not configured yet. Simple commands are answered locally, so they work without a
     * key and without internet. Everything else goes to the cloud agent.
     */
    fun runCommand(command: String, config: VaultConfig, spoken: Boolean): Boolean {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return false
        return start(trimmed, config, spoken) { runner -> runner.runCommand(config, trimmed) }
    }

    /**
     * Picks up the paused conversation at the exact step where it stopped, so the model
     * keeps its plan and its tool results instead of starting the task again.
     */
    fun continueCommand(config: VaultConfig): Boolean {
        val runner = agent
        if (runner == null) {
            log("ERROR", "The agent is not ready yet. Open the Ahian app once.")
            return false
        }
        if (isRunning) {
            log("AHAIN", "Still working on the last command.")
            return false
        }
        if (!runner.hasPausedTask()) {
            log("AHAIN", "There is nothing to continue.")
            return false
        }
        return start("Continue", config, spoken = false) { paused -> paused.resume(config) }
    }

    /** True while a paused task waits for Continue. */
    fun canContinue(): Boolean = agent?.hasPausedTask() == true

    private fun start(
        command: String,
        config: VaultConfig,
        spoken: Boolean,
        events: (AhianAgent) -> Flow<AgentEvent>
    ): Boolean {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return false
        if (isRunning) {
            log("AHAIN", "Still working on the last command.")
            return false
        }
        val runner = agent
        val context = appContext
        if (runner == null || context == null) {
            log("ERROR", "The agent is not ready yet. Open the Ahian app once.")
            return false
        }

        isRunning = true
        notifyRunning(true)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        log("YOU", trimmed)
        log("ROUTER", "DISPATCHED_TO_ROUTER")

        // Overlay session: ring, caption and a cursor that fades in at the center.
        val overlay = AhianOverlayService.ensureRunning(context)
        overlay?.beginSession()
        overlay?.setStatus(AhianOverlayService.Status.THINKING)

        job = scope.launch {
            try {
                // 1. Instant local fast path: no network, no API cost.
                val local = OfflineCommandRouter.route(context, trimmed)
                log("ROUTER", "ROUTER_RESULT: ${local?.detail ?: "no local match"}")
                if (local != null) {
                    log("LOCAL", local.detail)
                    overlay?.showCaption(local.reply)
                    overlay?.setStatus(AhianOverlayService.Status.SPEAKING)
                    speaker?.speak(local.reply)
                    notifyFinal(local.reply)
                    notifyDone(trimmed, startedAt, "Offline", local.reply)
                    return@launch
                }

                // 2. Everything else needs the cloud model.
                if (!config.isConfigured) {
                    val message = "Add a provider, API key, base URL and model on the BYOK tab first."
                    log("AHAIN", message)
                    overlay?.showCaption(message)
                    if (spoken) speaker?.speak(message)
                    return@launch
                }
                if (spoken) speaker?.speakAck()
                log("LLM", "LLM_CALLED: ${config.model.ifBlank { "model" }}")

                events(runner).collect { event ->
                    when (event) {
                        is AgentEvent.Log -> log("AHAIN", event.text)
                        is AgentEvent.Step -> log("TOOL", event.text)
                        is AgentEvent.StepResult -> log("RESULT", "${event.tool} -> ${event.result.take(600)}")
                        is AgentEvent.Final -> {
                            log("AHAIN", event.text)
                            overlay?.setStatus(AhianOverlayService.Status.SPEAKING)
                            overlay?.showCaption(event.text)
                            speaker?.speak(event.text)
                            notifyFinal(event.text)
                            notifyDone(trimmed, startedAt, "Cloud", event.text)
                        }
                    }
                }
            } catch (c: CancellationException) {
                log("AHAIN", "Stopped.")
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Agent run failed", t)
                log("ERROR", t.message ?: t.javaClass.simpleName)
            } finally {
                isRunning = false
                job = null
                overlay?.setStatus(AhianOverlayService.Status.IDLE)
                overlay?.endSession()
                notifyRunning(false)
            }
        }
        return true
    }

    fun stop() {
        job?.cancel()
        job = null
        isRunning = false
        val overlay = appContext?.let { AhianOverlayService.instance }
        overlay?.setStatus(AhianOverlayService.Status.IDLE)
        overlay?.endSession()
        notifyRunning(false)
    }

    private fun notifyRunning(running: Boolean) {
        listeners.forEach { listener -> runCatching { listener.onRunning(running) } }
    }

    private fun notifyFinal(text: String) {
        listeners.forEach { listener -> runCatching { listener.onFinal(text) } }
    }

    private fun notifyDone(command: String, startedAt: Long, source: String, reply: String) {
        val duration = android.os.SystemClock.elapsedRealtime() - startedAt
        listeners.forEach { listener ->
            runCatching { listener.onCommandDone(command, duration, source, reply) }
        }
    }

    private const val TAG = "AhianAgentRunner"
}
