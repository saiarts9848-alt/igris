package com.phoneuse.ui.settings

import com.phoneuse.app.AppGraph
import com.phoneuse.app.AuthMode
import com.phoneuse.app.CompatibleEndpoints
import com.phoneuse.app.ModelProviders
import com.phoneuse.app.SettingsStore
import com.phoneuse.auth.PlanAuth
import com.phoneuse.auth.PlanTokenClient
import com.phoneuse.auth.SettingsPlanStore
import com.phoneuse.i18n.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** Every model provider in the order the AI models page lists them. */
val PROVIDER_ORDER = listOf(AuthMode.CHATGPT, AuthMode.CLAUDE, AuthMode.GEMINI, AuthMode.API_KEY, AuthMode.GROK, AuthMode.COMPATIBLE)

/** What one provider has on this phone: a sign-in, a key or a server, and the model it would use. */
data class ProviderState(
    val mode: AuthMode,
    val connected: Boolean,
    /** The account, the key's last characters or the server's host; empty when not connected. */
    val detail: String = "",
    val model: String = "",
    val auto: Boolean = true,
    /** ChatGPT only: signed in but the plan's scope was not granted. */
    val needsPlanConsent: Boolean = false,
)

/** The provider's name on the AI models page. */
fun providerName(mode: AuthMode): String = when (mode) {
    AuthMode.CHATGPT -> "ChatGPT"
    AuthMode.API_KEY -> "OpenAI API"
    AuthMode.CLAUDE -> "Claude"
    AuthMode.GROK -> "Grok"
    AuthMode.GEMINI -> "Gemini"
    AuthMode.COMPATIBLE -> tr("Your own server", "직접 쓰는 서버")
}

/** What it is, one short line (how it connects is [ConnectMethod]). */
fun providerBlurb(mode: AuthMode): String = when (mode) {
    AuthMode.CHATGPT -> tr("Your ChatGPT plan's GPT models. No API key.", "ChatGPT 요금제의 GPT 모델. API 키 없이 써요.")
    AuthMode.API_KEY -> tr("OpenAI's GPT models, billed per use.", "OpenAI GPT 모델, 쓴 만큼 요금이 나가요.")
    AuthMode.CLAUDE -> tr("Anthropic's Claude models.", "Anthropic의 Claude 모델.")
    AuthMode.GROK -> tr("xAI's Grok models.", "xAI의 Grok 모델.")
    AuthMode.GEMINI -> tr("Google's Gemini models.", "Google의 Gemini 모델.")
    AuthMode.COMPATIBLE -> tr("OpenRouter, a local server or any OpenAI-style API.", "OpenRouter, 폰 안의 로컬 서버 등 OpenAI 방식 API.")
}

/**
 * The companies the connect list shows, one entry each, with the ways each can be connected ([modes]). This only
 * groups what is shown: every [AuthMode] keeps its own id, sign-in or key and model, so nothing saved moves.
 */
enum class ProviderCompany(val modes: List<AuthMode>) {
    OPENAI(listOf(AuthMode.CHATGPT, AuthMode.API_KEY)),
    ANTHROPIC(listOf(AuthMode.CLAUDE)),
    GOOGLE(listOf(AuthMode.GEMINI)),
    XAI(listOf(AuthMode.GROK)),
    SERVER(listOf(AuthMode.COMPATIBLE));

    /** "OpenAI (ChatGPT)": the company, with the product people know it by. */
    val title: String get() = when (this) {
        OPENAI -> "OpenAI (ChatGPT)"
        ANTHROPIC -> "Anthropic (Claude)"
        GOOGLE -> "Google (Gemini)"
        XAI -> "xAI (Grok)"
        SERVER -> providerName(AuthMode.COMPATIBLE)
    }

    val blurb: String get() = when (this) {
        OPENAI -> tr("GPT models, with your ChatGPT plan or an API key.", "GPT 모델. ChatGPT 요금제나 API 키로 써요.")
        ANTHROPIC -> tr("Claude models, with an API key.", "Claude 모델. API 키로 써요.")
        GOOGLE -> tr("Gemini models, with an API key.", "Gemini 모델. API 키로 써요.")
        XAI -> tr("Grok models, with an API key.", "Grok 모델. API 키로 써요.")
        SERVER -> providerBlurb(AuthMode.COMPATIBLE)
    }

    /**
     * Why there is no plan sign-in: Anthropic and Google don't allow other apps to use Claude or Gemini subscription
     * sign-ins (accounts have been suspended for it), so only their API keys are offered.
     */
    val noPlanNote: String? get() = when (this) {
        ANTHROPIC -> tr("Signing in with a Claude plan isn't allowed in other apps under Anthropic's policy.", "Claude 요금제 로그인은 Anthropic 정책상 다른 앱에서 쓸 수 없어요.")
        GOOGLE -> tr("Signing in with a Gemini plan isn't allowed in other apps under Google's policy.", "Gemini 요금제 로그인은 Google 정책상 다른 앱에서 쓸 수 없어요.")
        else -> null
    }

    companion object {
        fun of(mode: AuthMode): ProviderCompany = entries.first { mode in it.modes }
    }
}

/** One way to connect, as a company's method list names it: "ChatGPT 요금제로 로그인", "API 키", "서버 주소". */
fun methodName(mode: AuthMode): String = when (mode) {
    AuthMode.CHATGPT -> tr("Sign in with your ChatGPT plan", "ChatGPT 요금제로 로그인")
    AuthMode.COMPATIBLE -> tr("Server address", "서버 주소")
    else -> tr("API key", "API 키")
}

/** What that way means for the user, one short line. */
fun methodBlurb(mode: AuthMode): String = when (mode) {
    AuthMode.CHATGPT -> tr("Uses the usage included in your plan. No key.", "요금제에 포함된 사용량을 써요. 키가 필요 없어요.")
    AuthMode.API_KEY -> tr("Billed per use on your OpenAI account.", "OpenAI 계정에 쓴 만큼 요금이 나가요.")
    else -> providerBlurb(mode)
}

/** How a provider is connected: a sign-in, a pasted API key, or a server address (with an optional key). */
enum class ConnectMethod { SIGN_IN, API_KEY, SERVER }

fun connectMethod(mode: AuthMode): ConnectMethod = when (mode) {
    AuthMode.CHATGPT -> ConnectMethod.SIGN_IN
    AuthMode.COMPATIBLE -> ConnectMethod.SERVER
    else -> ConnectMethod.API_KEY
}

/** The connect list's small tag: 로그인, API 키 or 서버 주소. */
fun ConnectMethod.label(): String = when (this) {
    ConnectMethod.SIGN_IN -> tr("Sign in", "로그인")
    ConnectMethod.API_KEY -> tr("API key", "API 키")
    ConnectMethod.SERVER -> tr("Server address", "서버 주소")
}

/** The provider's own page that creates API keys; null for the sign-in and a server. */
fun keyPageUrl(mode: AuthMode): String? = when (mode) {
    AuthMode.API_KEY -> "https://platform.openai.com/api-keys"
    AuthMode.CLAUDE -> "https://console.anthropic.com/settings/keys"
    AuthMode.GROK -> "https://console.x.ai"
    AuthMode.GEMINI -> "https://aistudio.google.com/apikey"
    else -> null
}

/** The host [keyPageUrl] shows as the link text ("console.anthropic.com"). */
fun keyPageHost(mode: AuthMode): String? = keyPageUrl(mode)?.removePrefix("https://")?.substringBefore('/')

/** "sk-…a1b2": enough to tell keys apart, never the key. */
fun maskKey(key: String): String {
    val k = key.trim()
    if (k.length < 12) return tr("Saved key", "저장된 키")
    val dash = k.indexOf('-').takeIf { it in 1..6 }
    val head = if (dash != null) k.substring(0, dash + 1) else ""
    return head + "…" + k.takeLast(4)
}

/** Reads what each provider has. Off the main thread: secrets are opened with the Keystore. */
suspend fun loadProviders(settings: SettingsStore): List<ProviderState> = withContext(Dispatchers.Default) {
    val plan = runCatching { SettingsPlanStore(settings).load() }.getOrNull()
    PROVIDER_ORDER.map { mode ->
        val model = settings.modelFor(mode).first()
        val auto = settings.modelAutoFor(mode).first()
        when (mode) {
            AuthMode.CHATGPT -> ProviderState(
                mode, plan != null, plan?.email ?: if (plan != null) tr("Signed in", "로그인됨") else "",
                model, auto, needsPlanConsent = plan != null && !plan.canUsePlan,
            )
            AuthMode.COMPATIBLE -> {
                val url = settings.compatibleBaseUrl.first()
                ProviderState(mode, url.isNotBlank(), if (url.isBlank()) "" else CompatibleEndpoints.displayHost(url), model, auto)
            }
            else -> {
                val key = settings.providerKey(mode).first()
                ProviderState(mode, key.isNotBlank(), if (key.isBlank()) "" else maskKey(key), model, auto)
            }
        }
    }
}

/** Whether [p] can run a task as it is: connected, ChatGPT with plan use allowed, a server with a model. */
internal fun canRun(p: ProviderState): Boolean = p.connected && !p.needsPlanConsent && (p.mode != AuthMode.COMPATIBLE || p.model.isNotBlank())

/**
 * The AI that takes over when [removed] (the default) loses its sign-in, key or server: the first one in
 * [PROVIDER_ORDER] that can run a task. Null when there is none; the default then stays and setup asks to connect.
 */
internal fun nextDefault(providers: List<ProviderState>, removed: AuthMode): AuthMode? =
    providers.sortedBy { PROVIDER_ORDER.indexOf(it.mode) }.firstOrNull { it.mode != removed && canRun(it) }?.mode

/**
 * After [removed]'s sign-in, key or server is gone: if it was the default, another connected AI becomes the default,
 * so tasks keep working. Every way of removing one goes through here.
 */
suspend fun moveDefaultOff(settings: SettingsStore, removed: AuthMode) {
    try {
        if (settings.authMode.first() != removed) return
        nextDefault(loadProviders(settings), removed)?.let { settings.setAuthMode(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Reading a secret failed: the default stays, and setup asks to connect if it can't run.
    }
}

/** Something stored on the phone that lets the app act as the user somewhere: a sign-in, a key or a token. */
sealed class StoredCredential {
    abstract val id: String
    abstract val title: String
    abstract val detail: String

    data class Plan(override val detail: String) : StoredCredential() {
        override val id = "plan"
        override val title get() = tr("ChatGPT sign-in", "ChatGPT 로그인")
    }
    data class Key(val mode: AuthMode, override val detail: String) : StoredCredential() {
        override val id = "key.${mode.name}"
        override val title get() = providerName(mode).removeSuffix(" API") + tr(" API key", " API 키")
    }
    data class Server(override val detail: String) : StoredCredential() {
        override val id = "compatible"
        override val title get() = providerName(AuthMode.COMPATIBLE)
    }
    data class Skydive(override val detail: String) : StoredCredential() {
        override val id = "skydive"
        override val title get() = tr("Skydive ChatGPT sign-in", "Skydive ChatGPT 로그인")
    }
    data class Google(override val detail: String) : StoredCredential() {
        override val id = "google"
        override val title get() = tr("Google connector", "Google 커넥터")
    }
    data class Mcp(val serverId: String, val name: String, override val detail: String) : StoredCredential() {
        override val id = "mcp.$serverId"
        override val title get() = name
    }
}

/** Every stored sign-in, key and token, provider by provider, then the connectors. */
suspend fun loadCredentials(settings: SettingsStore): List<StoredCredential> = withContext(Dispatchers.Default) {
    val out = mutableListOf<StoredCredential>()
    for (p in loadProviders(settings)) {
        if (!p.connected) continue
        out += when (p.mode) {
            AuthMode.CHATGPT -> StoredCredential.Plan(p.detail)
            AuthMode.COMPATIBLE -> StoredCredential.Server(p.detail)
            else -> StoredCredential.Key(p.mode, p.detail)
        }
    }
    runCatching {
        val skydive = com.phoneuse.skydive.SkydiveRuntime.account
        skydive.load()
        skydive.label.value?.let { out += StoredCredential.Skydive(it) }
    }
    runCatching {
        val store = AppGraph.connectors.store
        store.load()
        store.google.value?.takeIf { it.connected }?.let { out += StoredCredential.Google(it.email ?: tr("Connected", "연결됨")) }
        for (s in store.servers.value) {
            val how = when {
                s.oauth != null -> tr("Signed in · MCP", "로그인됨 · MCP")
                s.token != null -> tr("Access token · MCP", "액세스 토큰 · MCP")
                else -> continue
            }
            out += StoredCredential.Mcp(s.id, s.name, how)
        }
    }
    out
}

/**
 * Removes one credential from the phone. A run using the model sign-in or key stops first; the ChatGPT and Google
 * sign-ins are also revoked at the provider (best effort). Returns false when the provider didn't confirm.
 */
suspend fun removeCredential(settings: SettingsStore, http: OkHttpClient, credential: StoredCredential): Boolean = withContext(NonCancellable) {
    try {
        when (credential) {
            is StoredCredential.Plan -> {
                AppGraph.runner.stop()
                runCatching { AppGraph.usage.clearPlanLimits() }
                PlanAuth(SettingsPlanStore(settings), PlanTokenClient(http)).signOut().also {
                    ModelCatalogs.forget(AuthMode.CHATGPT)
                    moveDefaultOff(settings, AuthMode.CHATGPT)
                }
            }
            is StoredCredential.Key -> {
                if (settings.authMode.first() == credential.mode) AppGraph.runner.stop()
                settings.setProviderKey(credential.mode, "")
                if (credential.mode == AuthMode.GEMINI) settings.setGeminiBackupKeys("")
                ModelCatalogs.forget(credential.mode)
                moveDefaultOff(settings, credential.mode)
                true
            }
            is StoredCredential.Server -> {
                if (settings.authMode.first() == AuthMode.COMPATIBLE) AppGraph.runner.stop()
                settings.clearCompatibleServer()
                ModelCatalogs.forget(AuthMode.COMPATIBLE)
                moveDefaultOff(settings, AuthMode.COMPATIBLE)
                true
            }
            is StoredCredential.Skydive -> {
                com.phoneuse.skydive.SkydiveRuntime.account.signOut()
                true
            }
            is StoredCredential.Google -> {
                AppGraph.connectors.google.disconnect()
                true
            }
            is StoredCredential.Mcp -> {
                AppGraph.connectors.setToken(credential.serverId, null)
                true
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }
}

/** The credential of [mode], as the permissions page lists it. */
fun credentialOf(p: ProviderState): StoredCredential = when (p.mode) {
    AuthMode.CHATGPT -> StoredCredential.Plan(p.detail)
    AuthMode.COMPATIBLE -> StoredCredential.Server(p.detail)
    else -> StoredCredential.Key(p.mode, p.detail)
}

/** The provider's label where the app shows the chosen one elsewhere (kept in step with [ModelProviders.label]). */
fun providerShort(mode: AuthMode): String = if (mode == AuthMode.COMPATIBLE) ModelProviders.label(mode) else providerName(mode)
