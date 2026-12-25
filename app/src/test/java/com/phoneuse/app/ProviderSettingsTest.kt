package com.phoneuse.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.phoneuse.security.SecretBox
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the AI models page reads and removes per provider, whichever one is the default. */
class ProviderSettingsTest {
    private class MemoryPrefs : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        private val lock = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            lock.withLock { transform(state.value).also { state.value = it } }
    }

    private val box = object : SecretBox {
        override fun seal(plain: String) = plain
        override fun open(sealed: String): String? = sealed
    }
    private val prefs = MemoryPrefs()
    private val settings = SettingsStore(prefs, box)

    @Test fun eachProviderKeepsItsOwnModelWhileAnotherIsTheDefault() = runBlocking {
        settings.setAuthMode(AuthMode.CHATGPT)
        settings.setModel("claude-x", AuthMode.CLAUDE)
        assertEquals("claude-x", settings.modelFor(AuthMode.CLAUDE).first())
        assertFalse(settings.modelAutoFor(AuthMode.CLAUDE).first())
        assertTrue(settings.modelAutoFor(AuthMode.GEMINI).first())
        assertEquals(ModelProviders.defaultModel(AuthMode.GEMINI), settings.modelFor(AuthMode.GEMINI).first())
    }

    @Test fun clearingTheCompatibleServerForgetsItsKeyAndModels() = runBlocking {
        settings.saveCompatibleServer("https://a.example/v1/", "key-a")
        settings.setModel("m-a", AuthMode.COMPATIBLE)
        settings.saveCompatibleServer("https://b.example/v1/", "key-b")
        settings.clearCompatibleServer()
        assertEquals("" to "", settings.compatibleCredentials())
        assertEquals("", settings.modelFor(AuthMode.COMPATIBLE).first())
        assertTrue(prefs.state.value.asMap().keys.none { it.name.startsWith("model_server_") || it.name == "model_compatible" })
    }

    @Test fun anOldScreenContentChoiceIsDropped() = runBlocking {
        prefs.edit { it[stringPreferencesKey("screen_content")] = "TEXT_ONLY" }
        settings.dropRetiredPrefs()
        assertFalse(prefs.state.value.contains(stringPreferencesKey("screen_content")))
    }

    @Test fun geminiBackupKeysAreParsedDeduplicatedAndOrderedAfterPrimary() = runBlocking {
        settings.setProviderKey(AuthMode.GEMINI, "AIza-primary")
        settings.setGeminiBackupKeys(" AIza-backup1 , AIza-primary ; AIza-backup2\n,AIza-backup1 ")
        assertEquals("AIza-backup1,AIza-primary,AIza-backup2", settings.geminiBackupKeys.first())
        assertEquals(listOf("AIza-primary", "AIza-backup1", "AIza-backup2"), settings.geminiKeys())
        settings.setGeminiBackupKeys("   ")
        assertEquals("", settings.geminiBackupKeys.first())
        assertEquals(listOf("AIza-primary"), settings.geminiKeys())
    }

    @Test fun fallbackBackendsIncludeConfiguredApiProvidersWithSavedKeysAndSkipPrimary() = runBlocking {
        settings.setAuthMode(AuthMode.GEMINI)
        settings.setProviderKey(AuthMode.GEMINI, "AIza-primary")
        settings.setGeminiBackupKeys("AIza-backup1, AIza-backup2")
        settings.saveCompatibleServer("https://api.groq.com/openai/v1/", "gsk-test-key")
        settings.setModel("llama-3.3-70b-versatile", AuthMode.COMPATIBLE)
        settings.setProviderKey(AuthMode.GROK, "xai-test-key")

        val planAuth = object : com.phoneuse.model.ModelAuth {
            override val baseUrl = "https://api.openai.com/v1/"
            override val unauthorizedMessage = "unauth"
            override suspend fun headers() = emptyMap<String, String>()
            override suspend fun onUnauthorized() = false
        }
        val primary = settings.chosenBackend(planAuth)!!
        assertEquals(AuthMode.GEMINI, primary.mode)
        assertEquals("Gemini", primary.displayName)

        val fallbacks = settings.fallbackBackends(primary)
        assertEquals(listOf(AuthMode.COMPATIBLE, AuthMode.GROK), fallbacks.map { it.mode })
        assertEquals(listOf("Groq", "Grok"), fallbacks.map { it.displayName })
        assertEquals("llama-3.3-70b-versatile", fallbacks[0].selection.main)

        // A compatible server without a saved key is excluded from API-key fallbacks.
        settings.saveCompatibleServer("https://openrouter.ai/api/v1/", "")
        settings.setModel("google/gemini-2.0-flash-exp:free", AuthMode.COMPATIBLE)
        assertEquals(listOf(AuthMode.GROK), settings.fallbackBackends(primary).map { it.mode })

        // Coordinate-space safety: Gemini (NORMALIZED_1000) prefers matching GROK before Claude (IMAGE_PIXELS),
        // and OpenAI API_KEY is excluded from fallback order.
        settings.setProviderKey(AuthMode.CLAUDE, "sk-ant-test-key")
        settings.setProviderKey(AuthMode.API_KEY, "sk-openai-test-key")
        assertEquals(listOf(AuthMode.GROK, AuthMode.CLAUDE), settings.fallbackBackends(primary).map { it.mode })
    }
}
