package com.tapuseai.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

enum class ProviderType(val displayName: String) {
    GEMINI("Google Gemini"),
    GROK("xAI Grok"),
    CLAUDE("Anthropic Claude"),
    OPENROUTER("OpenRouter")
}

enum class ExecutionMode(val displayName: String, val subtitle: String) {
    STANDARD("Standard Screen", "Accessibility only — uses main or split screen"),
    STEALTH_VIRTUAL_DISPLAY("Stealth Background", "Built-in Wireless ADB VirtualDisplay (uid=2000) — never hijacks your screen")
}

enum class VoiceLanguage(val label: String, val primaryTag: String, val extraTags: Array<String>) {
    ZH_EN("中/En", "zh-CN", arrayOf("en-SG", "en-US")),
    EN_ZH("EN", "en-SG", arrayOf("zh-CN", "en-US")),
    SYSTEM("Auto", "", arrayOf("zh-CN", "en-SG", "en-US"))
}

data class AgentSettings(
    val provider: ProviderType = ProviderType.GEMINI,
    val executionMode: ExecutionMode = ExecutionMode.STEALTH_VIRTUAL_DISPLAY,
    val voiceLanguage: VoiceLanguage = VoiceLanguage.ZH_EN,
    val geminiApiKey: String = "",
    val geminiModel: String = DEFAULT_GEMINI_MODEL,
    val grokApiKey: String = "",
    val grokModel: String = DEFAULT_GROK_MODEL,
    val claudeApiKey: String = "",
    val claudeModel: String = DEFAULT_CLAUDE_MODEL,
    val openRouterApiKey: String = "",
    val openRouterModel: String = DEFAULT_OPENROUTER_MODEL,
    val maxSteps: Int = 30,
    val preferSplitScreen: Boolean = true,
    val sendScreenshot: Boolean = true,
    val keepAwakeWhileLocked: Boolean = true,
    val remoteMacBrainUrl: String = "", // Phase 2: wss://...
    // P0.3: Telegram Remote Gateway (Bot Token encrypted via Android Keystore)
    val telegramEnabled: Boolean = false,
    val telegramBotToken: String = "",
    val telegramAllowedChatIds: String = "",
    // P0.4: L0 Zero-UI Message Triage (NotificationListenerService + RemoteInput)
    val notificationTriageEnabled: Boolean = false,
    val triageWhatsApp: Boolean = true,
    val triageSlack: Boolean = true,
    val triageGmail: Boolean = true
) {
    fun activeApiKey(): String = when (provider) {
        ProviderType.GEMINI -> geminiApiKey
        ProviderType.GROK -> grokApiKey
        ProviderType.CLAUDE -> claudeApiKey
        ProviderType.OPENROUTER -> openRouterApiKey
    }.trim()

    fun activeModel(): String = when (provider) {
        ProviderType.GEMINI -> geminiModel.ifBlank { DEFAULT_GEMINI_MODEL }
        ProviderType.GROK -> grokModel.ifBlank { DEFAULT_GROK_MODEL }
        ProviderType.CLAUDE -> claudeModel.ifBlank { DEFAULT_CLAUDE_MODEL }
        ProviderType.OPENROUTER -> openRouterModel.ifBlank { DEFAULT_OPENROUTER_MODEL }
    }.trim()

    companion object {
        const val DEFAULT_GEMINI_MODEL = "gemini-4-hydrogen"
        const val DEFAULT_GROK_MODEL = "grok-4-fast-non-reasoning"
        const val DEFAULT_CLAUDE_MODEL = "claude-sonnet-4-5"
        const val DEFAULT_OPENROUTER_MODEL = "google/gemini-2.5-flash"

        val GEMINI_PRESETS = listOf(
            "gemini-4-hydrogen",
            "gemini-4-neon",
            "gemini-4-carbon"
        )
        val GROK_PRESETS = listOf(
            "grok-4-fast-non-reasoning",
            "grok-4-fast-reasoning",
            "grok-4",
            "grok-4.7"
        )
        val CLAUDE_PRESETS = listOf(
            "claude-sonnet-4-5",
            "claude-haiku-4-5",
            "claude-opus-4-1"
        )
        val OPENROUTER_PRESETS = listOf(
            "google/gemini-2.5-flash",
            "anthropic/claude-sonnet-4",
            "openai/gpt-4o"
        )
    }
}

class SettingsRepository(context: Context) {

    private val prefs: SharedPreferences = getOrCreateSecurePrefs(context.applicationContext)

    fun load(): AgentSettings {
        val providerName = prefs.getString(KEY_PROVIDER, ProviderType.GEMINI.name) ?: ProviderType.GEMINI.name
        val provider = runCatching { ProviderType.valueOf(providerName) }.getOrDefault(ProviderType.GEMINI)
        val modeName = prefs.getString(KEY_EXEC_MODE, ExecutionMode.STEALTH_VIRTUAL_DISPLAY.name)
            ?: ExecutionMode.STEALTH_VIRTUAL_DISPLAY.name
        val execMode = runCatching { ExecutionMode.valueOf(modeName) }
            .getOrDefault(ExecutionMode.STEALTH_VIRTUAL_DISPLAY)
        val voiceName = prefs.getString(KEY_VOICE_LANG, VoiceLanguage.ZH_EN.name) ?: VoiceLanguage.ZH_EN.name
        val voiceLang = runCatching { VoiceLanguage.valueOf(voiceName) }.getOrDefault(VoiceLanguage.ZH_EN)
        return AgentSettings(
            provider = provider,
            executionMode = execMode,
            voiceLanguage = voiceLang,
            geminiApiKey = prefs.getString(KEY_GEMINI_API_KEY, "") ?: "",
            geminiModel = prefs.getString(KEY_GEMINI_MODEL, AgentSettings.DEFAULT_GEMINI_MODEL)
                ?: AgentSettings.DEFAULT_GEMINI_MODEL,
            grokApiKey = prefs.getString(KEY_GROK_API_KEY, "") ?: "",
            grokModel = prefs.getString(KEY_GROK_MODEL, AgentSettings.DEFAULT_GROK_MODEL)
                ?: AgentSettings.DEFAULT_GROK_MODEL,
            claudeApiKey = prefs.getString(KEY_CLAUDE_API_KEY, "") ?: "",
            claudeModel = prefs.getString(KEY_CLAUDE_MODEL, AgentSettings.DEFAULT_CLAUDE_MODEL)
                ?: AgentSettings.DEFAULT_CLAUDE_MODEL,
            openRouterApiKey = prefs.getString(KEY_OPENROUTER_API_KEY, "") ?: "",
            openRouterModel = prefs.getString(KEY_OPENROUTER_MODEL, AgentSettings.DEFAULT_OPENROUTER_MODEL)
                ?: AgentSettings.DEFAULT_OPENROUTER_MODEL,
            maxSteps = prefs.getInt(KEY_MAX_STEPS, 30).coerceIn(5, 100),
            preferSplitScreen = prefs.getBoolean(KEY_PREFER_SPLIT, true),
            sendScreenshot = prefs.getBoolean(KEY_SEND_SCREENSHOT, true),
            keepAwakeWhileLocked = prefs.getBoolean(KEY_KEEP_AWAKE_LOCKED, true),
            remoteMacBrainUrl = prefs.getString(KEY_REMOTE_URL, "") ?: "",
            telegramEnabled = prefs.getBoolean(KEY_TELEGRAM_ENABLED, false),
            telegramBotToken = prefs.getString(KEY_TELEGRAM_BOT_TOKEN, "") ?: "",
            telegramAllowedChatIds = prefs.getString(KEY_TELEGRAM_ALLOWED_CHATS, "") ?: "",
            notificationTriageEnabled = prefs.getBoolean(KEY_TRIAGE_ENABLED, false),
            triageWhatsApp = prefs.getBoolean(KEY_TRIAGE_WHATSAPP, true),
            triageSlack = prefs.getBoolean(KEY_TRIAGE_SLACK, true),
            triageGmail = prefs.getBoolean(KEY_TRIAGE_GMAIL, true)
        )
    }

    fun save(settings: AgentSettings) {
        prefs.edit()
            .putString(KEY_PROVIDER, settings.provider.name)
            .putString(KEY_EXEC_MODE, settings.executionMode.name)
            .putString(KEY_VOICE_LANG, settings.voiceLanguage.name)
            .putString(KEY_GEMINI_API_KEY, settings.geminiApiKey.trim())
            .putString(KEY_GEMINI_MODEL, settings.geminiModel.trim())
            .putString(KEY_GROK_API_KEY, settings.grokApiKey.trim())
            .putString(KEY_GROK_MODEL, settings.grokModel.trim())
            .putString(KEY_CLAUDE_API_KEY, settings.claudeApiKey.trim())
            .putString(KEY_CLAUDE_MODEL, settings.claudeModel.trim())
            .putString(KEY_OPENROUTER_API_KEY, settings.openRouterApiKey.trim())
            .putString(KEY_OPENROUTER_MODEL, settings.openRouterModel.trim())
            .putInt(KEY_MAX_STEPS, settings.maxSteps.coerceIn(5, 100))
            .putBoolean(KEY_PREFER_SPLIT, settings.preferSplitScreen)
            .putBoolean(KEY_SEND_SCREENSHOT, settings.sendScreenshot)
            .putBoolean(KEY_KEEP_AWAKE_LOCKED, settings.keepAwakeWhileLocked)
            .putString(KEY_REMOTE_URL, settings.remoteMacBrainUrl.trim())
            .putBoolean(KEY_TELEGRAM_ENABLED, settings.telegramEnabled)
            .putString(KEY_TELEGRAM_BOT_TOKEN, settings.telegramBotToken.trim())
            .putString(KEY_TELEGRAM_ALLOWED_CHATS, settings.telegramAllowedChatIds.trim())
            .putBoolean(KEY_TRIAGE_ENABLED, settings.notificationTriageEnabled)
            .putBoolean(KEY_TRIAGE_WHATSAPP, settings.triageWhatsApp)
            .putBoolean(KEY_TRIAGE_SLACK, settings.triageSlack)
            .putBoolean(KEY_TRIAGE_GMAIL, settings.triageGmail)
            .apply()
    }

    companion object {
        @Volatile
        private var cachedPrefs: SharedPreferences? = null

        private fun getOrCreateSecurePrefs(appContext: Context): SharedPreferences {
            cachedPrefs?.let { return it }
            synchronized(this) {
                cachedPrefs?.let { return it }
                val created = try {
                    val masterKey = MasterKey.Builder(appContext)
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                        .build()
                    EncryptedSharedPreferences.create(
                        appContext,
                        PREFS_NAME,
                        masterKey,
                        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                    )
                } catch (_: Exception) {
                    appContext.getSharedPreferences(PREFS_NAME_FALLBACK, Context.MODE_PRIVATE)
                }
                cachedPrefs = created
                return created
            }
        }

        private const val PREFS_NAME = "tapuseai_secure_prefs"
        private const val PREFS_NAME_FALLBACK = "tapuseai_prefs"
        private const val KEY_PROVIDER = "provider"
        private const val KEY_EXEC_MODE = "execution_mode"
        private const val KEY_VOICE_LANG = "voice_lang"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_GROK_API_KEY = "grok_api_key"
        private const val KEY_GROK_MODEL = "grok_model"
        private const val KEY_CLAUDE_API_KEY = "claude_api_key"
        private const val KEY_CLAUDE_MODEL = "claude_model"
        private const val KEY_OPENROUTER_API_KEY = "openrouter_api_key"
        private const val KEY_OPENROUTER_MODEL = "openrouter_model"
        private const val KEY_MAX_STEPS = "max_steps"
        private const val KEY_PREFER_SPLIT = "prefer_split"
        private const val KEY_SEND_SCREENSHOT = "send_screenshot"
        private const val KEY_KEEP_AWAKE_LOCKED = "keep_awake_locked"
        private const val KEY_REMOTE_URL = "remote_url"
        private const val KEY_TELEGRAM_ENABLED = "telegram_enabled"
        private const val KEY_TELEGRAM_BOT_TOKEN = "telegram_bot_token"
        private const val KEY_TELEGRAM_ALLOWED_CHATS = "telegram_allowed_chats"
        private const val KEY_TRIAGE_ENABLED = "triage_enabled"
        private const val KEY_TRIAGE_WHATSAPP = "triage_whatsapp"
        private const val KEY_TRIAGE_SLACK = "triage_slack"
        private const val KEY_TRIAGE_GMAIL = "triage_gmail"
    }
}
