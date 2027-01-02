package com.phoneuse.notes

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Serializable
data class IgrisNote(
    val id: String,
    val title: String,
    val topic: String,
    val createdAtMs: Long,
    val summary: String,
    val verifiedFacts: List<String> = emptyList(),
    val sourceUrls: List<String> = emptyList(),
)

/**
 * Local file-backed vault for Igris research notes (`context.filesDir/igris_notes/`).
 * Stores each note as both `<id>.json` (structured) and `<id>.md` (human-readable Markdown).
 */
class IgrisNotesStore(private val dir: File) {

    constructor(context: Context) : this(File(context.applicationContext.filesDir, DIR_NAME))

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    @Synchronized
    fun saveNote(note: IgrisNote): IgrisNote {
        if (!dir.exists()) dir.mkdirs()
        val safeId = sanitizeId(note.id.ifBlank { buildId(note.topic, note.createdAtMs) })
        val normalized = note.copy(
            id = safeId,
            title = note.title.trim().ifBlank { note.topic.trim().ifBlank { "Igris Note" } },
            topic = note.topic.trim().ifBlank { note.title.trim() },
            summary = note.summary.trim(),
            verifiedFacts = note.verifiedFacts.map { it.trim() }.filter { it.isNotEmpty() },
            sourceUrls = note.sourceUrls.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        )
        val jsonFile = File(dir, "$safeId.json")
        val mdFile = File(dir, "$safeId.md")
        jsonFile.writeText(json.encodeToString(normalized), Charsets.UTF_8)
        mdFile.writeText(toMarkdown(normalized), Charsets.UTF_8)
        _revision.value += 1
        logI("Saved note id=$safeId topic='${normalized.topic}' facts=${normalized.verifiedFacts.size} sources=${normalized.sourceUrls.size}")
        return normalized
    }

    @Synchronized
    fun listNotes(): List<IgrisNote> {
        if (!dir.isDirectory) return emptyList()
        val files = dir.listFiles { _, name -> name.endsWith(".json") } ?: return emptyList()
        return files.mapNotNull { file ->
            runCatching { json.decodeFromString<IgrisNote>(file.readText(Charsets.UTF_8)) }.getOrNull()
        }.sortedByDescending { it.createdAtMs }
    }

    fun searchNotes(query: String): List<IgrisNote> {
        val all = listNotes()
        val clean = query.trim().lowercase()
        if (clean.isEmpty()) return all
        val tokens = clean.split(WHITESPACE_REGEX).filter { it.length >= 2 }.ifEmpty { listOf(clean) }
        return all.mapNotNull { note ->
            val score = scoreNote(note, clean, tokens)
            if (score > 0) note to score else null
        }.sortedWith(
            compareByDescending<Pair<IgrisNote, Int>> { it.second }
                .thenByDescending { it.first.createdAtMs },
        ).map { it.first }
    }

    fun getLatestByTopic(topic: String): IgrisNote? {
        val clean = topic.trim()
        if (clean.isEmpty()) return null
        val norm = clean.lowercase()
        val all = listNotes()
        all.firstOrNull {
            it.topic.trim().equals(norm, ignoreCase = true) ||
                it.title.trim().equals(norm, ignoreCase = true)
        }?.let { return it }
        return searchNotes(clean).firstOrNull()
    }

    @Synchronized
    fun deleteNote(id: String): Boolean {
        val safeId = sanitizeId(id)
        if (safeId.isEmpty() || !dir.isDirectory) return false
        val jsonDeleted = File(dir, "$safeId.json").let { it.exists() && it.delete() }
        val mdDeleted = File(dir, "$safeId.md").let { it.exists() && it.delete() }
        val removed = jsonDeleted || mdDeleted
        if (removed) {
            _revision.value += 1
            logI("Deleted note id=$safeId")
        }
        return removed
    }

    private fun scoreNote(note: IgrisNote, fullQuery: String, tokens: List<String>): Int {
        val topicL = note.topic.lowercase()
        val titleL = note.title.lowercase()
        val summaryL = note.summary.lowercase()
        val factsL = note.verifiedFacts.joinToString("\n").lowercase()
        var score = 0
        if (topicL == fullQuery || titleL == fullQuery) score += 100
        if (topicL.contains(fullQuery)) score += 40
        if (titleL.contains(fullQuery)) score += 30
        if (summaryL.contains(fullQuery)) score += 15
        for (t in tokens) {
            if (topicL.contains(t)) score += 12
            if (titleL.contains(t)) score += 10
            if (summaryL.contains(t)) score += 5
            if (factsL.contains(t)) score += 4
        }
        return score
    }

    private fun toMarkdown(note: IgrisNote): String = buildString {
        val date = NOTE_DATE_FMT.format(Instant.ofEpochMilli(note.createdAtMs).atZone(ZoneId.systemDefault()))
        appendLine("# ${note.title}")
        appendLine()
        appendLine("- **Topic:** ${note.topic}")
        appendLine("- **Created:** $date")
        appendLine()
        appendLine("## Summary")
        appendLine(note.summary)
        if (note.verifiedFacts.isNotEmpty()) {
            appendLine()
            appendLine("## Verified Facts")
            note.verifiedFacts.forEach { appendLine("- $it") }
        }
        if (note.sourceUrls.isNotEmpty()) {
            appendLine()
            appendLine("## Sources")
            note.sourceUrls.forEach { appendLine("- $it") }
        }
    }

    companion object {
        private const val TAG = "IgrisNotes"
        const val DIR_NAME = "igris_notes"
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val SLUG_REGEX = Regex("[^a-z0-9]+")
        private val SAFE_ID_REGEX = Regex("[^a-zA-Z0-9_-]")
        private val NOTE_DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

        fun buildId(topic: String, createdAtMs: Long): String {
            val slug = topic.lowercase()
                .replace(SLUG_REGEX, "-")
                .trim('-')
                .take(32)
                .ifEmpty { "note" }
            return "${slug}_$createdAtMs"
        }

        private fun sanitizeId(raw: String): String =
            raw.trim().replace(SAFE_ID_REGEX, "_")

        private fun logI(msg: String) {
            runCatching { Log.i(TAG, msg) }
        }
    }
}
