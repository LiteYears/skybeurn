package de.baumann.browser.ai.agent

import android.content.Context
import de.baumann.browser.ai.model.AgentConfig
import de.baumann.browser.ai.model.ProviderPreset

/**
 * Persists SkyBrowser AI provider and runtime configuration in dedicated private preferences.
 * API keys are never logged.
 */
class AgentConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AgentConfig {
        val presetName = prefs.getString(KEY_PRESET, ProviderPreset.NVIDIA_NIM.name)
        val preset = runCatching { ProviderPreset.valueOf(presetName ?: "") }
            .getOrDefault(ProviderPreset.NVIDIA_NIM)
        return AgentConfig(
            preset = preset,
            baseUrl = prefs.getString(KEY_BASE_URL, preset.defaultBaseUrl) ?: preset.defaultBaseUrl,
            apiKey = prefs.getString(KEY_API_KEY, "") ?: "",
            model = prefs.getString(KEY_MODEL, preset.defaultModel) ?: preset.defaultModel,
            maxSteps = prefs.getInt(KEY_MAX_STEPS, 0).let { if (it <= 0) 0 else it.coerceIn(3, 500) },
            maxRetriesPerStep = prefs.getInt(KEY_MAX_RETRIES, 2).coerceIn(0, 5),
            enableDeviceAgent = prefs.getBoolean(KEY_ENABLE_DEVICE, true),
            enableBackgroundService = prefs.getBoolean(KEY_ENABLE_BACKGROUND, true),
            enableVisionGrounding = prefs.getBoolean(KEY_ENABLE_VISION, false),
            enableOcrGrounding = prefs.getBoolean(KEY_ENABLE_OCR, true),
            showLiveCursor = prefs.getBoolean(KEY_SHOW_CURSOR, true),
            autoPeekBrowser = prefs.getBoolean(KEY_AUTO_PEEK, true),
            typingSpeed = runCatching {
                de.baumann.browser.ai.model.TypingSpeed.valueOf(
                    prefs.getString(KEY_TYPING_SPEED, de.baumann.browser.ai.model.TypingSpeed.NATURAL.name)
                        ?: de.baumann.browser.ai.model.TypingSpeed.NATURAL.name
                )
            }.getOrDefault(de.baumann.browser.ai.model.TypingSpeed.NATURAL),
            remotePlaywrightEnabled = prefs.getBoolean(KEY_PW_ENABLED, false),
            remotePlaywrightEndpoint = prefs.getString(KEY_PW_ENDPOINT, "") ?: "",
            remotePlaywrightApiKey = prefs.getString(KEY_PW_API_KEY, "") ?: "",
            remotePlaywrightAutoEscalate = prefs.getBoolean(KEY_PW_AUTO_ESCALATE, true)
        )
    }

    fun save(config: AgentConfig) {
        prefs.edit()
            .putString(KEY_PRESET, config.preset.name)
            .putString(KEY_BASE_URL, config.baseUrl.trim().trimEnd('/'))
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putString(KEY_MODEL, config.model.trim())
            .putInt(KEY_MAX_STEPS, if (config.maxSteps <= 0) 0 else config.maxSteps.coerceIn(3, 500))
            .putInt(KEY_MAX_RETRIES, config.maxRetriesPerStep.coerceIn(0, 5))
            .putBoolean(KEY_ENABLE_DEVICE, config.enableDeviceAgent)
            .putBoolean(KEY_ENABLE_BACKGROUND, config.enableBackgroundService)
            .putBoolean(KEY_ENABLE_VISION, config.enableVisionGrounding)
            .putBoolean(KEY_ENABLE_OCR, config.enableOcrGrounding)
            .putBoolean(KEY_SHOW_CURSOR, config.showLiveCursor)
            .putBoolean(KEY_AUTO_PEEK, config.autoPeekBrowser)
            .putString(KEY_TYPING_SPEED, config.typingSpeed.name)
            .putBoolean(KEY_PW_ENABLED, config.remotePlaywrightEnabled)
            .putString(KEY_PW_ENDPOINT, config.remotePlaywrightEndpoint.trim().trimEnd('/'))
            .putString(KEY_PW_API_KEY, config.remotePlaywrightApiKey.trim())
            .putBoolean(KEY_PW_AUTO_ESCALATE, config.remotePlaywrightAutoEscalate)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "skybrowser_ai_config"
        private const val KEY_PRESET = "preset"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_MODEL = "model"
        private const val KEY_MAX_STEPS = "max_steps"
        private const val KEY_MAX_RETRIES = "max_retries"
        private const val KEY_ENABLE_DEVICE = "enable_device"
        private const val KEY_ENABLE_BACKGROUND = "enable_background"
        private const val KEY_ENABLE_VISION = "enable_vision"
        private const val KEY_ENABLE_OCR = "enable_ocr"
        private const val KEY_SHOW_CURSOR = "show_live_cursor"
        private const val KEY_AUTO_PEEK = "auto_peek_browser"
        private const val KEY_TYPING_SPEED = "typing_speed"
        private const val KEY_PW_ENABLED = "remote_pw_enabled"
        private const val KEY_PW_ENDPOINT = "remote_pw_endpoint"
        private const val KEY_PW_API_KEY = "remote_pw_api_key"
        private const val KEY_PW_AUTO_ESCALATE = "remote_pw_auto_escalate"
    }
}
