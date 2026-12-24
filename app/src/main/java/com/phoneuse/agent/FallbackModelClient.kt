package com.phoneuse.agent

import com.phoneuse.i18n.tr
import com.phoneuse.model.InputItem
import com.phoneuse.model.ModelClient
import com.phoneuse.model.ModelStatusObserver
import com.phoneuse.model.ModelTurn
import com.phoneuse.model.ToolSpec
import com.phoneuse.model.WebSearchCall
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Wraps an ordered list of model candidates (primary first, then configured fallbacks).
 * On HTTP 429 or quota exhaustion, rotates immediately to the next candidate and remembers it for
 * subsequent turns in the same run so exhausted providers are not retried on every step.
 * Reports switches through [onStatus] and any [ModelStatusObserver] in the coroutine context.
 */
class FallbackModelClient(
    private val candidates: List<Candidate>,
    private val onStatus: ((String) -> Unit)? = null,
) : ModelClient {
    data class Candidate(val name: String, val client: ModelClient)

    init {
        require(candidates.isNotEmpty()) { "FallbackModelClient requires at least one candidate" }
    }

    private val active = AtomicInteger(0)

    /** Name of the candidate currently selected for the next turn. */
    val activeName: String get() = candidates[active.get().coerceIn(0, candidates.lastIndex)].name

    override fun endRun() {
        candidates.forEach { it.client.endRun() }
    }

    internal suspend fun nextWithRetry(
        instructions: String,
        input: List<InputItem>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit,
        onSearch: (WebSearchCall) -> Unit,
        onRetry: () -> Unit,
        random: Random,
    ): ModelTurn {
        val observer = currentCoroutineContext()[ModelStatusObserver]
        return ModelRetry.callWithFallback(
            candidateCount = candidates.size,
            startIndex = active.get(),
            onRetry = onRetry,
            onSwitch = { from, to, error ->
                active.set(to)
                val fromName = candidates[from].name
                val toName = candidates[to].name
                val note = if (ModelRetry.usageLimit(error) || error.status != 429) {
                    tr(
                        "Quota reached on $fromName — switching to $toName",
                        "$fromName 사용 한도 초과 — ${toName}(으)로 전환해요",
                    )
                } else {
                    tr(
                        "Rate limit on $fromName — switching to $toName",
                        "$fromName 속도 제한 — ${toName}(으)로 전환해요",
                    )
                }
                observer?.accept?.invoke(note)
                onStatus?.invoke(note)
            },
            random = random,
        ) { idx ->
            candidates[idx].client.next(instructions, input, tools, onTextDelta, onSearch)
        }
    }

    override suspend fun next(
        instructions: String,
        input: List<InputItem>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit,
    ): ModelTurn = nextWithRetry(instructions, input, tools, onTextDelta, {}, {}, Random.Default)

    override suspend fun next(
        instructions: String,
        input: List<InputItem>,
        tools: List<ToolSpec>,
        onTextDelta: (String) -> Unit,
        onSearch: (WebSearchCall) -> Unit,
    ): ModelTurn = nextWithRetry(instructions, input, tools, onTextDelta, onSearch, {}, Random.Default)
}
