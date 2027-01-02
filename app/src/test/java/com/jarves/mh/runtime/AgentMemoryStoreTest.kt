package com.jarves.mh.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentMemoryStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun store() = AgentMemoryStore(File(temporary.root, "agent-memory/memories.json"))

    @Test
    fun savesGlobalAndProjectEntriesAndPersistsThem() {
        val store = store()
        store.add(MemoryScope.GLOBAL, null, "User prefers short answers.", "agent")
        store.add(MemoryScope.PROJECT, "project-a", "Use the soft color palette.", "agent")
        store.add(MemoryScope.PROJECT, "project-b", "Other project decision.", "agent")

        val reopened = store()
        assertEquals(3, reopened.list().size)
        // A project sees global entries plus its own, never another project's.
        val visible = reopened.visible("project-a").map { it.text }
        assertTrue("User prefers short answers." in visible)
        assertTrue("Use the soft color palette." in visible)
        assertFalse("Other project decision." in visible)
    }

    @Test
    fun savingTheSameFactTwiceDoesNotDuplicateIt() {
        val store = store()
        val first = store.add(MemoryScope.GLOBAL, null, "User likes dark themes.", "agent")
        val second = store.add(MemoryScope.GLOBAL, null, "user likes dark themes.", "agent")
        assertEquals(first.id, second.id)
        assertEquals(1, store.list().size)
    }

    @Test
    fun updatesAndDeletesEntries() {
        val store = store()
        val entry = store.add(MemoryScope.PROJECT, "project-a", "Old decision.", "user")
        val updated = store.update(entry.id, "New decision.")
        assertEquals("New decision.", updated.text)
        assertTrue(store.delete(entry.id))
        assertFalse(store.delete(entry.id))
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun searchRanksKeywordMatchesAndFallsBackToRecent() {
        val store = store()
        store.add(MemoryScope.GLOBAL, null, "User prefers answers in Indonesian.", "agent")
        store.add(MemoryScope.PROJECT, "project-a", "The palette is soft pink and cyan.", "agent")
        store.add(MemoryScope.PROJECT, "project-a", "Indonesian labels in the settings screen.", "agent")

        val results = store.search("indonesian answers", "project-a")
        assertEquals("User prefers answers in Indonesian.", results.first().text)
        assertEquals(2, results.size)
        assertEquals(3, store.search("", "project-a").size)
        assertTrue(store.search("nonexistenttopic", "project-a").isEmpty())
    }

    @Test
    fun summaryPutsGlobalFirstAndRespectsTheCharacterBudget() {
        val entries = listOf(
            MemoryEntry("1", MemoryScope.PROJECT, "project-a", "Project fact.", 1, 100, "agent"),
            MemoryEntry("2", MemoryScope.GLOBAL, "", "Global fact.", 1, 50, "agent"),
        )
        val summary = summarizeMemories(entries, maxChars = 2_000)
        assertTrue(summary.indexOf("Global fact.") < summary.indexOf("Project fact."))
        assertTrue(summarizeMemories(entries, maxChars = 20).length <= 20)
        assertEquals("", summarizeMemories(emptyList()))
    }

    @Test
    fun credentialsAreRefused() {
        val store = store()
        val refused = listOf(
            "The API key is sk-1234567890abcdefghijklmnop",
            "password: hunter2secret",
            "api_key = abcdef123456",
            "Authorization Bearer abcdefghijklmnopqrstuvwxyz0123456789",
            "Token ghp_1234567890abcdefghijklmnopqrstuv",
            "-----BEGIN PRIVATE KEY-----",
            "a".repeat(48),
        )
        for (text in refused) {
            assertTrue(text, looksLikeCredential(text))
            assertThrows(IllegalArgumentException::class.java) {
                store.add(MemoryScope.GLOBAL, null, text, "agent")
            }
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun ordinaryFactsAndUrlsAreAccepted() {
        val accepted = listOf(
            "User prefers short, direct answers in Indonesian.",
            "Docs live at https://example.com/some/very/long/documentation/path/page",
            "The release was published on 2027-01-01 with version 1.0.30.",
            "Never ask for the user's password in chat.",
        )
        for (text in accepted) {
            assertFalse(text, looksLikeCredential(text))
            assertEquals(text, validateMemoryText(text))
        }
    }

    @Test
    fun emptyAndOversizedTextAreRefused() {
        assertThrows(IllegalArgumentException::class.java) { validateMemoryText("   ") }
        assertThrows(IllegalArgumentException::class.java) {
            validateMemoryText("x".repeat(AgentMemoryStore.MAX_TEXT_CHARS + 1))
        }
    }

    @Test
    fun explicitRememberRequestsAreCaptured() {
        // The exact phrasing from the phone test that the model acknowledged
        // without calling memory_save.
        val captured = parseExplicitMemoryRequest(
            "inget bro selalu jawab singkat langsung pada intinya",
        )
        assertEquals(
            ExplicitMemoryRequest(
                "Selalu jawab singkat langsung pada intinya", MemoryScope.GLOBAL,
            ),
            captured,
        )
        assertEquals(
            MemoryScope.PROJECT,
            parseExplicitMemoryRequest("catat: build memakai palet warna lembut")?.scope,
        )
        assertEquals(
            "Deploy memakai branch main",
            parseExplicitMemoryRequest("simpan ini: deploy memakai branch main")?.text,
        )
        assertEquals(
            MemoryScope.GLOBAL,
            parseExplicitMemoryRequest("remember that I prefer short answers")?.scope,
        )
    }

    @Test
    fun nonExplicitMessagesAreNotCaptured() {
        assertEquals(null, parseExplicitMemoryRequest("kamu ingat proyek kemarin?"))
        assertEquals(null, parseExplicitMemoryRequest("ingat nggak warna favorit gua?"))
        assertEquals(null, parseExplicitMemoryRequest("tolong perbaiki bug login ini"))
        assertEquals(null, parseExplicitMemoryRequest("ingat ya"))
        assertEquals(
            null,
            parseExplicitMemoryRequest("catat api_key = abcdef123456"),
        )
    }

    @Test
    fun encodeDecodeRoundTrips() {
        val entries = listOf(
            MemoryEntry("id-1", MemoryScope.GLOBAL, "", "Global fact.", 10, 20, "user"),
            MemoryEntry("id-2", MemoryScope.PROJECT, "project-a", "Project fact.", 30, 40, "agent"),
        )
        assertEquals(entries, decodeMemories(encodeMemories(entries)))
    }
}
