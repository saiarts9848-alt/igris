package com.phoneuse.app

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.phoneuse.i18n.tr
import com.phoneuse.model.ChatCompletionsClient
import com.phoneuse.model.ClaudeClient
import com.phoneuse.model.VisionProfile

/** What each [AuthMode] (the model provider) brings: where its key and chosen model are kept, its model ids. */
object ModelProviders {
    const val KEY_CLAUDE = "claude_api_key"
    const val KEY_XAI = "xai_api_key"
    const val KEY_GEMINI = "gemini_api_key"
    const val KEY_GEMINI_BACKUPS = "gemini_backup_api_keys"
    const val KEY_COMPATIBLE = "compatible_api_key"

    /**
     * Splits a comma-, semicolon-, or newline-separated list of API keys, cleaning whitespace and
     * zero-width characters, dropping blanks, and deduplicating in order.
     */
    fun parseApiKeys(raw: String): List<String> = raw
        .split(',', ';', '\n', '\r')
        .map { ChatCompletionsClient.cleanKey(it) }
        .filter { it.isNotBlank() }
        .distinct()

    /** Fallbacks until the user picks from the provider's own list. */
    const val GROK_DEFAULT = "grok-4"
    const val GEMINI_DEFAULT = "gemini-2.5-flash-lite"
    val GEMINI_PRESETS = listOf(GEMINI_DEFAULT, "gemini-flash-latest")

    const val XAI_BASE_URL = "https://api.x.ai/v1/"
    const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai/"

    /** The Chat Completions backend of Grok and Gemini; null for the others. */
    fun endpoint(mode: AuthMode): ChatCompletionsClient.Endpoint? = when (mode) {
        AuthMode.GROK -> ChatCompletionsClient.Endpoint(XAI_BASE_URL, tr("Check your xAI API key", "xAI API 키를 확인해 주세요"))
        AuthMode.GEMINI -> ChatCompletionsClient.Endpoint(GEMINI_BASE_URL, tr("Check your Gemini API key", "Gemini API 키를 확인해 주세요"))
        else -> null
    }

    /** The Chat Completions backend of [AuthMode.COMPATIBLE] at the base URL the user saved. */
    fun compatibleEndpoint(baseUrl: String): ChatCompletionsClient.Endpoint =
        ChatCompletionsClient.Endpoint(baseUrl, tr("Check the API key for this server", "이 서버의 API 키를 확인해 주세요"))

    /** The encrypted secret that holds this provider's API key; null for the ChatGPT sign-in. */
    fun secretName(mode: AuthMode): String? = when (mode) {
        AuthMode.CHATGPT -> null
        AuthMode.API_KEY -> SettingsStore.KEY_API
        AuthMode.CLAUDE -> KEY_CLAUDE
        AuthMode.GROK -> KEY_XAI
        AuthMode.GEMINI -> KEY_GEMINI
        AuthMode.COMPATIBLE -> KEY_COMPATIBLE
    }

    /** Every sign-in mode keeps its own pin. */
    fun modelPref(mode: AuthMode): Preferences.Key<String> = when (mode) {
        AuthMode.CHATGPT -> MODEL_CHATGPT
        AuthMode.API_KEY -> MODEL_OPENAI
        AuthMode.CLAUDE -> MODEL_CLAUDE
        AuthMode.GROK -> MODEL_GROK
        AuthMode.GEMINI -> MODEL_GEMINI
        AuthMode.COMPATIBLE -> MODEL_COMPATIBLE
    }

    fun defaultModel(mode: AuthMode): String = when (mode) {
        AuthMode.CHATGPT, AuthMode.API_KEY -> SettingsStore.DEFAULT_MODEL
        AuthMode.CLAUDE -> ClaudeClient.DEFAULT_MODEL
        AuthMode.GROK -> GROK_DEFAULT
        AuthMode.GEMINI -> GEMINI_DEFAULT
        // No id fits every server: the one model a server lists, or the one the user picks (see [upgrades]).
        AuthMode.COMPATIBLE -> ""
    }

    fun defaultModel(prefs: Preferences, mode: AuthMode): String {
        val base = defaultModel(mode)
        val saved = prefs[autoPref(mode)] ?: return base
        return when (mode) {
            AuthMode.CHATGPT, AuthMode.API_KEY -> ModelUpgrade.newestGpt(listOf(saved)) ?: base
            AuthMode.COMPATIBLE -> saved
            else -> saved.takeIf { upgradesFrom(base, it) } ?: base
        }
    }

    /** The quick model for the fast helper and side calls; null = the chosen model (no reliable light id). */
    fun lightModel(mode: AuthMode): String? = when (mode) {
        AuthMode.CHATGPT, AuthMode.API_KEY -> SettingsStore.ROUTINE_LIGHT_MODEL
        AuthMode.CLAUDE -> ClaudeClient.LIGHT_MODEL
        AuthMode.GEMINI -> GEMINI_DEFAULT
        AuthMode.GROK, AuthMode.COMPATIBLE -> null
    }

    /** [lightModel], or the newer one of its family the provider's own list showed last. */
    fun lightModel(prefs: Preferences, mode: AuthMode): String? =
        lightModel(mode)?.let { base -> prefs[autoLightPref(mode)]?.takeIf { upgradesFrom(base, it) } ?: base }

    /**
     * A saved upgrade counts only while it is a newer model of [base]'s family: when a new version moves the default
     * to another family (Terra to Sol), an upgrade an older version saved for the old one is left behind.
     */
    private fun upgradesFrom(base: String, saved: String): Boolean =
        saved.isNotBlank() && ModelUpgrade.newest(base, listOf(saved)) == saved

    fun upgrades(mode: AuthMode, listed: List<String>): Pair<String?, String?> {
        val main = when (mode) {
            AuthMode.CHATGPT, AuthMode.API_KEY -> ModelUpgrade.newestGpt(listed)
            AuthMode.COMPATIBLE -> listed.singleOrNull()
            else -> ModelUpgrade.newest(defaultModel(mode), listed)
        }
        return main to lightModel(mode)?.let { ModelUpgrade.newest(it, listed) }
    }

    /** How [model] takes screenshots and names points: by its id, else as [mode]'s own family does. */
    fun vision(mode: AuthMode, model: String): VisionProfile = VisionProfile.of(model, defaultModel(mode))

    /** Fallback options until the provider returns its catalog. */
    fun presets(mode: AuthMode): List<String> = when (mode) {
        AuthMode.CHATGPT, AuthMode.API_KEY -> MODEL_PRESETS
        AuthMode.CLAUDE -> ClaudeClient.MODELS
        AuthMode.GEMINI -> GEMINI_PRESETS
        AuthMode.GROK, AuthMode.COMPATIBLE -> emptyList()
    }

    /** Fast mode is OpenAI's priority tier: the ChatGPT plan and an API key can ask for it, other providers have none. */
    fun supportsFast(mode: AuthMode): Boolean = mode == AuthMode.CHATGPT || mode == AuthMode.API_KEY

    /** Hosted web search is OpenAI's and Claude's. */
    fun supportsWebSearch(mode: AuthMode): Boolean = mode == AuthMode.CHATGPT || mode == AuthMode.API_KEY || mode == AuthMode.CLAUDE

    // Old releases used "model" for both modes. A blank override explicitly opts out of that legacy pin.
    fun pin(prefs: Preferences, mode: AuthMode): String? =
        (prefs[modelPref(mode)] ?: when (mode) {
            AuthMode.CHATGPT, AuthMode.API_KEY -> prefs[LEGACY_OPENAI]
            else -> null
        })?.takeIf { it.isNotBlank() }

    fun chosenModel(prefs: Preferences, mode: AuthMode): String =
        pin(prefs, mode) ?: defaultModel(prefs, mode)

    /** What the key field shows while empty: the start every key of that provider has. */
    fun keyHint(mode: AuthMode): String = when (mode) {
        AuthMode.CLAUDE -> "sk-ant-…"
        AuthMode.GROK -> "xai-…"
        AuthMode.GEMINI -> "AIza…"
        else -> "sk-…"
    }

    fun label(mode: AuthMode): String = when (mode) {
        AuthMode.CHATGPT -> tr("ChatGPT subscription", "ChatGPT 구독")
        AuthMode.API_KEY -> tr("OpenAI API key", "OpenAI API 키")
        AuthMode.CLAUDE -> "Claude"
        AuthMode.GROK -> "Grok"
        AuthMode.GEMINI -> "Gemini"
        AuthMode.COMPATIBLE -> tr("Your own server", "직접 쓰는 서버")
    }

    /**
     * The model ids [mode]'s own models endpoint lists for [apiKey], chat models only.
     * [baseUrl] is [AuthMode.COMPATIBLE]'s server. Throws [com.phoneuse.model.ModelException]
     * on a bad key or a network error.
     */
    suspend fun listModels(mode: AuthMode, apiKey: String, http: okhttp3.OkHttpClient, baseUrl: String = ""): List<String> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            when (mode) {
                AuthMode.CLAUDE -> ClaudeClient.listModels(ClaudeClient.sdkClient(apiKey))
                AuthMode.GROK, AuthMode.GEMINI -> ChatCompletionsClient.listModels(endpoint(mode)!!, apiKey, http).filter(::chatCapable)
                AuthMode.COMPATIBLE -> ChatCompletionsClient.listModels(compatibleEndpoint(baseUrl), apiKey, http).filter(::chatCapable)
                // [apiKey] is the plan sign-in's access token: the account's own catalog, in the server's order.
                AuthMode.CHATGPT -> com.phoneuse.auth.PlanModels.list(http, apiKey)
                AuthMode.API_KEY -> com.phoneuse.auth.PlanModels.list(http, apiKey).filter(::openAiChatModel).sorted()
            }
        }

    /**
     * Whether [e] from [listModels] means the provider refused the key or sign-in, not a network or server fault:
     * 401/403, or Gemini's 400 with API_KEY_INVALID ("API key not valid").
     */
    fun keyRejected(e: com.phoneuse.model.ModelException): Boolean {
        if (e.status == 401 || e.status == 403) return true
        val m = e.message.orEmpty()
        return e.status == 400 && (m.contains("API_KEY_INVALID") || m.contains("API key not valid", ignoreCase = true))
    }

    /** Model ids a provider's list holds that cannot drive the agent (embeddings, image and speech models). */
    fun chatCapable(id: String): Boolean {
        val lower = id.lowercase()
        return NOT_CHAT.none { it in lower }
    }

    /** An OpenAI API model that can drive the agent: the gpt, chatgpt and o families, without speech or search ones. */
    fun openAiChatModel(id: String): Boolean {
        val lower = id.lowercase()
        val family = lower.startsWith("gpt-") || lower.startsWith("chatgpt-") || OPENAI_O.containsMatchIn(lower)
        return family && chatCapable(lower) && OPENAI_NOT_CHAT.none { it in lower }
    }

    private val OPENAI_O = Regex("""^o\d""")
    private val OPENAI_NOT_CHAT = listOf("transcribe", "search", "realtime", "moderation", "instruct")

    private val NOT_CHAT = listOf("embedding", "imagen", "imagine", "-image", "veo", "tts", "aqa", "audio", "live", "lyria", "robotics")

    private val LEGACY_OPENAI = stringPreferencesKey("model")
    private val MODEL_CHATGPT = stringPreferencesKey("model_chatgpt")
    private val MODEL_OPENAI = stringPreferencesKey("model_openai_api")
    private val MODEL_CLAUDE = stringPreferencesKey("model_claude")
    private val MODEL_GROK = stringPreferencesKey("model_grok")
    private val MODEL_GEMINI = stringPreferencesKey("model_gemini")
    private val MODEL_COMPATIBLE = stringPreferencesKey("model_compatible")

    /** Where the newer default and light model found in [mode]'s own list are kept. */
    fun autoPref(mode: AuthMode): Preferences.Key<String> = stringPreferencesKey(
        when (mode) {
            AuthMode.CHATGPT, AuthMode.API_KEY -> "auto_gpt_" // Ignore old Sol-only upgrades.
            else -> "auto_model_"
        } + mode.name.lowercase(),
    )
    fun autoLightPref(mode: AuthMode): Preferences.Key<String> = stringPreferencesKey("auto_light_model_" + mode.name.lowercase())
}
