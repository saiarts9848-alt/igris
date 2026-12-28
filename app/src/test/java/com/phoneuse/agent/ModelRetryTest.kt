package com.phoneuse.agent

import com.phoneuse.i18n.Lang
import com.phoneuse.model.ModelException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.random.Random

class ModelRetryTest {
    private var wasKorean = false

    @Before fun english() {
        wasKorean = Lang.korean
        Lang.korean = false
    }

    @After fun restore() {
        Lang.korean = wasKorean
    }

    @Test fun usageLimitDetectsQuotaExhaustedMessagesRegardlessOfStatus() {
        val cases = listOf(
            ModelException(429, "You exceeded your current quota, please check your plan", code = "RESOURCE_EXHAUSTED"),
            ModelException(429, "Quota exceeded for metric: generate_content_free_tier_requests"),
            ModelException(400, "quota exceeded", code = "RESOURCE_EXHAUSTED"),
            ModelException(429, "insufficient_quota", code = "insufficient_quota"),
            ModelException(403, "Your usage limit has been reached"),
        )
        for (err in cases) {
            assertTrue("expected usageLimit=true for ${err.message}", ModelRetry.usageLimit(err))
            assertFalse("expected shouldRetry=false for ${err.message}", ModelRetry.shouldRetry(err, 0))
            assertTrue(ModelRetry.message(err).contains("usage limit"))
        }
    }

    @Test fun transientResourceExhausted429IsRateLimitNotUsageLimit() {
        val err = ModelException(429, "RESOURCE_EXHAUSTED", retryAfterMs = 7_000L, code = "RESOURCE_EXHAUSTED")
        assertFalse(ModelRetry.usageLimit(err))
        assertTrue(ModelRetry.isRateLimitOrQuota(err))
        assertTrue(ModelRetry.shouldRetry(err, 0))
        assertEquals(7_000L, ModelRetry.delayMs(err, 0, Random(0)))
        assertEquals(
            ModelRetry.MAX_WAIT_MS,
            ModelRetry.delayMs(ModelException(429, "RESOURCE_EXHAUSTED", retryAfterMs = 90_000L), 0, Random(0)),
        )
        assertTrue(ModelRetry.message(err).contains("rate limited"))
    }

    @Test fun non429ResourceExhaustedCodeIsRecognizedAsRateLimitOrQuota() {
        val err = ModelException(400, "generic error", code = "RESOURCE_EXHAUSTED")
        assertTrue(err.isRateLimitOrQuota)
        assertTrue(ModelRetry.isRateLimitOrQuota(err))
    }
}
