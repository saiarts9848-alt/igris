package com.phoneuse.agent

/**
 * Lightweight in-memory rolling 4-turn conversation buffer (<= ~300 tokens / 1,200 chars)
 * shared across [com.phoneuse.voice.IgrisVoiceService], [AgentLoop], and [com.phoneuse.research.ResearchSkill].
 */
object IgrisConversationMemory {
    private const val MAX_TURNS = 4
    private const val MAX_TOTAL_CHARS = 1_200
    private const val MAX_SIDE_CHARS = 160

    data class Turn(val user: String, val assistant: String)

    private val turns = ArrayDeque<Turn>()

    @Synchronized
    fun record(userText: String, assistantText: String) {
        val u = userText.replace(Regex("\\s+"), " ").trim().take(MAX_SIDE_CHARS)
        val a = assistantText.replace(Regex("\\s+"), " ").trim().take(MAX_SIDE_CHARS)
        if (u.isEmpty() || a.isEmpty()) return
        if (turns.size >= MAX_TURNS) turns.removeFirst()
        turns.addLast(Turn(u, a))
        trimToBudget()
    }

    @Synchronized
    fun formatForPrompt(): String? {
        if (turns.isEmpty()) return null
        return buildString {
            appendLine("Recent conversation with Sunny:")
            for (t in turns) {
                appendLine("Sunny: ${t.user}")
                appendLine("Igris: ${t.assistant}")
            }
        }.trim()
    }

    @Synchronized
    fun clear() {
        turns.clear()
    }

    private fun trimToBudget() {
        while (turns.size > 1 && totalChars() > MAX_TOTAL_CHARS) {
            turns.removeFirst()
        }
    }

    private fun totalChars(): Int = turns.sumOf { it.user.length + it.assistant.length + 16 }
}
