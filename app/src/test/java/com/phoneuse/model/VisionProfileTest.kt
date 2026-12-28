package com.phoneuse.model

import com.phoneuse.screen.CoordinateFormat.IMAGE_PIXELS
import com.phoneuse.screen.CoordinateFormat.NORMALIZED_1000
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionProfileTest {
    @Test fun theModelIdDecidesWhoeverServesIt() {
        for (id in listOf("claude-opus-4-8", "anthropic/claude-sonnet-4.5", "gpt-5.5", "openai/gpt-4o", "o3", "codex-mini")) {
            assertEquals(id, IMAGE_PIXELS, VisionProfile.of(id).format)
            assertTrue(id, VisionProfile.of(id).confirmed)
        }
        for (id in listOf("gemini-3-pro", "google/gemini-2.5-flash", "models/gemini-3-flash")) {
            assertEquals(id, NORMALIZED_1000, VisionProfile.of(id).format)
            assertTrue(id, VisionProfile.of(id).confirmed)
        }
        // Not documented by the provider: our default, and marked so.
        for (id in listOf("grok-4", "x-ai/grok-4", "qwen3-vl", "llama-4", "my-own-model")) {
            assertEquals(id, NORMALIZED_1000, VisionProfile.of(id).format)
            assertFalse(id, VisionProfile.of(id).confirmed)
        }
    }

    @Test fun anUnknownIdFollowsTheProvidersOwnFamily() {
        assertEquals(IMAGE_PIXELS, VisionProfile.of("internal-preview", fallback = "gpt-5.5").format)
        // A known family wins over the provider it is reached through.
        assertEquals(NORMALIZED_1000, VisionProfile.of("gemini-3-pro", fallback = "gpt-5.5").format)
    }

    @Test fun claudesImageLimitFollowsItsVersion() {
        for (id in listOf("claude-opus-4-7", "claude-opus-4-8", "claude-sonnet-5", "claude-opus-5-5", "anthropic/claude-opus-4.8")) {
            assertEquals(id, 4784, VisionProfile.of(id).limits.maxPatches)
        }
        for (id in listOf("claude-sonnet-4-5", "claude-sonnet-4-5-20250929", "claude-opus-4-20250514", "claude-haiku-5-5", "claude-3-5-sonnet-latest")) {
            assertEquals(id, 1568, VisionProfile.of(id).limits.maxPatches)
        }
    }

    @Test fun onlyGptModelsThatTakeOriginalDetailGetIt() {
        for (id in listOf("gpt-5.4", "gpt-5.4-mini", "gpt-5.5", "gpt-5.6", "gpt-6-astra", "openai/gpt-5.5")) assertEquals(id, "original", VisionProfile.of(id).detail)
        for (id in listOf("gpt-5.2", "gpt-5.1", "gpt-4o", "o3", "claude-opus-4-8", "gemini-3-pro", "grok-4")) assertEquals(id, null, VisionProfile.of(id).detail)
    }

    @Test fun geminiMaxEdgeIsTightenedTo640() {
        assertEquals(640, VisionProfile.of("gemini-2.5-flash-lite").limits.maxEdge)
        assertEquals(640, VisionProfile.of("gemini-2.5-flash").limits.maxEdge)
    }
}
