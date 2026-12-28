package com.phoneuse.chat

import com.phoneuse.cards.CardSpec
import com.phoneuse.model.InputItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put

/** Stored conversations. Flows re-emit after every write; [conversations] is newest-updated first. */
interface ChatRepository {
    fun conversations(): Flow<List<Conversation>>
    /** Live display window, including one older page before the given anchor. */
    fun timeline(before: TimelineCursor? = null): Flow<Timeline>
    fun messages(conversationId: Long): Flow<List<ChatMessage>>
    /** Bounded companion to the timeline. Explicit topic details and exports retain every row. */
    fun preview(conversationId: Long): Flow<List<ChatMessage>> =
        messages(conversationId).map { messages ->
            val tail = messages.takeLast(TimelineSql.SIZE)
            val card = messages.lastOrNull { it.cards.isNotEmpty() }
            if (card != null && tail.none { it.id == card.id }) listOf(card) + tail else tail
        }

    /** Only topics whose last turn was left unanswered when this process started. */
    suspend fun interruptedBefore(startedAt: Long): List<Long> =
        conversations().first().mapNotNull { topic ->
            val last = messages(topic.id).first().lastOrNull()
            topic.id.takeIf { last?.role == MessageRole.USER && last.createdAt < startedAt }
        }

    suspend fun historyWindow(
        conversationId: Long,
        maxChars: Int = HistoryBuilder.DEFAULT_MAX_CHARS,
        loadImage: (Attachment) -> InputItem.UserImage?,
    ): HistoryWindow =
        HistoryBuilder.window(messages(conversationId).first().asReversed().asSequence(), maxChars = maxChars, loadImage = loadImage)
    suspend fun history(conversationId: Long, loadImage: (Attachment) -> InputItem.UserImage?): List<InputItem> =
        historyWindow(conversationId, loadImage = loadImage).items
    suspend fun title(conversationId: Long): String? = conversations().first().firstOrNull { it.id == conversationId }?.title
    suspend fun createConversation(title: String): Long
    /**
     * Returns the new message id, or [NO_MESSAGE] (nothing stored) when the conversation does not exist (e.g.
     * deleted). [thirdParty]: the message carries (or came from a run that read) text the user did not write; the
     * conversation's [thirdPartySeen] flag is then written in the same write, before the message.
     */
    suspend fun addMessage(
        conversationId: Long,
        role: MessageRole,
        text: String,
        steps: List<StepLog> = emptyList(),
        cards: List<CardSpec> = emptyList(),
        extras: ReplyExtras = ReplyExtras.NONE,
        attachments: List<Attachment> = emptyList(),
        thirdParty: Boolean = false,
    ): Long

    suspend fun rename(conversationId: Long, title: String)
    /** Removes the conversation together with all of its messages and their attachment files. */
    suspend fun delete(conversationId: Long)

    /**
     * Whether a run of this conversation ever read text the user did not write: its history may carry
     * that text, so later runs start history-tainted. False for an unknown conversation.
     */
    suspend fun thirdPartySeen(conversationId: Long): Boolean

    /** Records [thirdPartySeen] for the conversation; it is never cleared. */
    suspend fun markThirdPartySeen(conversationId: Long)

    companion object {
        const val NO_MESSAGE = -1L
    }
}

/** Summary-only rows keep their original string format. Richer rows share the same steps_json column. */
object StepsCodec {
    fun encode(steps: List<StepLog>): String = buildJsonArray {
        for (step in steps) {
            if (step.detail == null && step.diagnostic == null) add(step.text)
            else addJsonObject {
                put("text", step.text)
                step.detail?.let { put("detail", it) }
                step.diagnostic?.let { put("diagnostic", it) }
                step.observation?.let { put("observation", it) }
            }
        }
    }.toString()

    fun decode(raw: String?): List<StepLog> {
        if (raw.isNullOrEmpty()) return emptyList()
        val entries = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonArray ?: return emptyList()
        return entries.mapNotNull { entry ->
            if (entry is JsonObject) {
                val detail = entry["detail"].stringValue()?.takeIf(String::isNotBlank)
                val observation = if (detail != null) entry["observation"].stringValue()?.takeIf(String::isNotBlank) else null
                entry["text"].stringValue()?.let { StepLog(it, detail, observation, entry["diagnostic"].stringValue()) }
            } else {
                entry.stringValue()?.let { StepLog(it) }
            }
        }
    }

    private fun JsonElement?.stringValue() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
}
