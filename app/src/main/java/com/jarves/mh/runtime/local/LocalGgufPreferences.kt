package com.jarves.mh.runtime.local

import android.content.Context
import android.content.SharedPreferences

/**
 * User-tunable settings for the on-device GGUF runtime. Pure value type:
 * [clamped] is the single place range rules live, so the preferences store,
 * the bridge, and unit tests all agree on what a legal value is.
 */
data class LocalGgufSettings(
    /** Absolute path of the selected `.gguf` file, or null when none is selected. */
    val activeModelPath: String? = null,
    /** Context window (tokens) handed to llama.cpp at load time. */
    val contextSize: Int = DEFAULT_CONTEXT_SIZE,
    /** Sampling temperature; 0 is greedy. */
    val temperature: Float = DEFAULT_TEMPERATURE,
    /** Upper bound on generated tokens per reply. */
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
) {
    fun clamped(): LocalGgufSettings = copy(
        activeModelPath = activeModelPath?.takeIf { it.isNotBlank() },
        contextSize = clampContextSize(contextSize),
        temperature = clampTemperature(temperature),
        maxTokens = clampMaxTokens(maxTokens),
    )

    companion object {
        const val DEFAULT_CONTEXT_SIZE = 4096
        const val MIN_CONTEXT_SIZE = 512
        const val MAX_CONTEXT_SIZE = 32768

        const val DEFAULT_TEMPERATURE = 0.7f
        const val MIN_TEMPERATURE = 0.0f
        const val MAX_TEMPERATURE = 2.0f

        const val DEFAULT_MAX_TOKENS = 512
        const val MIN_MAX_TOKENS = 1
        const val MAX_MAX_TOKENS = 8192

        fun clampContextSize(value: Int): Int =
            value.coerceIn(MIN_CONTEXT_SIZE, MAX_CONTEXT_SIZE)

        fun clampTemperature(value: Float): Float =
            if (value.isNaN()) DEFAULT_TEMPERATURE
            else value.coerceIn(MIN_TEMPERATURE, MAX_TEMPERATURE)

        fun clampMaxTokens(value: Int): Int =
            value.coerceIn(MIN_MAX_TOKENS, MAX_MAX_TOKENS)
    }
}

/**
 * Persists [LocalGgufSettings] in its own `local_gguf` SharedPreferences
 * file, deliberately separate from the app's main preferences so the local
 * runtime can evolve (or be reset) without touching anything else.
 *
 * Reads always return clamped values, even if the stored file was edited or
 * written by an older build; writes clamp before storing.
 */
class LocalGgufPreferences(context: Context) {

    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    var activeModelPath: String?
        get() = preferences.getString(KEY_ACTIVE_MODEL_PATH, null)?.takeIf { it.isNotBlank() }
        set(value) {
            preferences.edit().apply {
                if (value.isNullOrBlank()) remove(KEY_ACTIVE_MODEL_PATH)
                else putString(KEY_ACTIVE_MODEL_PATH, value)
            }.apply()
        }

    var contextSize: Int
        get() = LocalGgufSettings.clampContextSize(
            preferences.getInt(KEY_CONTEXT_SIZE, LocalGgufSettings.DEFAULT_CONTEXT_SIZE),
        )
        set(value) {
            preferences.edit()
                .putInt(KEY_CONTEXT_SIZE, LocalGgufSettings.clampContextSize(value))
                .apply()
        }

    var temperature: Float
        get() = LocalGgufSettings.clampTemperature(
            preferences.getFloat(KEY_TEMPERATURE, LocalGgufSettings.DEFAULT_TEMPERATURE),
        )
        set(value) {
            preferences.edit()
                .putFloat(KEY_TEMPERATURE, LocalGgufSettings.clampTemperature(value))
                .apply()
        }

    var maxTokens: Int
        get() = LocalGgufSettings.clampMaxTokens(
            preferences.getInt(KEY_MAX_TOKENS, LocalGgufSettings.DEFAULT_MAX_TOKENS),
        )
        set(value) {
            preferences.edit()
                .putInt(KEY_MAX_TOKENS, LocalGgufSettings.clampMaxTokens(value))
                .apply()
        }

    /** Snapshot of all settings, already clamped. */
    fun settings(): LocalGgufSettings = LocalGgufSettings(
        activeModelPath = activeModelPath,
        contextSize = contextSize,
        temperature = temperature,
        maxTokens = maxTokens,
    )

    /** Stores [settings] (clamped) in one edit. */
    fun update(settings: LocalGgufSettings) {
        val clamped = settings.clamped()
        preferences.edit().apply {
            if (clamped.activeModelPath == null) remove(KEY_ACTIVE_MODEL_PATH)
            else putString(KEY_ACTIVE_MODEL_PATH, clamped.activeModelPath)
            putInt(KEY_CONTEXT_SIZE, clamped.contextSize)
            putFloat(KEY_TEMPERATURE, clamped.temperature)
            putInt(KEY_MAX_TOKENS, clamped.maxTokens)
        }.apply()
    }

    companion object {
        const val PREFERENCES_NAME = "local_gguf"

        private const val KEY_ACTIVE_MODEL_PATH = "active_model_path"
        private const val KEY_CONTEXT_SIZE = "context_size"
        private const val KEY_TEMPERATURE = "temperature"
        private const val KEY_MAX_TOKENS = "max_tokens"
    }
}
