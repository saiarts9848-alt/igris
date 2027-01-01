package com.phoneuse.research

import com.phoneuse.agent.LocalCommandRouter
import com.phoneuse.notes.IgrisNote
import com.phoneuse.notes.IgrisNotesStore
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResearchSkillTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun localCommandRouterInterceptsAllResearchAndCompareIntentsInLane1() {
        val intents = listOf(
            "research quantum computing",
            "verify climate change facts",
            "check facts on mRNA vaccines",
            "trusted sources on fusion energy",
            "research Mars rover and make notes",
            "save note on lithium batteries",
            "what do my notes say about quantum computing",
            "compare my note on quantum computing with new info",
            "compare this page with my note on batteries",
            "compare my notes on solar and wind",
        )
        for (cmd in intents) {
            val route = LocalCommandRouter.tryRoute(cmd, emptyList())
            assertNotNull("Expected Lane 1 route for: $cmd", route)
            assertTrue(
                "Expected LocalAction.Research for: $cmd",
                route!!.action is LocalCommandRouter.LocalAction.Research,
            )
            assertTrue(route.stayInApp)
        }
    }

    @Test
    fun parseIntentDistinguishesReadCompareAndResearchModes() {
        val read = ResearchSkill.parseIntent("what do my notes say about CRISPR?")
        assertTrue(read is ResearchSkill.ResearchIntent.ReadNotes)
        assertEquals("CRISPR", (read as ResearchSkill.ResearchIntent.ReadNotes).topic)

        val cmpNotes = ResearchSkill.parseIntent("compare my notes on solar and wind")
        assertTrue(cmpNotes is ResearchSkill.ResearchIntent.CompareNotes)
        assertEquals("solar", (cmpNotes as ResearchSkill.ResearchIntent.CompareNotes).topicA)
        assertEquals("wind", cmpNotes.topicB)

        val cmpPage = ResearchSkill.parseIntent("compare this page with my note on batteries")
        assertTrue(cmpPage is ResearchSkill.ResearchIntent.ComparePageWithNote)
        assertEquals("batteries", (cmpPage as ResearchSkill.ResearchIntent.ComparePageWithNote).topic)

        val cmpNew = ResearchSkill.parseIntent("compare my note on Mars with new info")
        assertTrue(cmpNew is ResearchSkill.ResearchIntent.CompareNoteWithNewInfo)
        assertEquals("Mars", (cmpNew as ResearchSkill.ResearchIntent.CompareNoteWithNewInfo).topic)

        val res = ResearchSkill.parseIntent("research fusion energy https://en.wikipedia.org/wiki/Fusion_power and make notes")
        assertTrue(res is ResearchSkill.ResearchIntent.Research)
        res as ResearchSkill.ResearchIntent.Research
        assertTrue(res.saveNote)
        assertEquals(listOf("https://en.wikipedia.org/wiki/Fusion_power"), res.urls)
        assertTrue(res.topic.contains("fusion energy", ignoreCase = true))
    }

    @Test
    fun trustedDomainAllowlistAllowsTrustedAndRejectsUntrusted() {
        assertTrue(ResearchSkill.isTrustedUrl("https://en.wikipedia.org/wiki/Kotlin"))
        assertTrue(ResearchSkill.isTrustedUrl("https://www.nasa.gov/mission"))
        assertTrue(ResearchSkill.isTrustedUrl("https://cs.stanford.edu/people"))
        assertTrue(ResearchSkill.isTrustedUrl("https://www.reuters.com/world/"))
        assertTrue(ResearchSkill.isTrustedUrl("https://apnews.com/hub/science"))
        assertTrue(ResearchSkill.isTrustedUrl("https://arxiv.org/abs/2401.00001"))
        assertTrue(ResearchSkill.isTrustedUrl("https://developer.android.com/guide"))

        assertFalse(ResearchSkill.isTrustedUrl("https://random-clickbait-blog.xyz/post"))
        assertFalse(ResearchSkill.isTrustedUrl("not a url"))
    }

    @Test
    fun localNoteLookupAndNoteComparisonUseZeroWebAndZeroOrOneLlm() = runTest {
        val store = IgrisNotesStore(tempFolder.newFolder("notes"))
        store.saveNote(
            IgrisNote(
                id = "solar_1",
                title = "Solar",
                topic = "solar",
                createdAtMs = 100L,
                summary = "Solar PV converts sunlight directly to electricity.",
                sourceUrls = listOf("https://en.wikipedia.org/wiki/Solar_power", "https://www.nrel.gov/solar"),
            ),
        )
        store.saveNote(
            IgrisNote(
                id = "wind_1",
                title = "Wind",
                topic = "wind",
                createdAtMs = 200L,
                summary = "Wind turbines convert kinetic air flow into electricity.",
                sourceUrls = listOf("https://en.wikipedia.org/wiki/Wind_power"),
            ),
        )

        var llmCalls = 0
        val fakeLlm = object : ResearchSkill.LlmCaller {
            override suspend fun complete(instructions: String, prompt: String): String {
                llmCalls++
                return "Matches: Both are renewable. Differences: Sunlight vs wind. Verdict: Complementary."
            }
        }
        val http = OkHttpClient()

        // Read notes: 0 web, 0 LLM
        val readRes = ResearchSkill.executeIntent(
            ResearchSkill.ResearchIntent.ReadNotes("solar"),
            store,
            http,
            fakeLlm,
        )
        assertFalse(readRes.usedWeb)
        assertFalse(readRes.usedLlm)
        assertEquals(0, llmCalls)
        assertTrue(readRes.spokenText.contains("Verified across 2 trusted sources"))

        // Compare two notes locally: 0 web, 1 LLM
        val cmpRes = ResearchSkill.executeIntent(
            ResearchSkill.ResearchIntent.CompareNotes("solar", "wind"),
            store,
            http,
            fakeLlm,
        )
        assertFalse(cmpRes.usedWeb)
        assertTrue(cmpRes.usedLlm)
        assertEquals(1, llmCalls)
        assertTrue(cmpRes.spokenText.contains("Matches:"))
        assertTrue(cmpRes.spokenText.contains("Verdict:"))

        // Compare current page with note: 0 web, 1 LLM
        val pageRes = ResearchSkill.executeIntent(
            ResearchSkill.ResearchIntent.ComparePageWithNote("solar"),
            store,
            http,
            fakeLlm,
            pageTextProvider = { "Solar panels convert photons into DC power." },
        )
        assertFalse(pageRes.usedWeb)
        assertTrue(pageRes.usedLlm)
        assertEquals(2, llmCalls)
    }

    @Test
    fun headlessResearchFetchesParallelSourcesAndSavesNote() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            // Wikipedia + arXiv responses
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"title":"Crispr","extract":"CRISPR is a family of DNA sequences.","content_urls":{"desktop":{"page":"https://en.wikipedia.org/wiki/CRISPR"}}}""",
                ),
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """<feed><entry><id>https://arxiv.org/abs/2401.12345</id><title>CRISPR Review</title><summary>Gene editing advances.</summary></entry></feed>""",
                ),
            )

            val store = IgrisNotesStore(tempFolder.newFolder("notes_web"))
            val fakeLlm = object : ResearchSkill.LlmCaller {
                override suspend fun complete(instructions: String, prompt: String): String {
                    return "CRISPR is a DNA sequence family used for gene editing. Verified across 2 trusted sources"
                }
            }
            val result = ResearchSkill.executeIntent(
                intent = ResearchSkill.ResearchIntent.Research("CRISPR", saveNote = true),
                notesStore = store,
                http = OkHttpClient(),
                llm = fakeLlm,
                wikiBaseUrl = server.url("/wiki/").toString(),
                arxivBaseUrl = server.url("/arxiv").toString(),
            )
            assertTrue(result.usedWeb)
            assertTrue(result.usedLlm)
            assertEquals(2, result.sourceCount)
            assertNotNull(result.savedNote)
            assertTrue(result.spokenText.contains("Saved to Igris Notes."))
            assertEquals(1, store.listNotes().size)
        } finally {
            server.shutdown()
        }
    }
}
