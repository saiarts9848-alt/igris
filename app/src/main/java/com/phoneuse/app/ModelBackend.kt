package com.phoneuse.app

import com.phoneuse.auth.ApiKeyAuth
import com.phoneuse.auth.SettingsPlanStore
import com.phoneuse.i18n.tr
import com.phoneuse.model.ChatCompletionsClient
import com.phoneuse.model.ClaudeClient
import com.phoneuse.model.ModelAuth
import com.phoneuse.model.ModelClient
import com.phoneuse.model.ModelOptions
import com.phoneuse.model.OpenAiResponsesClient
import com.phoneuse.usage.PlanLimitsFeed
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient

data class ModelSelection(val mode: AuthMode, val main: String, val light: String?, val baseUrl: String = "") {
    val quick: String get() = light ?: main
}

/** Where a run's model calls go, as the settings say (see [AgentRunner.resolveBackend]); [client] builds one. */
sealed interface ModelBackend {
    val selection: ModelSelection
    val mode: AuthMode get() = selection.mode

    /** Short human-readable provider label used in fallback status notes (e.g. Gemini, Groq, OpenRouter). */
    val displayName: String
        get() = when (mode) {
            AuthMode.CHATGPT -> "ChatGPT"
            AuthMode.API_KEY -> "OpenAI API"
            AuthMode.CLAUDE -> "Claude"
            AuthMode.GROK -> "Grok"
            AuthMode.GEMINI -> "Gemini"
            AuthMode.COMPATIBLE -> CompatibleEndpoints.PRESETS.firstOrNull { it.baseUrl == selection.baseUrl }?.name
                ?: CompatibleEndpoints.displayHost(selection.baseUrl)
        }

    /** A client for [options]. */
    fun client(options: ModelOptions, http: OkHttpClient): ModelClient

    /** The quick model for side calls (helper, suggestions, briefs); null = this provider has none, use the chosen one. */
    val lightModel: String? get() = selection.light

    class OpenAi(override val selection: ModelSelection, val auth: ModelAuth) : ModelBackend {
        // The plan route's responses may carry its 5-hour and weekly limits; they are read on the way through.
        override fun client(options: ModelOptions, http: OkHttpClient): ModelClient =
            OpenAiResponsesClient(auth, options, if (auth.planUsage) PlanLimitsFeed.watching(http) else http)
    }

    class Claude(private val apiKey: String, override val selection: ModelSelection) : ModelBackend {
        // Fast mode is OpenAI's priority tier.
        override fun client(options: ModelOptions, http: OkHttpClient): ModelClient =
            ClaudeClient(ClaudeClient.sdkClient(apiKey), options.copy(fast = false))
    }

    class Chat(
        override val selection: ModelSelection,
        private val endpoint: ChatCompletionsClient.Endpoint,
        private val apiKey: String,
        private val backupKeys: List<String> = emptyList(),
    ) : ModelBackend {
        override fun client(options: ModelOptions, http: OkHttpClient): ModelClient {
            val provider = displayName
            return ChatCompletionsClient(
                endpoint, apiKey, options.copy(fast = false, webSearch = false), http,
                backupApiKeys = backupKeys,
                onKeySwitch = { nextKey, totalKeys ->
                    tr(
                        "Rate limit on $provider — switching to backup key $nextKey/$totalKeys",
                        "$provider 속도 제한 — 백업 키($nextKey/$totalKeys)로 전환해요",
                    )
                },
            )
        }
    }
}

/**
 * Fallback priority for non-GPT API-key providers when the primary provider hits HTTP 429 or quota exhaustion.
 * OpenAI-compatible servers (such as OpenRouter or Groq) come first so users can fall back to free/fast tiers.
 */
internal val FALLBACK_PROVIDER_ORDER: List<AuthMode> = listOf(
    AuthMode.COMPATIBLE,
    AuthMode.GROK,
    AuthMode.CLAUDE,
    AuthMode.GEMINI,
)

/**
 * The provider and sign-in these settings choose, or null when it has nothing configured (signed out, no key).
 * [planAuth] is the caller's one plan sign-in.
 */
internal suspend fun SettingsStore.chosenBackend(planAuth: ModelAuth): ModelBackend? {
    val selected = modelSelection()
    return backendFor(selected.mode, planAuth, requireCompatibleKey = false)
}

/**
 * Additional configured non-GPT API-key providers to try when [primary] exhausts its keys or hits
 * HTTP 429 / quota limits. Candidates sharing [primary]'s screenshot [com.phoneuse.model.VisionProfile.format]
 * come first so mid-run coordinate taps remain accurate. Only providers with a saved key are included.
 */
internal suspend fun SettingsStore.fallbackBackends(primary: ModelBackend): List<ModelBackend> {
    val primaryFormat = ModelProviders.vision(primary.mode, primary.selection.main).format
    return FALLBACK_PROVIDER_ORDER
        .filter { it != primary.mode }
        .mapNotNull { mode -> backendFor(mode, planAuth = null, requireCompatibleKey = true) }
        .sortedBy { if (ModelProviders.vision(it.mode, it.selection.main).format == primaryFormat) 0 else 1 }
}

private suspend fun SettingsStore.backendFor(
    mode: AuthMode,
    planAuth: ModelAuth?,
    requireCompatibleKey: Boolean,
): ModelBackend? {
    val selected = modelSelectionFor(mode)
    return when (mode) {
        AuthMode.CHATGPT -> {
            if (planAuth == null || SettingsPlanStore(this).load() == null) null
            else ModelBackend.OpenAi(selected, planAuth)
        }
        AuthMode.API_KEY -> apiKey.first().takeIf { it.isNotBlank() }?.let {
            ModelBackend.OpenAi(selected, ApiKeyAuth(it))
        }
        AuthMode.CLAUDE -> providerKey(mode).first().takeIf { it.isNotBlank() }?.let {
            ModelBackend.Claude(it, selected)
        }
        AuthMode.GROK -> providerKey(mode).first().takeIf { it.isNotBlank() }?.let { key ->
            ModelBackend.Chat(selected, ModelProviders.endpoint(mode)!!, key)
        }
        AuthMode.GEMINI -> {
            val keys = geminiKeys()
            keys.firstOrNull()?.let { first ->
                ModelBackend.Chat(
                    selected,
                    ModelProviders.endpoint(mode)!!,
                    first,
                    backupKeys = keys.drop(1),
                )
            }
        }
        AuthMode.COMPATIBLE -> compatibleCredentials().takeIf { (base, key) ->
            base.isNotBlank() && base == selected.baseUrl && selected.main.isNotBlank() &&
                (!requireCompatibleKey || key.isNotBlank())
        }?.let { (base, key) ->
            ModelBackend.Chat(selected, ModelProviders.compatibleEndpoint(base), key)
        }
    }
}
