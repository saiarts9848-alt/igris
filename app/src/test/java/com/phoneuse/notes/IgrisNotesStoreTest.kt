package com.phoneuse.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IgrisNotesStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun saveListSearchLatestAndDeletePersistBothJsonAndMarkdown() {
        val dir = tempFolder.newFolder("igris_notes")
        val store = IgrisNotesStore(dir)

        val n1 = store.saveNote(
            IgrisNote(
                id = "quantum_1",
                title = "Quantum Computing",
                topic = "quantum computing",
                createdAtMs = 1_000L,
                summary = "Qubits use superposition and entanglement.",
                verifiedFacts = listOf("Wikipedia: Qubits encode 0 and 1 simultaneously."),
                sourceUrls = listOf("https://en.wikipedia.org/wiki/Quantum_computing"),
            ),
        )
        val n2 = store.saveNote(
            IgrisNote(
                id = "quantum_2",
                title = "Quantum Computing Update",
                topic = "quantum computing",
                createdAtMs = 2_000L,
                summary = "Error correction improves logical qubit stability.",
                verifiedFacts = listOf("arXiv: Surface codes reduce logical error rates."),
                sourceUrls = listOf("https://arxiv.org/abs/2401.00001"),
            ),
        )
        val n3 = store.saveNote(
            IgrisNote(
                id = "battery_1",
                title = "Solid State Batteries",
                topic = "solid state batteries",
                createdAtMs = 1_500L,
                summary = "Solid electrolytes improve energy density and safety.",
            ),
        )

        // Both .json and .md files exist
        assertTrue(File(dir, "${n1.id}.json").isFile)
        assertTrue(File(dir, "${n1.id}.md").isFile)
        assertTrue(File(dir, "${n1.id}.md").readText().contains("## Verified Facts"))

        // listNotes returns newest first
        val listed = store.listNotes()
        assertEquals(listOf(n2.id, n3.id, n1.id), listed.map { it.id })

        // getLatestByTopic returns newest matching note
        val latestQuantum = store.getLatestByTopic("Quantum Computing")
        assertNotNull(latestQuantum)
        assertEquals(n2.id, latestQuantum!!.id)

        // searchNotes ranks relevant notes
        val batteryHits = store.searchNotes("electrolytes")
        assertEquals(listOf(n3.id), batteryHits.map { it.id })

        // deleteNote removes both .json and .md
        assertTrue(store.deleteNote(n1.id))
        assertFalse(File(dir, "${n1.id}.json").exists())
        assertFalse(File(dir, "${n1.id}.md").exists())
        assertFalse(store.deleteNote("does_not_exist"))
        assertNull(store.getLatestByTopic("nonexistent_topic_xyz"))
    }
}
