package com.ahian.agent.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Providers that speak the OpenAI chat-completions protocol. */
enum class LlmProvider(val label: String, val baseUrl: String, val model: String) {
    OPENAI("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
    GEMINI("Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite"),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini"),
    CUSTOM("Custom", "", "gpt-4o-mini");

    companion object {
        fun fromLabel(label: String): LlmProvider =
            values().firstOrNull { it.label.equals(label.trim(), ignoreCase = true) } ?: CUSTOM
    }
}

/** Everything a cloud call needs. The API key never leaves this object. */
data class VaultConfig(
    val provider: String = LlmProvider.OPENAI.label,
    val apiKey: String = "",
    val baseUrl: String = LlmProvider.OPENAI.baseUrl,
    val model: String = LlmProvider.OPENAI.model,
    val remoteMcpUrl: String = "",
    /** How many tool steps one command may take before Ahian pauses. */
    val maxSteps: Int = DEFAULT_MAX_STEPS
) {
    val isConfigured: Boolean
        get() = apiKey.isNotBlank() && baseUrl.isNotBlank() && model.isNotBlank()

    val isGemini: Boolean
        get() = provider.equals(LlmProvider.GEMINI.label, ignoreCase = true)

    /**
     * Returns a copy with every field cleaned. This removes accidental spaces and
     * newlines that make providers answer HTTP 400 "unexpected model name format".
     */
    fun sanitized(): VaultConfig = copy(
        provider = provider.trim(),
        apiKey = cleanToken(apiKey),
        baseUrl = cleanToken(baseUrl),
        model = cleanToken(model),
        remoteMcpUrl = remoteMcpUrl.trim(),
        maxSteps = coerceSteps(maxSteps)
    )

    /** Base URL without a trailing slash and without a /chat/completions suffix. */
    fun endpointBase(): String {
        var url = cleanToken(baseUrl).trimEnd('/')
        if (url.endsWith("/chat/completions")) {
            url = url.removeSuffix("/chat/completions").trimEnd('/')
        }
        return url
    }

    companion object {
        /** Step budget by default: long enough for a real multi-screen task. */
        const val DEFAULT_MAX_STEPS = 30

        /** The three step budgets the BYOK tab offers. */
        val STEP_CHOICES = listOf(15, 30, 50)

        /** Snaps any value to 15, 30 or 50, so a stale save cannot break a run. */
        fun coerceSteps(value: Int): Int = when {
            value <= 15 -> 15
            value <= 30 -> 30
            else -> 50
        }

        /**
         * Keys, model IDs and URLs never contain whitespace. Strip all of it, including
         * newlines pasted from a password manager.
         */
        fun cleanToken(value: String): String = value.filterNot { it.isWhitespace() }
    }
}

/**
 * BYOK vault. Values are stored with EncryptedSharedPreferences (AES-256-GCM master key,
 * AES256-SIV keys, AES256-GCM values). If the keystore is broken the vault falls back to
 * the app-private preference file so the app still opens.
 */
class ApiKeyVault(context: Context) {

    private val appContext = context.applicationContext

    private val prefs: SharedPreferences by lazy { createPrefs() }

    private fun createPrefs(): SharedPreferences = try {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            ENCRYPTED_PREFS,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (t: Throwable) {
        Log.e(TAG, "Encrypted storage unavailable, using private fallback", t)
        appContext.getSharedPreferences(FALLBACK_PREFS, Context.MODE_PRIVATE)
    }

    fun load(): VaultConfig {
        val provider = LlmProvider.fromLabel(
            prefs.getString(KEY_PROVIDER, LlmProvider.OPENAI.label) ?: LlmProvider.OPENAI.label
        )
        return VaultConfig(
            provider = provider.label,
            apiKey = prefs.getString(KEY_API_KEY, "").orEmpty(),
            baseUrl = prefs.getString(KEY_BASE_URL, provider.baseUrl).orEmpty(),
            model = prefs.getString(KEY_MODEL, provider.model).orEmpty(),
            remoteMcpUrl = prefs.getString(KEY_MCP_URL, "").orEmpty(),
            maxSteps = prefs.getInt(KEY_MAX_STEPS, VaultConfig.DEFAULT_MAX_STEPS)
        ).sanitized()
    }

    fun save(config: VaultConfig) {
        val clean = config.sanitized()
        prefs.edit()
            .putString(KEY_PROVIDER, clean.provider)
            .putString(KEY_API_KEY, clean.apiKey)
            .putString(KEY_BASE_URL, clean.endpointBase())
            .putString(KEY_MODEL, clean.model)
            .putString(KEY_MCP_URL, clean.remoteMcpUrl)
            .putInt(KEY_MAX_STEPS, clean.maxSteps)
            .apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val TAG = "AhianVault"
        const val ENCRYPTED_PREFS = "ahian_vault_encrypted"
        const val FALLBACK_PREFS = "ahian_vault_private"
        const val KEY_PROVIDER = "provider"
        const val KEY_API_KEY = "api_key"
        const val KEY_BASE_URL = "base_url"
        const val KEY_MODEL = "model"
        const val KEY_MCP_URL = "remote_mcp_url"
        const val KEY_MAX_STEPS = "max_steps"
    }
}
