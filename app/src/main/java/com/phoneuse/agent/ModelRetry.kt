package com.phoneuse.agent

import com.phoneuse.i18n.tr
import com.phoneuse.model.ModelException
import com.phoneuse.model.ModelFailure
import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * When and how long to retry a failed model call; shared by the main loop and the delegate helper.
 *
 * - A network error (no status) is retried [NETWORK_RETRIES] times, but only once when the stream had already sent
 *   output (a long turn that broke midway would run, and bill, all over again).
 * - A 429 or 5xx is retried [RATE_RETRIES] times with exponential backoff and jitter, waiting at least what the server
 *   asked for (Retry-After or a rate-limit reset header), never more than [MAX_WAIT_MS] at a time.
 * - A usage cap (the subscription is exhausted for hours), any other 4xx, a context overflow and a response the
 *   model ended early are never retried: the same request cannot succeed now.
 */
internal object ModelRetry {
    const val NETWORK_RETRIES = 2
    const val RATE_RETRIES = 4
    const val BASE_MS = 1000L
    const val MAX_WAIT_MS = 30_000L

    fun usageLimit(e: ModelException): Boolean {
        if (e.code in USAGE_CODES) return true
        val m = e.message.orEmpty()
        if (USAGE_CODES.any { m.contains(it) }) return true
        return QUOTA_EXHAUSTED_MARKERS.any { m.contains(it, ignoreCase = true) }
    }

    fun contextOverflow(e: ModelException): Boolean =
        e.code == "context_length_exceeded" || e.message.orEmpty().contains("context_length_exceeded") ||
            e.message.orEmpty().contains("maximum context length", ignoreCase = true) ||
            e.message.orEmpty().contains("exceeds the context window", ignoreCase = true)

    /** Whether attempt number [attempt] (0 = the first retry) may go after [e]. */
    fun shouldRetry(e: ModelException, attempt: Int): Boolean {
        if (!e.retryable || usageLimit(e) || contextOverflow(e)) return false
        val status = e.status
        return when {
            status == null -> attempt < (if (e.afterOutput) 1 else NETWORK_RETRIES)
            status == 429 || status >= 500 -> attempt < RATE_RETRIES
            else -> false
        }
    }

    /** The wait before retry [attempt]: 1 s, 2 s, 4 s, ... plus up to 50% jitter, at least Retry-After, capped. */
    fun delayMs(e: ModelException, attempt: Int, random: Random = Random.Default): Long {
        val backoff = BASE_MS shl attempt.coerceAtMost(5)
        val jittered = backoff + (backoff * 0.5 * random.nextDouble()).toLong()
        return maxOf(jittered, e.retryAfterMs ?: 0L).coerceAtMost(MAX_WAIT_MS)
    }

    /** True on HTTP 429 or a quota-exhausted error that warrants key rotation or provider fallback. */
    fun isRateLimitOrQuota(e: ModelException): Boolean = e.isRateLimitOrQuota

    /** Calls [block], retrying as above; [onRetry] runs before each wait. Throws the last [ModelException]. */
    suspend fun <T> call(onRetry: () -> Unit = {}, random: Random = Random.Default, block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: ModelException) {
                if (!shouldRetry(e, attempt)) throw e
                onRetry()
                delay(delayMs(e, attempt, random))
                attempt++
            }
        }
    }

    /**
     * Runs [block] over candidates `0 until candidateCount`, starting at [startIndex].
     * On HTTP 429 or quota failure, immediately advances to the next candidate when one exists, calling
     * [onSwitch] with `(fromIndex, toIndex, error)` and [onRetry] so any partial output is reset.
     * Transient errors or a 429 on the final candidate use the normal backoff retry loop.
     */
    suspend fun <T> callWithFallback(
        candidateCount: Int,
        startIndex: Int = 0,
        onRetry: () -> Unit = {},
        onSwitch: (fromIndex: Int, toIndex: Int, error: ModelException) -> Unit = { _, _, _ -> },
        random: Random = Random.Default,
        block: suspend (index: Int) -> T,
    ): T {
        require(candidateCount > 0) { "candidateCount must be positive" }
        var index = startIndex.coerceIn(0, candidateCount - 1)
        var attempt = 0
        while (true) {
            try {
                return block(index)
            } catch (e: ModelException) {
                if (index + 1 < candidateCount && isRateLimitOrQuota(e)) {
                    val from = index
                    index++
                    attempt = 0
                    onSwitch(from, index, e)
                    onRetry()
                    continue
                }
                if (!shouldRetry(e, attempt)) throw e
                onRetry()
                delay(delayMs(e, attempt, random))
                attempt++
            }
        }
    }

    /** What the user is told when a model call finally failed with [e]. */
    fun message(e: ModelException): String = when {
        // Already said in full by the plan route (planFailure), and it must not promise a reset or a quick retry.
        e.code == ModelException.PLAN_USAGE_LIMIT -> e.message.orEmpty()
        usageLimit(e) -> tr(
            "You've reached your model usage limit. Try again after it resets, or switch the model or sign-in in Settings.",
            "모델 사용 한도에 도달했어요. 한도가 초기화된 뒤 다시 시도하거나 설정에서 모델이나 로그인 방식을 바꿔 주세요.",
        )
        e.status == 429 -> tr("The model is busy (rate limited). Please try again in a moment.", "모델 요청이 너무 많아요(속도 제한). 잠시 후 다시 시도해 주세요.")
        // The chat sees this reply (overflowNotice) and starts the next message in a new topic.
        contextOverflow(e) -> tr(OVERFLOW_EN, OVERFLOW_KO)
        e.failure == ModelFailure.NETWORK -> tr("Couldn't reach the model. Check your internet connection and try again.", "모델에 연결하지 못했어요. 인터넷 연결을 확인하고 다시 시도해 주세요.")
        e.failure == ModelFailure.STREAM_ENDED -> tr("The model's answer was cut off. Please try again.", "모델 응답이 중간에 끊겼어요. 다시 시도해 주세요.")
        e.failure == ModelFailure.STOPPED_EARLY -> {
            val why = e.code?.removePrefix("incomplete:")?.let { " ($it)" }.orEmpty()
            tr("The model stopped before finishing its answer$why. Please try again.", "모델이 답을 끝내기 전에 멈췄어요$why. 다시 시도해 주세요.")
        }
        e.failure == ModelFailure.BAD_RESPONSE -> tr("The model's answer couldn't be read. Please try again.", "모델 응답을 읽지 못했어요. 다시 시도해 주세요.")
        else -> tr("Model call failed: ${e.message}", "모델 호출 실패: ${e.message}")
    }

    private const val OVERFLOW_EN = "This conversation got long, so I'll pick up fresh from your next request. Please send it again."
    private const val OVERFLOW_KO = "대화가 길어져서 다음 요청부터 새로 이어갈게요. 다시 보내 주세요."

    /** Whether a stored reply is the context-overflow failure, in either language. */
    fun overflowNotice(text: String): Boolean = text.trim().let { it == OVERFLOW_EN || it == OVERFLOW_KO }

    private val USAGE_CODES = setOf("usage_limit_reached", "usage_not_included", "insufficient_quota")
    private val QUOTA_EXHAUSTED_MARKERS = listOf("usage limit", "quota exceeded", "exceeded your current quota")
}
