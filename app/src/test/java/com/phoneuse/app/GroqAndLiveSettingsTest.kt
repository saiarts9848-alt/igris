package com.phoneuse.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.phoneuse.i18n.Lang
import com.phoneuse.security.SecretBox
import com.phoneuse.ui.settings.SettingsDest
import com.phoneuse.ui.settings.SettingsIndex
import com.phoneuse.ui.settings.StoredCredential
import com.phoneuse.ui.settings.loadCredentials
import com.phoneuse.ui.settings.maskKey
import com.phoneuse.ui.settings.removeCredential
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GroqAndLiveSettingsTest {
    private class MemoryPrefs : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        private val lock = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            lock.withLock { transform(state.value).also { state.value = it } }
    }

    private val box = object : SecretBox {
        override fun seal(plain: String) = "sealed:$plain"
        override fun open(sealed: String): String? =
            sealed.takeIf { it.startsWith("sealed:") }?.removePrefix("sealed:")
    }

    private lateinit var prefs: MemoryPrefs
    private lateinit var settings: SettingsStore
    private var wasKorean = false

    @Before fun setUp() {
        wasKorean = Lang.korean
        Lang.korean = false
        prefs = MemoryPrefs()
        settings = SettingsStore(prefs, box)
    }

    @After fun tearDown() {
        Lang.korean = wasKorean
    }

    @Test fun groqKeyIsSealedInSecretBoxAndNeverStoredInPlaintext() = runBlocking {
        val raw = "gsk_test_1234567890abcdef"
        settings.setGroqApiKey("  $raw  ")

        assertEquals(raw, settings.groqApiKey.first())
        val storedMap = prefs.state.value.asMap()
        val storedSecret = prefs.state.value[stringPreferencesKey("secret_${SettingsStore.KEY_GROQ}")]
        assertEquals("sealed:$raw", storedSecret)
        assertTrue(storedMap.values.none { it == raw })
    }

    @Test fun useGroqWhisperDefaultsAndActiveKeyBehavior() = runBlocking {
        // No key -> defaults false, active key null.
        assertEquals("", settings.groqApiKey.first())
        assertFalse(settings.useGroqWhisper.first())
        assertNull(settings.groqWhisperKeyIfActive())

        // Saving a key -> defaults true, active key returned.
        settings.setGroqApiKey("  gsk_alpha_123456  ")
        assertTrue(settings.useGroqWhisper.first())
        assertEquals("gsk_alpha_123456", settings.groqWhisperKeyIfActive())

        // Explicit false override -> respected, active key null.
        settings.setUseGroqWhisper(false)
        assertFalse(settings.useGroqWhisper.first())
        assertNull(settings.groqWhisperKeyIfActive())

        // Clearing key removes USE_GROQ_WHISPER so saving a new key later defaults ON again.
        settings.setGroqApiKey("   ")
        assertEquals("", settings.groqApiKey.first())
        assertFalse(settings.useGroqWhisper.first())
        assertNull(settings.groqWhisperKeyIfActive())

        settings.setGroqApiKey("gsk_beta_654321")
        assertTrue(settings.useGroqWhisper.first())
        assertEquals("gsk_beta_654321", settings.groqWhisperKeyIfActive())
    }

    @Test fun liveModelDefaultsAndValidation() = runBlocking {
        assertEquals("gemini-live-1", settings.liveModel.first())

        settings.setLiveModel("gemini-4-live")
        assertEquals("gemini-4-live", settings.liveModel.first())

        // Invalid model IDs are ignored safely.
        settings.setLiveModel("gpt-4o-realtime")
        assertEquals("gemini-4-live", settings.liveModel.first())
        settings.setLiveModel("   ")
        assertEquals("gemini-4-live", settings.liveModel.first())

        settings.setLiveModel("  gemini-live-1  ")
        assertEquals("gemini-live-1", settings.liveModel.first())
    }

    @Test fun settingsIndexAndGroqCredentialContract() = runBlocking {
        val toggleMatches = SettingsIndex.search("groq whisper")
        assertTrue(toggleMatches.any { it.id == "voice.groqToggle" && it.dest == SettingsDest.VOICE })
        assertTrue(SettingsIndex.search("Groq API 키").any { it.id == "voice.groqKey" && it.dest == SettingsDest.VOICE })

        val key = "gsk_credential_abcd"
        settings.setGroqApiKey(key)
        val creds = loadCredentials(settings)
        val groqCred = creds.filterIsInstance<StoredCredential.GroqVoice>().single()
        assertEquals("groq_voice", groqCred.id)
        assertEquals("Groq Whisper API key", groqCred.title)
        assertEquals(maskKey(key), groqCred.detail)

        assertTrue(removeCredential(settings, OkHttpClient(), groqCred))
        assertEquals("", settings.groqApiKey.first())
        assertNull(settings.groqWhisperKeyIfActive())
    }
}
