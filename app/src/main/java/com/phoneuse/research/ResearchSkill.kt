package com.phoneuse.research

import android.util.Log
import com.phoneuse.app.AuthMode
import com.phoneuse.app.ModelProviders
import com.phoneuse.app.SettingsStore
import com.phoneuse.model.ChatCompletionsClient
import com.phoneuse.model.InputItem
import com.phoneuse.model.ModelException
import com.phoneuse.model.ModelOptions
import com.phoneuse.notes.IgrisNote
import com.phoneuse.notes.IgrisNotesStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Headless Lane-1 research, verification, note-lookup, and zero-click compare skill.
 *
 * - 0 browser clicks: fetches Wikipedia REST API, arXiv API, and trusted URLs via Jina Reader in parallel.
 * - Single-shot LLM call (`gemini-3.5-flash-lite`, `reasoning_effort = "none"`, `maxOutputTokens = 256`, `en-US`).
 * - Falls back once to OpenRouter `:free` if Gemini hits HTTP 429 and an OpenRouter key is configured.
 */
object ResearchSkill {

    private const val TAG = "IgrisResearch"
    const val GEMINI_MODEL = "gemini-3.5-flash-lite"
    const val OPENROUTER_BASE_URL = "https://openrouter.ai/api/v1/"
    const val OPENROUTER_FREE_MODEL = "openrouter/free"
    const val MAX_OUTPUT_TOKENS = 256
    const val SOURCE_TIMEOUT_MS = 5_000L
    const val MAX_SNIPPET_CHARS = 800

    private val json = Json { ignoreUnknownKeys = true }

    sealed interface ResearchIntent {
        data class ReadNotes(val topic: String) : ResearchIntent
        data class CompareNotes(val topicA: String, val topicB: String) : ResearchIntent
        data class ComparePageWithNote(val topic: String) : ResearchIntent
        data class CompareNoteWithNewInfo(val topic: String) : ResearchIntent
        data class Research(
            val topic: String,
            val urls: List<String> = emptyList(),
            val saveNote: Boolean = false,
        ) : ResearchIntent
    }

    data class SourceSnippet(
        val sourceName: String,
        val url: String,
        val text: String,
    )

    data class ResearchResult(
        val spokenText: String,
        val savedNote: IgrisNote? = null,
        val sourceCount: Int = 0,
        val usedWeb: Boolean = false,
        val usedLlm: Boolean = false,
    )

    interface LlmCaller {
        suspend fun complete(instructions: String, prompt: String): String
    }

    private val URL_REGEX = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)

    private val READ_NOTES_REGEX = Regex(
        """^(?:what\s+do\s+my\s+notes\s+say(?:\s+(?:about|on|for))?|check\s+my\s+notes(?:\s+(?:about|on|for))?|read\s+my\s+note(?:\s+(?:about|on|for))?)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val COMPARE_NOTES_PAIR_REGEX = Regex(
        """^compare\s+(?:my\s+)?notes?\s+(?:on|about)\s+(.+?)\s+(?:and|vs\.?|versus|with)\s+(?:my\s+notes?\s+(?:on|about)\s+)?(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val COMPARE_PAGE_NOTE_REGEX = Regex(
        """^compare\s+(?:this\s+)?(?:page|screen|article)\s+(?:with|to|against)\s+(?:my\s+)?notes?\s+(?:on|about)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val COMPARE_NOTE_NEW_REGEX = Regex(
        """^compare\s+(?:my\s+)?notes?\s+(?:on|about)\s+(.+?)\s+(?:with|to|against)\s+(?:new\s+info|new\s+information|latest(?:\s+info)?|the\s+web|online)$""",
        RegexOption.IGNORE_CASE,
    )

    private val COMPARE_GENERIC_REGEX = Regex(
        """^compare\s+(.+?)\s+(?:with|and|vs\.?|versus)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )

    private val RESEARCH_TRIGGER_REGEX = Regex(
        """\b(?:research|verify|check\s+facts?|trusted\s+sources?|make\s+(?:a\s+)?notes?|save\s+(?:a\s+)?note)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val SAVE_NOTE_TRIGGER_REGEX = Regex(
        """\b(?:make\s+(?:a\s+)?notes?|save\s+(?:a\s+)?note|save\s+it|save\s+this)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val STRIP_FILLER_REGEX = Regex(
        """\b(?:please|research|verify|check\s+facts?(?:\s+(?:on|about))?|using\s+trusted\s+sources?|from\s+trusted\s+sources?|trusted\s+sources?|and\s+make\s+(?:a\s+)?notes?|make\s+(?:a\s+)?notes?(?:\s+(?:on|about))?|and\s+save\s+(?:a\s+)?note|save\s+(?:a\s+)?note(?:\s+(?:on|about))?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_PUNCT_REGEX = Regex("[.!?]+$")
    private val LEADING_PREP_REGEX = Regex("""^\s*(?:on|about|for)\s+""", RegexOption.IGNORE_CASE)
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val ARXIV_ENTRY_REGEX = Regex("""<entry>(.*?)</entry>""", RegexOption.DOT_MATCHES_ALL)
    private val ARXIV_TITLE_REGEX = Regex("""<title>(.*?)</title>""", RegexOption.DOT_MATCHES_ALL)
    private val ARXIV_SUMMARY_REGEX = Regex("""<summary>(.*?)</summary>""", RegexOption.DOT_MATCHES_ALL)
    private val ARXIV_ID_REGEX = Regex("""<id>(.*?)</id>""", RegexOption.DOT_MATCHES_ALL)
    private val MD_LINK_REGEX = Regex("""\[([^\]]+)\]\([^)]+\)""")
    private val SYMBOL_REGEX = Regex("[*_`#~|<>\\[\\]{}]")

    /** Returns true when [raw] should be intercepted in Lane 1 by [ResearchSkill]. */
    fun matches(raw: String): Boolean = parseIntent(raw) != null

    /** Parses a voice or chat command into a [ResearchIntent], or null if not a research/notes/compare intent. */
    fun parseIntent(raw: String): ResearchIntent? {
        val clean = raw.trim().replace(TRAILING_PUNCT_REGEX, "").trim()
        if (clean.isEmpty()) return null

        READ_NOTES_REGEX.matchEntire(clean)?.let { m ->
            val topic = m.groupValues[1].trim()
            if (topic.isNotEmpty()) return ResearchIntent.ReadNotes(topic)
        }

        COMPARE_PAGE_NOTE_REGEX.matchEntire(clean)?.let { m ->
            val topic = m.groupValues[1].trim()
            if (topic.isNotEmpty()) return ResearchIntent.ComparePageWithNote(topic)
        }

        COMPARE_NOTE_NEW_REGEX.matchEntire(clean)?.let { m ->
            val topic = m.groupValues[1].trim()
            if (topic.isNotEmpty()) return ResearchIntent.CompareNoteWithNewInfo(topic)
        }

        COMPARE_NOTES_PAIR_REGEX.matchEntire(clean)?.let { m ->
            val a = m.groupValues[1].trim()
            val b = m.groupValues[2].trim()
            if (a.isNotEmpty() && b.isNotEmpty()) return ResearchIntent.CompareNotes(a, b)
        }

        COMPARE_GENERIC_REGEX.matchEntire(clean)?.let { m ->
            val a = m.groupValues[1].trim()
            val b = m.groupValues[2].trim()
            if (a.isNotEmpty() && b.isNotEmpty()) return ResearchIntent.CompareNotes(a, b)
        }

        if (clean.startsWith("compare ", ignoreCase = true)) {
            val rest = clean.removePrefix("compare").trim()
            if (rest.isNotEmpty()) return ResearchIntent.CompareNoteWithNewInfo(rest)
        }

        if (RESEARCH_TRIGGER_REGEX.containsMatchIn(clean)) {
            val urls = URL_REGEX.findAll(clean)
                .map { it.value.trimEnd('.', ',', ';', ')') }
                .filter { isTrustedUrl(it) }
                .distinct()
                .toList()
            val saveNote = SAVE_NOTE_TRIGGER_REGEX.containsMatchIn(clean)
            val withoutUrls = URL_REGEX.replace(clean, " ")
            val topic = STRIP_FILLER_REGEX.replace(withoutUrls, " ")
                .replace(LEADING_PREP_REGEX, "")
                .replace(WHITESPACE_REGEX, " ")
                .trim()
                .ifEmpty { clean }
            return ResearchIntent.Research(topic = topic, urls = urls, saveNote = saveNote)
        }

        return null
    }

    /** Trusted domain allowlist for headless research and Jina Reader fetching. */
    fun isTrustedUrl(url: String): Boolean {
        val host = url.toHttpUrlOrNull()?.host?.lowercase() ?: return false
        return isTrustedHost(host)
    }

    fun isTrustedHost(rawHost: String): Boolean {
        val host = rawHost.trim().lowercase().trimEnd('.')
        if (host.isEmpty()) return false
        if (host == "wikipedia.org" || host.endsWith(".wikipedia.org")) return true
        if (host == "reuters.com" || host.endsWith(".reuters.com")) return true
        if (host == "apnews.com" || host.endsWith(".apnews.com")) return true
        if (host == "arxiv.org" || host.endsWith(".arxiv.org")) return true
        if (host.endsWith(".gov") || host.contains(".gov.")) return true
        if (host.endsWith(".edu") || host.contains(".edu.")) return true
        if (host.startsWith("docs.") || host.startsWith("developer.") || host.startsWith("developers.")) return true
        return host in OFFICIAL_DOC_HOSTS || OFFICIAL_DOC_HOSTS.any { host.endsWith(".$it") }
    }

    private val OFFICIAL_DOC_HOSTS = setOf(
        "kotlinlang.org",
        "android.com",
        "python.org",
        "w3.org",
        "ietf.org",
        "rfc-editor.org",
        "who.int",
        "ieee.org",
        "acm.org",
        "nature.com",
        "science.org",
        "learn.microsoft.com",
    )

    suspend fun execute(
        rawCommand: String,
        notesStore: IgrisNotesStore,
        http: OkHttpClient,
        settings: SettingsStore,
        pageTextProvider: suspend () -> String = { "" },
    ): ResearchResult {
        val intent = parseIntent(rawCommand)
            ?: return ResearchResult("I couldn't understand that research request.")
        val llm = SettingsLlmCaller(http, settings)
        return executeIntent(intent, notesStore, http, llm, pageTextProvider)
    }

    internal suspend fun executeIntent(
        intent: ResearchIntent,
        notesStore: IgrisNotesStore,
        http: OkHttpClient,
        llm: LlmCaller,
        pageTextProvider: suspend () -> String = { "" },
        wikiBaseUrl: String = "https://en.wikipedia.org/api/rest_v1/page/summary/",
        arxivBaseUrl: String = "https://export.arxiv.org/api/query",
        jinaBaseUrl: String = "https://r.jina.ai/",
    ): ResearchResult {
        logI("Executing intent=${intent::class.simpleName}")
        return when (intent) {
            is ResearchIntent.ReadNotes -> {
                val matches = notesStore.searchNotes(intent.topic)
                if (matches.isEmpty()) {
                    ResearchResult(
                        spokenText = "I don't have any saved notes about ${intent.topic} yet.",
                        usedWeb = false,
                        usedLlm = false,
                    )
                } else {
                    val note = matches.first()
                    val badge = if (note.sourceUrls.size >= 2) {
                        "Verified across ${note.sourceUrls.size} trusted sources."
                    } else {
                        "Single source only."
                    }
                    ResearchResult(
                        spokenText = "From your note on ${note.topic}: ${note.summary} $badge",
                        savedNote = note,
                        sourceCount = note.sourceUrls.size,
                        usedWeb = false,
                        usedLlm = false,
                    )
                }
            }

            is ResearchIntent.CompareNotes -> {
                val noteA = notesStore.getLatestByTopic(intent.topicA)
                val noteB = notesStore.getLatestByTopic(intent.topicB)
                if (noteA == null || noteB == null) {
                    val missing = listOfNotNull(
                        intent.topicA.takeIf { noteA == null },
                        intent.topicB.takeIf { noteB == null },
                    ).joinToString(" and ")
                    return ResearchResult(
                        spokenText = "I couldn't find a saved note for $missing.",
                        usedWeb = false,
                        usedLlm = false,
                    )
                }
                val prompt = buildString {
                    appendLine("Compare these two saved notes strictly in English (en-US).")
                    appendLine("Note A (${noteA.topic}): ${noteA.summary}")
                    if (noteA.verifiedFacts.isNotEmpty()) appendLine("Facts A: ${noteA.verifiedFacts.joinToString("; ")}")
                    appendLine("Note B (${noteB.topic}): ${noteB.summary}")
                    if (noteB.verifiedFacts.isNotEmpty()) appendLine("Facts B: ${noteB.verifiedFacts.joinToString("; ")}")
                }
                val reply = callCompareLlm(llm, prompt)
                ResearchResult(spokenText = reply, usedWeb = false, usedLlm = true)
            }

            is ResearchIntent.ComparePageWithNote -> {
                val note = notesStore.getLatestByTopic(intent.topic)
                    ?: return ResearchResult(
                        spokenText = "I couldn't find a saved note on ${intent.topic} to compare.",
                        usedWeb = false,
                        usedLlm = false,
                    )
                val pageText = pageTextProvider().trim()
                if (pageText.isEmpty()) {
                    return ResearchResult(
                        spokenText = "I couldn't read any text from the current screen to compare.",
                        usedWeb = false,
                        usedLlm = false,
                    )
                }
                val prompt = buildString {
                    appendLine("Compare the current screen text with the saved note strictly in English (en-US).")
                    appendLine("Saved Note (${note.topic}): ${note.summary}")
                    if (note.verifiedFacts.isNotEmpty()) appendLine("Note Facts: ${note.verifiedFacts.joinToString("; ")}")
                    appendLine("Current Page Text:")
                    appendLine(pageText.take(2_000))
                }
                val reply = callCompareLlm(llm, prompt)
                ResearchResult(spokenText = reply, usedWeb = false, usedLlm = true)
            }

            is ResearchIntent.CompareNoteWithNewInfo -> {
                val note = notesStore.getLatestByTopic(intent.topic)
                    ?: return ResearchResult(
                        spokenText = "I couldn't find a saved note on ${intent.topic} to compare.",
                        usedWeb = false,
                        usedLlm = false,
                    )
                val snippets = fetchTrustedSources(
                    topic = intent.topic,
                    explicitUrls = emptyList(),
                    http = http,
                    wikiBaseUrl = wikiBaseUrl,
                    arxivBaseUrl = arxivBaseUrl,
                    jinaBaseUrl = jinaBaseUrl,
                )
                if (snippets.isEmpty()) {
                    return ResearchResult(
                        spokenText = "I couldn't fetch new trusted sources for ${intent.topic} right now.",
                        usedWeb = true,
                        usedLlm = false,
                    )
                }
                val prompt = buildString {
                    appendLine("Compare the saved note against the new trusted sources strictly in English (en-US).")
                    appendLine("Saved Note (${note.topic}): ${note.summary}")
                    appendLine("New Trusted Sources:")
                    snippets.forEachIndexed { idx, s ->
                        appendLine("[${idx + 1}] ${s.sourceName} (${s.url}): ${s.text}")
                    }
                }
                val reply = callCompareLlm(llm, prompt)
                ResearchResult(spokenText = reply, sourceCount = snippets.size, usedWeb = true, usedLlm = true)
            }

            is ResearchIntent.Research -> {
                val snippets = fetchTrustedSources(
                    topic = intent.topic,
                    explicitUrls = intent.urls,
                    http = http,
                    wikiBaseUrl = wikiBaseUrl,
                    arxivBaseUrl = arxivBaseUrl,
                    jinaBaseUrl = jinaBaseUrl,
                )
                if (snippets.isEmpty()) {
                    return ResearchResult(
                        spokenText = "I couldn't reach any trusted sources for ${intent.topic} right now. Single source only.",
                        sourceCount = 0,
                        usedWeb = true,
                        usedLlm = false,
                    )
                }
                val badge = if (snippets.size >= 2) {
                    "Verified across ${snippets.size} trusted sources"
                } else {
                    "Single source only"
                }
                val instructions = """
                    You are Igris, Sunny's sharp, warm, witty JARVIS-style companion.
                    Respond STRICTLY in English (en-US), plain spoken text only (no markdown, URLs, bullets, or symbols).
                    Address Sunny naturally (not robotically every line), use natural contractions (I'm, you're, here's), and write 2 to 3 short rhythmic sentences: give a clear insightful answer from facts confirmed by 2+ sources (flagging contradictions), plus one smart next-step suggestion (like offering to save a note or dig deeper).
                    End with: "$badge".
                """.trimIndent()
                val prompt = buildString {
                    com.phoneuse.agent.IgrisConversationMemory.formatForPrompt()?.let {
                        appendLine(it)
                        appendLine()
                    }
                    appendLine("Topic: ${intent.topic}")
                    snippets.forEachIndexed { idx, s ->
                        appendLine("[Source ${idx + 1}: ${s.sourceName}] (${s.url})")
                        appendLine(s.text)
                        appendLine()
                    }
                }
                val rawSummary = runCatching { llm.complete(instructions, prompt) }
                    .getOrElse { e ->
                        logW("LLM verification failed (${e.javaClass.simpleName}), using extractive fallback")
                        "${snippets.first().text.take(220).trimEnd()} $badge"
                    }
                val spoken = sanitizeForSpeech(rawSummary).let { text ->
                    if (text.contains("Verified across", ignoreCase = true) || text.contains("Single source only", ignoreCase = true)) {
                        text
                    } else {
                        "$text $badge"
                    }
                }

                var saved: IgrisNote? = null
                val finalSpoken = if (intent.saveNote) {
                    val now = System.currentTimeMillis()
                    val facts = snippets.map { "${it.sourceName}: ${it.text.take(180).trim()}" }
                    saved = notesStore.saveNote(
                        IgrisNote(
                            id = IgrisNotesStore.buildId(intent.topic, now),
                            title = intent.topic.replaceFirstChar { it.uppercaseChar() },
                            topic = intent.topic,
                            createdAtMs = now,
                            summary = spoken,
                            verifiedFacts = facts,
                            sourceUrls = snippets.map { it.url },
                        ),
                    )
                    "$spoken Saved to Igris Notes."
                } else {
                    spoken
                }
                com.phoneuse.agent.IgrisConversationMemory.record(intent.topic, finalSpoken)
                ResearchResult(
                    spokenText = finalSpoken,
                    savedNote = saved,
                    sourceCount = snippets.size,
                    usedWeb = true,
                    usedLlm = true,
                )
            }
        }
    }

    private suspend fun callCompareLlm(llm: LlmCaller, prompt: String): String {
        val instructions = """
            You are Igris, Sunny's sharp, warm, witty JARVIS-style companion.
            Respond STRICTLY in English (en-US), plain spoken text only (no markdown, URLs, or symbols).
            Address Sunny naturally, use contractions, and speak in 3 short conversational parts: Matches: ... Differences: ... Verdict: ... plus one quick next-step thought if helpful.
        """.trimIndent()
        val fullPrompt = buildString {
            com.phoneuse.agent.IgrisConversationMemory.formatForPrompt()?.let {
                appendLine(it)
                appendLine()
            }
            append(prompt)
        }
        val raw = runCatching { llm.complete(instructions, fullPrompt) }
            .getOrElse { "I couldn't finish comparing those right now, Sunny." }
        return sanitizeForSpeech(raw).also {
            com.phoneuse.agent.IgrisConversationMemory.record("compare", it)
        }
    }

    internal suspend fun fetchTrustedSources(
        topic: String,
        explicitUrls: List<String>,
        http: OkHttpClient,
        wikiBaseUrl: String = "https://en.wikipedia.org/api/rest_v1/page/summary/",
        arxivBaseUrl: String = "https://export.arxiv.org/api/query",
        jinaBaseUrl: String = "https://r.jina.ai/",
    ): List<SourceSnippet> = coroutineScope {
        val jobs = mutableListOf(
            async(Dispatchers.IO) {
                withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                    fetchWikipedia(http, topic, wikiBaseUrl)
                }
            },
            async(Dispatchers.IO) {
                withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                    fetchArxiv(http, topic, arxivBaseUrl)
                }
            },
        )
        for (url in explicitUrls.filter(::isTrustedUrl).take(3)) {
            jobs += async(Dispatchers.IO) {
                withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                    fetchJinaReader(http, url, jinaBaseUrl)
                }
            }
        }
        jobs.awaitAll().filterNotNull()
    }

    private fun fetchWikipedia(http: OkHttpClient, topic: String, wikiBaseUrl: String): SourceSnippet? {
        val encoded = URLEncoder.encode(topic.trim().replace(" ", "_"), StandardCharsets.UTF_8.name())
            .replace("+", "_")
        val url = wikiBaseUrl.trimEnd('/') + "/" + encoded
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "IgrisResearch/1.0 (Android)")
            .header("Accept", "application/json")
            .build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string() ?: return@use null
                val obj = json.parseToJsonElement(body).jsonObject
                val extract = (obj["extract"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (extract.isEmpty()) return@use null
                val pageUrl = ((obj["content_urls"] as? JsonObject)
                    ?.get("desktop") as? JsonObject)
                    ?.get("page")
                    ?.let { (it as? JsonPrimitive)?.contentOrNull }
                    ?: "https://en.wikipedia.org/wiki/$encoded"
                SourceSnippet("Wikipedia", pageUrl, extract.take(MAX_SNIPPET_CHARS))
            }
        }.getOrNull()
    }

    private fun fetchArxiv(http: OkHttpClient, topic: String, arxivBaseUrl: String): SourceSnippet? {
        val encoded = URLEncoder.encode(topic.trim(), StandardCharsets.UTF_8.name())
        val url = "$arxivBaseUrl?search_query=all:$encoded&max_results=2"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "IgrisResearch/1.0 (Android)")
            .build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val xml = resp.body?.string() ?: return@use null
                val entries = ARXIV_ENTRY_REGEX.findAll(xml).take(2).toList()
                if (entries.isEmpty()) return@use null
                var firstUrl = "https://arxiv.org"
                val combined = entries.mapIndexed { idx, match ->
                    val block = match.groupValues[1]
                    if (idx == 0) {
                        ARXIV_ID_REGEX.find(block)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { firstUrl = it }
                    }
                    val t = ARXIV_TITLE_REGEX.find(block)?.groupValues?.get(1)?.replace(WHITESPACE_REGEX, " ")?.trim().orEmpty()
                    val s = ARXIV_SUMMARY_REGEX.find(block)?.groupValues?.get(1)?.replace(WHITESPACE_REGEX, " ")?.trim().orEmpty()
                    "$t: $s"
                }.joinToString(" | ").take(MAX_SNIPPET_CHARS)
                if (combined.isBlank()) null else SourceSnippet("arXiv", firstUrl, combined)
            }
        }.getOrNull()
    }

    private fun fetchJinaReader(http: OkHttpClient, targetUrl: String, jinaBaseUrl: String): SourceSnippet? {
        if (!isTrustedUrl(targetUrl)) return null
        val jinaUrl = jinaBaseUrl.trimEnd('/') + "/" + targetUrl
        val req = Request.Builder()
            .url(jinaUrl)
            .header("Accept", "text/plain")
            .header("User-Agent", "IgrisResearch/1.0 (Android)")
            .build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val text = resp.body?.string()?.replace(WHITESPACE_REGEX, " ")?.trim().orEmpty()
                if (text.isEmpty()) return@use null
                val host = targetUrl.toHttpUrlOrNull()?.host ?: "Trusted Source"
                SourceSnippet(host, targetUrl, text.take(MAX_SNIPPET_CHARS))
            }
        }.getOrNull()
    }

    private class SettingsLlmCaller(
        private val http: OkHttpClient,
        private val settings: SettingsStore,
    ) : LlmCaller {
        override suspend fun complete(instructions: String, prompt: String): String = withContext(Dispatchers.IO) {
            val geminiKeys = settings.geminiKeys()
            if (geminiKeys.isNotEmpty()) {
                val endpoint = ModelProviders.endpoint(AuthMode.GEMINI)!!
                val client = ChatCompletionsClient(
                    endpoint = endpoint,
                    rawApiKey = geminiKeys.first(),
                    options = ModelOptions(
                        model = GEMINI_MODEL,
                        effort = "none",
                        maxOutputTokens = MAX_OUTPUT_TOKENS,
                        fast = false,
                        webSearch = false,
                    ),
                    http = http,
                    backupApiKeys = geminiKeys.drop(1),
                )
                try {
                    val turn = client.next(instructions, listOf(InputItem.UserText(prompt)), emptyList()) {}
                    return@withContext turn.text.orEmpty().trim()
                } catch (e: ModelException) {
                    if (!e.isRateLimitOrQuota) throw e
                    logW("Gemini hit 429/quota, checking OpenRouter :free fallback")
                }
            }

            // Fallback once to OpenRouter :free if configured.
            val (compatBase, compatKey) = settings.compatibleCredentials()
            if (compatBase.contains("openrouter.ai", ignoreCase = true) && compatKey.isNotBlank()) {
                val configuredModel = settings.model.first().trim()
                val freeModel = if (configuredModel.endsWith(":free")) configuredModel else OPENROUTER_FREE_MODEL
                val openRouterClient = ChatCompletionsClient(
                    endpoint = ChatCompletionsClient.Endpoint(OPENROUTER_BASE_URL, "Check your OpenRouter API key"),
                    rawApiKey = compatKey,
                    options = ModelOptions(
                        model = freeModel,
                        effort = "none",
                        maxOutputTokens = MAX_OUTPUT_TOKENS,
                        fast = false,
                        webSearch = false,
                    ),
                    http = http,
                )
                val turn = openRouterClient.next(instructions, listOf(InputItem.UserText(prompt)), emptyList()) {}
                return@withContext turn.text.orEmpty().trim()
            }

            throw IllegalStateException("No available Gemini or OpenRouter API key for ResearchSkill")
        }
    }

    internal fun sanitizeForSpeech(raw: String): String = raw
        .replace(MD_LINK_REGEX, "$1")
        .replace(URL_REGEX, "")
        .replace(SYMBOL_REGEX, " ")
        .replace(WHITESPACE_REGEX, " ")
        .trim()

    private fun logI(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun logW(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }
}
