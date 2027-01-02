package com.phoneuse.app

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.phoneuse.agent.AnswerLength
import com.phoneuse.agent.Personalization
import com.phoneuse.security.KeystoreSecretBox
import com.phoneuse.security.SecretBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext

private val Context.dataStore by preferencesDataStore(name = "settings")

/** The model provider; [COMPATIBLE] is any OpenAI-compatible server at a base URL (see [CompatibleEndpoints]). */
enum class AuthMode { CHATGPT, API_KEY, CLAUDE, GROK, GEMINI, COMPATIBLE }

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** The side-button modes. TYPE is the stored name for "Talk right away". */
enum class AssistAction { SUGGEST, TYPE }

/** Settings "조작 속도": every settle wait of the agent is multiplied by [waitScale]. */
enum class ControlSpeed(val waitScale: Double) { FAST(0.55), NORMAL(1.0), SLOW(1.4) }

/** Settings "글자 크기": multiplies the system font scale inside the app. */
enum class FontSize(val scale: Float) { DEFAULT(1f), LARGE(1.15f), LARGEST(1.3f) }

/** Settings "음성으로 말하기": the speech recognizer's language; [tag] null = the system's. */
enum class VoiceLanguage(val tag: String?) { KOREAN("ko-KR"), ENGLISH("en-US"), SYSTEM(null) }

/** Voice synthesis / cloning backend for spoken replies. */
enum class VoiceEngineMode { GEMINI_HUMAN, ELEVENLABS_CLONE, CUSTOM_CLONE_SERVER, SYSTEM_TTS }

/**
 * Settings "방해하지 않는 시간": minutes of the day; the span may cross midnight (23:00–07:00).
 * While inside it, OpenPhoneUse's own notifications arrive silently.
 */
data class QuietHours(val on: Boolean = true, val startMin: Int = 23 * 60, val endMin: Int = 7 * 60) {
    fun contains(minuteOfDay: Int): Boolean = when {
        !on || startMin == endMin -> false
        startMin < endMin -> minuteOfDay in startMin until endMin
        else -> minuteOfDay >= startMin || minuteOfDay < endMin
    }
}

val MODEL_PRESETS = listOf(SettingsStore.DEFAULT_MODEL, "gpt-6.2-sol", "gpt-6.1-terra", "gpt-6.1-sol", "gpt-6-astra", "gpt-6-luna", "gpt-5.6-terra")

class SettingsStore internal constructor(
    private val store: DataStore<Preferences>,
    private val secrets: SecretBox,
) {
    constructor(context: Context, secrets: SecretBox = KeystoreSecretBox()) : this(context.applicationContext.dataStore, secrets)

    val authMode: Flow<AuthMode> = store.data.map { prefs ->
        prefs[AUTH_MODE]?.let { s -> AuthMode.entries.firstOrNull { it.name == s } } ?: AuthMode.GEMINI
    }

    val apiKey: Flow<String> = store.data
        .onStart { migratePlaintextApiKey() }
        .map { prefs -> prefs[secretKey(KEY_API)]?.let { openSecret(it) } ?: "" }

    /** Groq API key for Whisper transcription (encrypted in SecretBox); empty when none is saved. */
    val groqApiKey: Flow<String> = store.data.map { prefs ->
        prefs[secretKey(KEY_GROQ)]?.let { openSecret(it) } ?: ""
    }

    /** Whether Groq Whisper (`whisper-large-v3-turbo`) is enabled; defaults ON when a Groq key is present. */
    val useGroqWhisper: Flow<Boolean> = store.data.map { prefs ->
        prefs[USE_GROQ_WHISPER]
            ?: (prefs[secretKey(KEY_GROQ)]?.let { openSecret(it) }?.isNotBlank() == true)
    }

    /** Gemini Live WebSocket model preset (`gemini-live-1` or `gemini-4-live`). */
    val liveModel: Flow<String> = store.data.map { prefs ->
        prefs[LIVE_MODEL]?.takeIf { it in LIVE_MODELS } ?: DEFAULT_LIVE_MODEL
    }

    /** The chosen model of the chosen provider (each provider keeps its own, see [ModelProviders]). */
    val model: Flow<String> = store.data.map { ModelProviders.chosenModel(it, modeOf(it)) }

    /** Capture provider and model together before any network, account or connector work suspends. */
    internal suspend fun modelSelection(): ModelSelection {
        val prefs = store.data.first()
        return selectionOf(prefs, modeOf(prefs))
    }

    internal suspend fun modelSelectionFor(mode: AuthMode): ModelSelection =
        selectionOf(store.data.first(), mode)

    private fun selectionOf(prefs: Preferences, mode: AuthMode): ModelSelection = ModelSelection(
        mode, ModelProviders.chosenModel(prefs, mode), ModelProviders.lightModel(prefs, mode),
        if (mode == AuthMode.COMPATIBLE) prefs[COMPATIBLE_BASE_URL].orEmpty() else "",
    )

    /** Fast mode (OpenAI's priority tier, see [ModelProviders.supportsFast]); on until the user turns it off. */
    val fastMode: Flow<Boolean> = store.data.map { it[FAST_MODE] ?: DEFAULT_FAST_MODE }

    /** The model-hosted web search tool; on by default. */
    val webSearch: Flow<Boolean> = store.data.map { it[WEB_SEARCH] ?: true }

    /** The API key of [mode] (Claude, Grok, Gemini or OpenAI); empty when none is saved. */
    fun providerKey(mode: AuthMode): Flow<String> {
        val name = ModelProviders.secretName(mode) ?: return flowOf("")
        return if (name == KEY_API) apiKey else store.data.map { prefs -> prefs[secretKey(name)]?.let { openSecret(it) } ?: "" }
    }

    /** Comma-separated backup Gemini API keys (encrypted in SecretBox); empty when none are saved. */
    val geminiBackupKeys: Flow<String> = store.data.map { prefs ->
        prefs[secretKey(ModelProviders.KEY_GEMINI_BACKUPS)]?.let { openSecret(it) } ?: ""
    }

    /** Saves comma-separated backup Gemini API keys into SecretBox (cleaned and deduplicated); blank deletes them. */
    suspend fun setGeminiBackupKeys(raw: String) {
        val normalized = ModelProviders.parseApiKeys(raw).joinToString(",")
        writeSecret(ModelProviders.KEY_GEMINI_BACKUPS, normalized.ifEmpty { null })
    }

    /** All configured Gemini API keys in rotation order: primary first, then backups (deduplicated). */
    suspend fun geminiKeys(): List<String> {
        val primary = providerKey(AuthMode.GEMINI).first()
        val backups = geminiBackupKeys.first()
        return (ModelProviders.parseApiKeys(primary) + ModelProviders.parseApiKeys(backups)).distinct()
    }

    /** [AuthMode.COMPATIBLE]'s server, a base URL ending with a slash; empty until one is saved. */
    val compatibleBaseUrl: Flow<String> = store.data.map { it[COMPATIBLE_BASE_URL] ?: "" }

    // Remember manual choices per normalized endpoint. Never retain old credentials or catalog guesses.
    private fun serverPin(url: String): Preferences.Key<String> {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        return stringPreferencesKey("model_server_" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest))
    }

    suspend fun saveCompatibleServer(baseUrl: String, apiKey: String) {
        val key = secretKey(ModelProviders.KEY_COMPATIBLE)
        val sealed = apiKey.trim().takeIf { it.isNotEmpty() }?.let { sealSecret(it) }
        store.edit { prefs ->
            if (sealed == null) prefs.remove(key) else prefs[key] = sealed
            val previous = prefs[COMPATIBLE_BASE_URL]
            if (previous == baseUrl) return@edit
            val currentPin = ModelProviders.modelPref(AuthMode.COMPATIBLE)
            val previousModel = prefs.remove(currentPin)
            if (previous != null && !previousModel.isNullOrBlank()) prefs[serverPin(previous)] = previousModel
            prefs[COMPATIBLE_BASE_URL] = baseUrl
            prefs.remove(serverPin(baseUrl))?.let { prefs[currentPin] = it }
            prefs.remove(ModelProviders.autoPref(AuthMode.COMPATIBLE))
            prefs.remove(ModelProviders.autoLightPref(AuthMode.COMPATIBLE))
        }
    }

    /** Forgets [AuthMode.COMPATIBLE]'s server, its key and every model chosen for it. */
    suspend fun clearCompatibleServer() {
        store.edit { prefs ->
            prefs.remove(secretKey(ModelProviders.KEY_COMPATIBLE))
            prefs.remove(COMPATIBLE_BASE_URL)
            prefs.remove(ModelProviders.modelPref(AuthMode.COMPATIBLE))
            prefs.remove(ModelProviders.autoPref(AuthMode.COMPATIBLE))
            prefs.remove(ModelProviders.autoLightPref(AuthMode.COMPATIBLE))
            prefs.asMap().keys.filter { it.name.startsWith("model_server_") }.forEach { prefs.remove(it) }
        }
    }

    /** The model [mode] would use (its pin, else its default), whichever provider is chosen now. */
    fun modelFor(mode: AuthMode): Flow<String> = store.data.map { ModelProviders.chosenModel(it, mode) }

    /** [mode] follows its newest supported model (nothing pinned). */
    fun modelAutoFor(mode: AuthMode): Flow<Boolean> = store.data.map { ModelProviders.pin(it, mode) == null }

    internal suspend fun compatibleCredentials(): Pair<String, String> {
        val prefs = store.data.first()
        val key = prefs[secretKey(ModelProviders.KEY_COMPATIBLE)]?.let { openSecret(it) }
        return prefs[COMPATIBLE_BASE_URL].orEmpty() to key.orEmpty()
    }

    suspend fun setProviderKey(mode: AuthMode, v: String) {
        val name = ModelProviders.secretName(mode) ?: return
        if (name == KEY_API) setApiKey(v) else writeSecret(name, v.trim().ifEmpty { null })
    }

    /** Board Memory "기억 끄기": memories are neither put into the prompt nor saved; on by default. */
    val memoryEnabled: Flow<Boolean> = store.data.map { it[MEMORY_ON] ?: true }

    /** Settings "대화에서 자동으로 기억": the prompt asks the model to remember new facts; on by default. */
    val autoRemember: Flow<Boolean> = store.data.map { it[AUTO_REMEMBER] ?: true }

    /** Settings "말투와 호칭" and "나에 대해 알려주기". */
    val personalization: Flow<Personalization> = store.data.map { prefs ->
        Personalization(
            callName = prefs[CALL_NAME] ?: "",
            polite = prefs[POLITE] ?: true,
            length = prefs[ANSWER_LENGTH]?.let { s -> AnswerLength.entries.firstOrNull { it.name == s } } ?: AnswerLength.NORMAL,
            about = prefs[ABOUT_ME] ?: "",
        )
    }

    val themeMode: Flow<ThemeMode> = store.data.map { prefs ->
        prefs[THEME]?.let { s -> ThemeMode.entries.firstOrNull { it.name == s } } ?: ThemeMode.SYSTEM
    }

    /** Settings "대화 기록 보관": days to keep a conversation after its last message; 0 = forever (the default). */
    val retentionDays: Flow<Int> = store.data.map { prefs -> prefs[RETENTION]?.takeIf { it in RETENTION_OPTIONS } ?: 0 }

    /**
     * Settings "메시지 보내기 전 확인": SEND (messages, mail, posts) and CHANGE (alarm, wallpaper) ask first; on by
     * default. MONEY, SECURITY and DELETE always ask, and send_sms always asks, whatever this says.
     */
    val confirmSend: Flow<Boolean> = store.data.map { it[CONFIRM_SEND] ?: false }

    val assistAction: Flow<AssistAction> = store.data.map { prefs -> enumOf(prefs[ASSIST_ACTION], DEFAULT_ASSIST_ACTION) }
    val controlSpeed: Flow<ControlSpeed> = store.data.map { prefs -> enumOf(prefs[CONTROL_SPEED], ControlSpeed.FAST) }

    val quietHours: Flow<QuietHours> = store.data.map { prefs ->
        QuietHours(
            on = prefs[QUIET_ON] ?: true,
            startMin = prefs[QUIET_START]?.takeIf { it in 0 until DAY_MINUTES } ?: QuietHours().startMin,
            endMin = prefs[QUIET_END]?.takeIf { it in 0 until DAY_MINUTES } ?: QuietHours().endMin,
        )
    }

    val fontSize: Flow<FontSize> = store.data.map { prefs -> enumOf(prefs[FONT_SIZE], FontSize.DEFAULT) }
    val voiceLanguage: Flow<VoiceLanguage> = store.data.map { prefs -> enumOf(prefs[VOICE_LANG], DEFAULT_VOICE_LANGUAGE) }

    /** Settings "받아쓰기 대기 시간": how long the mic waits for the first word and through a pause, in seconds. */
    val dictationWaitSeconds: Flow<Int> = store.data.map { prefs ->
        prefs[DICTATION_WAIT_SECONDS]?.takeIf { it in DICTATION_WAIT_OPTIONS } ?: DEFAULT_DICTATION_WAIT_SECONDS
    }

    /** Settings "음성": automatically send the voice prompt as soon as speech recognition finishes; on by default. */
    val voiceAutoSend: Flow<Boolean> = store.data.map { it[VOICE_AUTO_SEND] ?: true }

    /** Settings "폰 조작": keep the floating voice button visible whenever Accessibility is on; on by default. */
    val floatingButton: Flow<Boolean> = store.data.map { it[FLOATING_BUTTON] ?: true }

    /** Settings "폰 조작": skip screenshots on text-rich screens when Accessibility labels are enough; on by default. */
    val treeFirst: Flow<Boolean> = store.data.map { it[TREE_FIRST] ?: true }

    /** Settings "답 소리 내어 읽기": replies are read aloud when a run ends; off by default. */
    val readAloud: Flow<Boolean> = store.data.map { it[READ_ALOUD] ?: true }

    /** Settings "고급 › 실험 기능 › Gemini Live (실험)": shows Gemini Live in the chat's ⋯ menu; on by default. */
    val geminiLive: Flow<Boolean> = store.data.map { it[GEMINI_LIVE] ?: true }

    /** Human voice / voice cloning engine; defaults to Gemini Human Voice (falls back to system TTS if offline). */
    val voiceEngineMode: Flow<VoiceEngineMode> = store.data.map { prefs -> enumOf(prefs[VOICE_ENGINE_MODE], VoiceEngineMode.GEMINI_HUMAN) }

    /** Selected Gemini human voice name (used by both Gemini TTS and Gemini Live). */
    val geminiVoiceName: Flow<String> = store.data.map { prefs ->
        prefs[GEMINI_VOICE_NAME]?.takeIf { it in GEMINI_HUMAN_VOICES } ?: DEFAULT_GEMINI_VOICE
    }

    /** ElevenLabs API key for Instant Voice Cloning & TTS (encrypted in SecretBox). */
    val elevenLabsApiKey: Flow<String> = store.data.map { prefs ->
        prefs[secretKey(KEY_ELEVENLABS)]?.let { openSecret(it) } ?: ""
    }

    /** Active cloned voice ID (ElevenLabs voice_id or local clone id). */
    val clonedVoiceId: Flow<String> = store.data.map { it[CLONED_VOICE_ID] ?: "" }

    /** Display name of the active cloned voice. */
    val clonedVoiceName: Flow<String> = store.data.map { it[CLONED_VOICE_NAME] ?: "" }

    /** Custom self-hosted voice cloning / TTS model server URL (e.g. XTTS-v2, F5-TTS, CosyVoice, OpenAI-compatible). */
    val customTtsUrl: Flow<String> = store.data.map { it[CUSTOM_TTS_URL] ?: "" }

    /** JSON list of saved cloned voice profiles. */
    val clonedVoicesJson: Flow<String> = store.data.map { it[CLONED_VOICES_JSON] ?: "[]" }

    val notificationsAsked: Flow<Boolean> = store.data.map { it[NOTIF_ASKED] ?: false }

    suspend fun markNotificationsAsked() {
        store.edit { it[NOTIF_ASKED] = true }
    }

    /** True the first time only: the one-time "You're using your ChatGPT plan" confirmation is due. */
    suspend fun claimPlanWelcome(): Boolean {
        var first = false
        store.edit {
            first = it[PLAN_WELCOME] != true
            it[PLAN_WELCOME] = true
        }
        return first
    }

    /** When automatic requests on the ChatGPT plan may go again, in epoch ms; 0 when they aren't paused. See [PlanPause]. */
    val planPausedUntil: Flow<Long> = store.data.map { it[PLAN_PAUSED_UNTIL] ?: 0L }

    suspend fun setPlanPausedUntil(v: Long) {
        store.edit { it[PLAN_PAUSED_UNTIL] = v }
    }

    suspend fun readSecret(key: String): String? {
        if (key == KEY_API) migratePlaintextApiKey()
        val sealed = store.data.first()[secretKey(key)] ?: return null
        return openSecret(sealed)
    }

    /**
     * The stored value can't be read now, and neither can one sealed this moment: the Keystore is in trouble for now and
     * the value isn't lost, so it shouldn't be replaced. An old value alone unreadable is gone for good (a key reset).
     */
    suspend fun secretInTrouble(key: String): Boolean {
        val sealed = store.data.first()[secretKey(key)] ?: return false
        if (openSecret(sealed) != null) return false
        return runCatching { openSecret(sealSecret("probe")) }.getOrNull() == null
    }

    /** null deletes the stored value. */
    suspend fun writeSecret(key: String, value: String?) {
        if (value == null) {
            store.edit { it.remove(secretKey(key)) }
        } else {
            val sealed = sealSecret(value)
            store.edit { it[secretKey(key)] = sealed }
        }
    }

    /**
     * Deletes the stored values of sign-ins the app no longer has, so no unused credentials stay on the device. They
     * are removed without being opened: a value this install can't decrypt goes too, and nothing can reach a log.
     */
    suspend fun dropRetiredSecrets() {
        if (RETIRED_SECRETS.none { it in store.data.first() }) return
        store.edit { prefs -> RETIRED_SECRETS.forEach { prefs.remove(it) } }
    }

    /** Deletes the stored values of settings the app no longer has. */
    suspend fun dropRetiredPrefs() {
        if (RETIRED_PREFS.none { it in store.data.first() }) return
        store.edit { prefs -> RETIRED_PREFS.forEach { prefs.remove(it) } }
    }

    suspend fun setAuthMode(v: AuthMode) {
        store.edit { it[AUTH_MODE] = v.name }
    }

    suspend fun setApiKey(v: String) {
        val key = v.trim()
        writeSecret(KEY_API, key.ifEmpty { null })
        store.edit { it.remove(LEGACY_API_KEY) }
    }

    /** Saves the Groq API key into SecretBox; blank deletes the key and resets [useGroqWhisper] to default. */
    suspend fun setGroqApiKey(v: String) {
        val key = v.trim()
        val sealed = key.takeIf { it.isNotEmpty() }?.let { sealSecret(it) }
        store.edit { prefs ->
            if (sealed == null) {
                prefs.remove(secretKey(KEY_GROQ))
                prefs.remove(USE_GROQ_WHISPER)
            } else {
                prefs[secretKey(KEY_GROQ)] = sealed
            }
        }
    }

    suspend fun setUseGroqWhisper(v: Boolean) {
        store.edit { it[USE_GROQ_WHISPER] = v }
    }

    /** Returns the trimmed Groq API key iff Groq Whisper is enabled and a non-blank key is stored, else null. */
    suspend fun groqWhisperKeyIfActive(): String? {
        if (!useGroqWhisper.first()) return null
        return groqApiKey.first().trim().ifEmpty { null }
    }

    suspend fun setLiveModel(model: String) {
        val chosen = model.trim()
        if (chosen !in LIVE_MODELS) return
        store.edit { it[LIVE_MODEL] = chosen }
    }

    /** Keeps [v] as the chosen model, also when it is today's newest; empty = back to [setModelAuto]. */
    suspend fun setModel(v: String, mode: AuthMode? = null) {
        store.edit { prefs ->
            prefs[ModelProviders.modelPref(mode ?: modeOf(prefs))] = v.trim()
        }
    }

    suspend fun setModelAuto(mode: AuthMode) = setModel("", mode)

    /**
     * The model sheet's one tap: [mode] becomes the AI every task uses and [model] its model, together in one write,
     * so nothing can run on the new provider with the old one's model. [model] null = "자동" (follow its newest).
     */
    suspend fun useModel(mode: AuthMode, model: String?) {
        store.edit { prefs ->
            prefs[AUTH_MODE] = mode.name
            prefs[ModelProviders.modelPref(mode)] = model?.trim().orEmpty()
        }
    }

    val modelAuto: Flow<Boolean> = store.data.map { ModelProviders.pin(it, modeOf(it)) == null }

    suspend fun automaticModel(mode: AuthMode) = ModelProviders.defaultModel(store.data.first(), mode)

    /** Keeps the newest default and light model of [mode] that its own model list [listed] holds. */
    suspend fun rememberListedModels(mode: AuthMode, listed: List<String>, baseUrl: String = "") {
        if (listed.isEmpty()) return
        val (default, light) = ModelProviders.upgrades(mode, listed)
        store.edit { prefs ->
            if (mode == AuthMode.COMPATIBLE && prefs[COMPATIBLE_BASE_URL].orEmpty() != baseUrl) return@edit
            // An incomplete GPT catalog (e.g. only specialist models) must not discard the last usable pick.
            if (default != null) prefs[ModelProviders.autoPref(mode)] = default
            else if (mode != AuthMode.CHATGPT && mode != AuthMode.API_KEY) prefs.remove(ModelProviders.autoPref(mode))
            if (light != null) prefs[ModelProviders.autoLightPref(mode)] = light else prefs.remove(ModelProviders.autoLightPref(mode))
        }
    }

    private fun modeOf(prefs: Preferences): AuthMode =
        prefs[AUTH_MODE]?.let { s -> AuthMode.entries.firstOrNull { it.name == s } } ?: AuthMode.GEMINI

    suspend fun setFastMode(v: Boolean) {
        store.edit { it[FAST_MODE] = v }
    }

    suspend fun setWebSearch(v: Boolean) {
        store.edit { it[WEB_SEARCH] = v }
    }

    suspend fun setMemoryEnabled(v: Boolean) {
        store.edit { it[MEMORY_ON] = v }
    }

    suspend fun setAutoRemember(v: Boolean) {
        store.edit { it[AUTO_REMEMBER] = v }
    }

    suspend fun setPersonalization(v: Personalization) {
        store.edit {
            it[CALL_NAME] = v.callName.trim().take(30)
            it[POLITE] = v.polite
            it[ANSWER_LENGTH] = v.length.name
            it[ABOUT_ME] = v.about.trim().take(Personalization.ABOUT_MAX)
        }
    }

    suspend fun setThemeMode(v: ThemeMode) {
        store.edit { it[THEME] = v.name }
    }

    suspend fun setRetentionDays(v: Int) {
        require(v in RETENTION_OPTIONS)
        store.edit { it[RETENTION] = v }
    }

    suspend fun setConfirmSend(v: Boolean) {
        store.edit { it[CONFIRM_SEND] = v }
    }

    suspend fun setAssistAction(v: AssistAction) {
        store.edit { it[ASSIST_ACTION] = v.name }
    }

    suspend fun setControlSpeed(v: ControlSpeed) {
        store.edit { it[CONTROL_SPEED] = v.name }
    }

    suspend fun setQuietHours(v: QuietHours) {
        store.edit {
            it[QUIET_ON] = v.on
            it[QUIET_START] = v.startMin.coerceIn(0, DAY_MINUTES - 1)
            it[QUIET_END] = v.endMin.coerceIn(0, DAY_MINUTES - 1)
        }
    }

    suspend fun setFontSize(v: FontSize) {
        store.edit { it[FONT_SIZE] = v.name }
    }

    suspend fun setVoiceLanguage(v: VoiceLanguage) {
        store.edit { it[VOICE_LANG] = v.name }
    }

    suspend fun setDictationWaitSeconds(seconds: Int) {
        require(seconds in DICTATION_WAIT_OPTIONS)
        store.edit { it[DICTATION_WAIT_SECONDS] = seconds }
    }

    suspend fun setVoiceAutoSend(v: Boolean) {
        store.edit { it[VOICE_AUTO_SEND] = v }
    }

    suspend fun setFloatingButton(v: Boolean) {
        store.edit { it[FLOATING_BUTTON] = v }
    }

    suspend fun setTreeFirst(v: Boolean) {
        store.edit { it[TREE_FIRST] = v }
    }

    suspend fun setReadAloud(v: Boolean) {
        store.edit { it[READ_ALOUD] = v }
    }

    suspend fun setGeminiLive(v: Boolean) {
        store.edit { it[GEMINI_LIVE] = v }
    }

    suspend fun setVoiceEngineMode(mode: VoiceEngineMode) {
        store.edit { it[VOICE_ENGINE_MODE] = mode.name }
    }

    suspend fun setGeminiVoiceName(voice: String) {
        if (voice !in GEMINI_HUMAN_VOICES) return
        store.edit { it[GEMINI_VOICE_NAME] = voice }
    }

    suspend fun setElevenLabsApiKey(v: String) {
        val trimmed = v.trim()
        val sealed = if (trimmed.isEmpty()) null else sealSecret(trimmed)
        store.edit { prefs ->
            if (sealed == null) prefs.remove(secretKey(KEY_ELEVENLABS))
            else prefs[secretKey(KEY_ELEVENLABS)] = sealed
        }
    }

    suspend fun setActiveClonedVoice(id: String, name: String) {
        store.edit {
            it[CLONED_VOICE_ID] = id
            it[CLONED_VOICE_NAME] = name
        }
    }

    suspend fun setCustomTtsUrl(url: String) {
        store.edit { it[CUSTOM_TTS_URL] = url.trim() }
    }

    suspend fun setClonedVoicesJson(json: String) {
        store.edit { it[CLONED_VOICES_JSON] = json }
    }

    // Keystore AES-GCM is a Binder call (keystore2 / StrongBox): never on the caller's thread, which may be Main.
    private suspend fun openSecret(sealed: String): String? = withContext(Dispatchers.IO) { secrets.open(sealed) }

    private suspend fun sealSecret(plain: String): String = withContext(Dispatchers.IO) { secrets.seal(plain) }

    /** Older versions stored the key in plaintext; move it into encrypted storage and drop the plaintext. */
    private suspend fun migratePlaintextApiKey() {
        val legacy = store.data.first()[LEGACY_API_KEY] ?: return
        val sealed = if (legacy.isBlank()) null else sealSecret(legacy)
        store.edit { prefs ->
            if (sealed != null && prefs[secretKey(KEY_API)] == null) prefs[secretKey(KEY_API)] = sealed
            prefs.remove(LEGACY_API_KEY)
        }
    }

    companion object {
        const val DEFAULT_MODEL = "gpt-6.3-astra"
        const val DEFAULT_FAST_MODE = true
        /** "Ideas for this screen" until the user picks "Talk right away", which may open the microphone by itself. */
        val DEFAULT_ASSIST_ACTION: AssistAction = AssistAction.SUGGEST
        /** Dictation follows the device language until the user picks one. */
        val DEFAULT_VOICE_LANGUAGE: VoiceLanguage = VoiceLanguage.SYSTEM
        /** OpenAI's light model: the fast helper and side calls (see [ModelProviders.lightModel]). */
        const val ROUTINE_LIGHT_MODEL = "gpt-6-luna"
        /** The fast helper's model: quick, with a large quota. */
        const val HELPER_MODEL = ROUTINE_LIGHT_MODEL
        /**
         * Default reasoning effort for Gemini (`"none"`, constant per session to preserve prefix cache on `gemini-3.5-flash-lite`);
         * non-Gemini providers use [reasoningEffort] (`"low"`).
         */
        const val REASONING_EFFORT = "none"
        const val GEMINI_ROUTINE_MAX_OUTPUT_TOKENS = 256
        const val GEMINI_COMPLEX_MAX_OUTPUT_TOKENS = 512

        fun reasoningEffort(mode: AuthMode?): String = if (mode == AuthMode.GEMINI) REASONING_EFFORT else "low"

        fun maxOutputTokens(mode: AuthMode?, routine: Boolean): Int? =
            if (mode == AuthMode.GEMINI) {
                if (routine) GEMINI_ROUTINE_MAX_OUTPUT_TOKENS else GEMINI_COMPLEX_MAX_OUTPUT_TOKENS
            } else {
                null
            }
        const val KEY_API = "api_key"
        const val KEY_GROQ = "groq_api_key"
        const val KEY_ELEVENLABS = "elevenlabs_api_key"
        const val DEFAULT_GEMINI_VOICE = "Aoede"
        val GEMINI_HUMAN_VOICES = listOf("Aoede", "Kore", "Puck", "Charon", "Fenrir", "Zephyr", "Leda", "Orus", "Fola")
        const val DEFAULT_LIVE_MODEL = "gemini-live-1"
        val LIVE_MODELS = setOf("gemini-live-1", "gemini-4-live")
        /** Sign in with ChatGPT plan usage: the sign-in, each account's registration and this install's host id. */
        const val KEY_PLAN_TOKENS = "chatgpt_plan_tokens"
        const val KEY_PLAN_REGISTRATIONS = "chatgpt_plan_registrations"
        /** The one client id per install of earlier builds; becomes a registration when next read. */
        const val KEY_PLAN_CLIENT = "chatgpt_plan_client"
        const val KEY_PLAN_HOST = "chatgpt_plan_host"

        private val LEGACY_API_KEY = stringPreferencesKey("api_key")
        /** The older ChatGPT sign-in's tokens; see [dropRetiredSecrets]. */
        private val RETIRED_SECRETS = listOf(stringPreferencesKey("secret_chatgpt_tokens"))
        /** The usage limit's switches, the home tiles, notification analysis and the daily summary; see [dropRetiredPrefs]. */
        private val RETIRED_PREFS: List<Preferences.Key<*>> = listOf(
            booleanPreferencesKey("usage_alert_80"), booleanPreferencesKey("usage_auto_fast_off"), stringPreferencesKey("today_layout"),
            booleanPreferencesKey("understand_notifications"), booleanPreferencesKey("understand_notice_shown"), intPreferencesKey("summary_minute"),
            // "AI 안전 검사": the model always declares each step's risk now.
            booleanPreferencesKey("risk_judge"),
            // "모델에 보내는 화면 내용": the model always gets the whole screen, screenshots included.
            stringPreferencesKey("screen_content"),
            // "펼친 화면에서": unfolded screens show the single chat now.
            stringPreferencesKey("unfolded_layout"),
            // "추론 강도", "빠른 도우미" and "루틴은 가벼운 모델로": automatic now (medium effort, the helper always on
            // where the provider has a light model, routines on the chosen model).
            stringPreferencesKey("reasoning_effort"), booleanPreferencesKey("helper_model"), booleanPreferencesKey("routine_light_model"),
        )
        private val NOTIF_ASKED = booleanPreferencesKey("notifications_asked")
        private val PLAN_WELCOME = booleanPreferencesKey("plan_welcome_shown")
        private val PLAN_PAUSED_UNTIL = longPreferencesKey("plan_paused_until")
        private val AUTH_MODE = stringPreferencesKey("auth_mode")
        private val COMPATIBLE_BASE_URL = stringPreferencesKey("compatible_base_url")
        private val FAST_MODE = booleanPreferencesKey("fast_mode")
        private val THEME = stringPreferencesKey("theme_mode")
        private val WEB_SEARCH = booleanPreferencesKey("web_search")
        private val MEMORY_ON = booleanPreferencesKey("memory_enabled")
        private val AUTO_REMEMBER = booleanPreferencesKey("auto_remember")
        private val CALL_NAME = stringPreferencesKey("call_name")
        private val POLITE = booleanPreferencesKey("polite")
        private val ANSWER_LENGTH = stringPreferencesKey("answer_length")
        private val ABOUT_ME = stringPreferencesKey("about_me")

        /** "대화 기록 보관" choices in days; 0 = forever. */
        val RETENTION_OPTIONS = listOf(30, 90, 365, 0)

        /** "받아쓰기 대기 시간" choices in seconds. */
        const val DEFAULT_DICTATION_WAIT_SECONDS = 6
        val DICTATION_WAIT_OPTIONS = listOf(3, DEFAULT_DICTATION_WAIT_SECONDS, 10)
        const val DAY_MINUTES = 24 * 60

        private val RETENTION = intPreferencesKey("retention_days")
        private val CONFIRM_SEND = booleanPreferencesKey("confirm_send")
        private val ASSIST_ACTION = stringPreferencesKey("assist_action")
        private val CONTROL_SPEED = stringPreferencesKey("control_speed")
        private val QUIET_ON = booleanPreferencesKey("quiet_on")
        private val QUIET_START = intPreferencesKey("quiet_start")
        private val QUIET_END = intPreferencesKey("quiet_end")
        private val FONT_SIZE = stringPreferencesKey("font_size")
        private val VOICE_LANG = stringPreferencesKey("voice_language")
        private val DICTATION_WAIT_SECONDS = intPreferencesKey("dictation_wait_seconds")
        private val VOICE_AUTO_SEND = booleanPreferencesKey("voice_auto_send")
        private val FLOATING_BUTTON = booleanPreferencesKey("floating_voice_button")
        private val TREE_FIRST = booleanPreferencesKey("tree_first_screenshots")
        private val READ_ALOUD = booleanPreferencesKey("read_aloud")
        private val GEMINI_LIVE = booleanPreferencesKey("experimental_gemini_live")
        private val USE_GROQ_WHISPER = booleanPreferencesKey("use_groq_whisper")
        private val LIVE_MODEL = stringPreferencesKey("gemini_live_model")
        private val VOICE_ENGINE_MODE = stringPreferencesKey("voice_engine_mode")
        private val GEMINI_VOICE_NAME = stringPreferencesKey("gemini_voice_name")
        private val CLONED_VOICE_ID = stringPreferencesKey("cloned_voice_id")
        private val CLONED_VOICE_NAME = stringPreferencesKey("cloned_voice_name")
        private val CUSTOM_TTS_URL = stringPreferencesKey("custom_tts_url")
        private val CLONED_VOICES_JSON = stringPreferencesKey("cloned_voices_json")

        private inline fun <reified E : Enum<E>> enumOf(name: String?, default: E): E =
            name?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: default

        private fun secretKey(name: String) = stringPreferencesKey("secret_$name")
    }
}
