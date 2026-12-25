package com.phoneuse.app

import androidx.datastore.preferences.core.mutablePreferencesOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelProvidersTest {
    @Test fun onlyHostedSearchBackendsReceiveTheWebSearchHint() {
        val supported = setOf(AuthMode.CHATGPT, AuthMode.API_KEY, AuthMode.CLAUDE)
        for (mode in AuthMode.entries) {
            for (enabled in listOf(false, true)) {
                val prompt = com.phoneuse.agent.AgentPrompt.build(
                    com.phoneuse.agent.Personalization(), memoryOn = false, autoRemember = false,
                    webSearch = ModelProviders.supportsWebSearch(mode) && enabled,
                )
                assertEquals(enabled && mode in supported, com.phoneuse.agent.AgentPrompt.WEB_SEARCH_HINT in prompt)
            }
        }
    }

    @Test fun fastModeIsForTheChatGptPlanAndAnOpenAiApiKey() {
        assertEquals(listOf(AuthMode.CHATGPT, AuthMode.API_KEY), AuthMode.entries.filter { ModelProviders.supportsFast(it) })
    }

    @Test fun astraIsOfferedWithTheChatGptPlanAndWithAnApiKey() {
        for (mode in listOf(AuthMode.CHATGPT, AuthMode.API_KEY)) {
            assertTrue(ModelProviders.presets(mode).contains("gpt-6-astra"))
            assertTrue(ModelProviders.presets(mode).contains("gpt-6.1-terra"))
            assertEquals("gpt-6.3-astra", ModelProviders.presets(mode).first())
        }
    }

    @Test fun aNewerListedModelBecomesTheDefaultUnlessOneWasPicked() {
        val prefs = mutablePreferencesOf()
        assertEquals("gpt-6.3-astra", ModelProviders.chosenModel(prefs, AuthMode.CHATGPT))
        val (default, light) = ModelProviders.upgrades(AuthMode.CHATGPT, listOf("gpt-6.3-astra", "gpt-6.4-sol", "gpt-6.2-terra", "gpt-6-luna", "gpt-7-luna"))
        assertEquals("gpt-6.4-sol", default)
        assertEquals("gpt-7-luna", light)
        prefs[ModelProviders.autoPref(AuthMode.CHATGPT)] = default!!
        prefs[ModelProviders.autoLightPref(AuthMode.CHATGPT)] = light!!
        assertEquals("gpt-6.4-sol", ModelProviders.chosenModel(prefs, AuthMode.CHATGPT))
        assertEquals("gpt-7-luna", ModelProviders.lightModel(prefs, AuthMode.CHATGPT))
        prefs[ModelProviders.modelPref(AuthMode.CHATGPT)] = "gpt-6-astra"
        assertEquals("gpt-6-astra", ModelProviders.chosenModel(prefs, AuthMode.CHATGPT))
    }

    @Test fun autoUsesAvailableModelsAndKeepsTheHelperSeparate() {
        val prefs = mutablePreferencesOf()
        val mode = AuthMode.API_KEY
        val ids = listOf("gpt-6.3-astra", "gpt-6.3-sol", "gpt-7-preview", "gpt-8-mini", "gpt-9-luna", "gpt-7-astra-20261001")
        assertEquals("gpt-6.3-astra", ModelProviders.upgrades(mode, ids).first)
        assertEquals("gpt-6.10-terra", ModelProviders.upgrades(mode, ids + "gpt-6.10-terra").first)
        assertEquals("gpt-7", ModelProviders.upgrades(mode, ids + "gpt-7").first)
        assertEquals("gpt-6.2-sol", ModelProviders.upgrades(mode, listOf("gpt-6.2-sol")).first)
        prefs[ModelProviders.autoPref(mode)] = "gpt-6.2-sol"
        assertEquals("gpt-6.2-sol", ModelProviders.chosenModel(prefs, mode))
        prefs[ModelProviders.autoLightPref(AuthMode.CHATGPT)] = "gpt-7-terra"
        assertEquals(SettingsStore.ROUTINE_LIGHT_MODEL, ModelProviders.lightModel(prefs, AuthMode.CHATGPT))
    }

    @Test fun aModelPickedByHandStaysEvenIfItIsTerra() {
        val prefs = mutablePreferencesOf()
        prefs[ModelProviders.modelPref(AuthMode.CHATGPT)] = "gpt-6.1-terra"
        assertEquals("gpt-6.1-terra", ModelProviders.chosenModel(prefs, AuthMode.CHATGPT))
    }

    @Test fun grokHasNoLightModelAndGeminiUsesFlashLite() {
        assertEquals(null, ModelProviders.lightModel(mutablePreferencesOf(), AuthMode.GROK))
        assertEquals(ModelProviders.GEMINI_DEFAULT, ModelProviders.lightModel(mutablePreferencesOf(), AuthMode.GEMINI))
    }

    @Test fun anOpenAiKeyListsTheGptChatgptAndOFamiliesOnly() {
        for (id in listOf("gpt-6.1-terra", "chatgpt-6-latest", "o5", "o4-mini")) assertTrue(id, ModelProviders.openAiChatModel(id))
        for (id in listOf("text-embedding-3-large", "whisper-1", "dall-e-3", "gpt-6-transcribe", "gpt-6-realtime", "omni-moderation-latest", "gpt-image-2", "gpt-6-tts"))
            assertFalse(id, ModelProviders.openAiChatModel(id))
    }
}
