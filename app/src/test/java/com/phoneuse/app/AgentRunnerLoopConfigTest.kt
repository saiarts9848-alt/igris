package com.phoneuse.app

import com.phoneuse.agent.AgentLoop
import com.phoneuse.chat.HistoryBuilder
import com.phoneuse.screen.TreeCompressor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRunnerLoopConfigTest {
    @Test fun geminiUsesLeanBudgetsAndDisablesSpeculationLookupAndStepNotes() {
        val cfg = AgentRunner.loopConfigFor(AuthMode.GEMINI)
        assertEquals(HistoryBuilder.GEMINI_MAX_CHARS, cfg.historyMaxChars)
        assertEquals(AgentLoop.GEMINI_INPUT_BUDGET_CHARS, cfg.inputBudgetChars)
        assertFalse(cfg.describePreviousStep)
        assertFalse(cfg.speculation)
        assertFalse(cfg.allowLookupPlanner)
        assertEquals(TreeCompressor.GEMINI_MAX_ELEMENTS, cfg.maxTreeElements)
        assertEquals(TreeCompressor.GEMINI_MAX_LABEL, cfg.maxTreeLabel)
    }

    @Test fun nonGeminiAndNullKeepDefaultBudgetsAndFeatures() {
        for (mode in listOf(AuthMode.API_KEY, AuthMode.CLAUDE, AuthMode.GROK, AuthMode.COMPATIBLE, AuthMode.CHATGPT, null)) {
            val cfg = AgentRunner.loopConfigFor(mode)
            assertEquals(HistoryBuilder.DEFAULT_MAX_CHARS, cfg.historyMaxChars)
            assertEquals(AgentLoop.INPUT_BUDGET_CHARS, cfg.inputBudgetChars)
            assertTrue(cfg.describePreviousStep)
            assertTrue(cfg.speculation)
            assertTrue(cfg.allowLookupPlanner)
            assertEquals(TreeCompressor.DEFAULT_MAX_ELEMENTS, cfg.maxTreeElements)
            assertEquals(TreeCompressor.DEFAULT_MAX_LABEL, cfg.maxTreeLabel)
        }
    }

    @Test fun reasoningEffortUsesNoneForGeminiAndLowForOthers() {
        assertEquals("none", SettingsStore.REASONING_EFFORT)
        assertEquals("none", SettingsStore.reasoningEffort(AuthMode.GEMINI))
        for (mode in listOf(AuthMode.API_KEY, AuthMode.CLAUDE, AuthMode.GROK, AuthMode.COMPATIBLE, AuthMode.CHATGPT, null)) {
            assertEquals("low", SettingsStore.reasoningEffort(mode))
        }
    }
}
