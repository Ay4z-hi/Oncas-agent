package com.ahian.agent.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Providers that speak the OpenAI chat-completions protocol. */
enum class LlmProvider(val label: String, val baseUrl: String, val model: String) {
    OPENAI("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
    GEMINI("Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-1.5-flash"),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini"),
    CUSTOM("Custom", "", "gpt-4o-mini");

    companion object {
        fun fromLabel(label: String): LlmProvider =
            values().firstOrNull { it.label.equals(label, ignoreCase = true) } ?: CUSTOM
    }
}

/** Everything a cloud call needs. The API key never leaves this object. */
data class VaultConfig(
    val provider: String = LlmProvider.OPENAI.label,
    val apiKey: String = "",
    val baseUrl: String = LlmProvider.OPENAI.baseUrl,
    val model: String = LlmProvider.OPENAI.model,
    val remoteMcpUrl: String = ""
) {
    val isConfigured: Boolean
        get() = apiKey.isNotBlank() && baseUrl.isNotBlank() && model.isNotBlank()

    /** Base URL without a trailing slash and without a /chat/completions suffix. */
    fun endpointBase(): String {
        var url = baseUrl.trim().trimEnd('/')
        if (url.endsWith("/chat/completions")) {
            url = url.removeSuffix("/chat/completions").trimEnd('/')
        }
        return url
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
        val fallback = LlmProvider.fromLabel(prefs.getString(KEY_PROVIDER, LlmProvider.OPENAI.label) ?: LlmProvider.OPENAI.label)
        return VaultConfig(
            provider = fallback.label,
            apiKey = prefs.getString(KEY_API_KEY, "").orEmpty(),
            baseUrl = prefs.getString(KEY_BASE_URL, fallback.baseUrl).orEmpty(),
            model = prefs.getString(KEY_MODEL, fallback.model).orEmpty(),
            remoteMcpUrl = prefs.getString(KEY_MCP_URL, "").orEmpty()
        )
    }

    fun save(config: VaultConfig) {
        prefs.edit()
            .putString(KEY_PROVIDER, config.provider)
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putString(KEY_BASE_URL, config.endpointBase())
            .putString(KEY_MODEL, config.model.trim())
            .putString(KEY_MCP_URL, config.remoteMcpUrl.trim())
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
    }
}
