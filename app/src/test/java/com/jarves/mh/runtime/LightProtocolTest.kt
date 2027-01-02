package com.jarves.mh.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LightProtocolTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun kiloCatalogKeepsOnlyFreeToolCapableModels() {
        val body = """
            {"data":[
              {"id":"kilo-auto/free","name":"Auto Free","isFree":true,"supported_parameters":["tools","temperature"]},
              {"id":"paid/model","name":"Paid","isFree":false,"supported_parameters":["tools"]},
              {"id":"free/no-tools","name":"No Tools","isFree":true,"supported_parameters":["temperature"]},
              {"id":"free/tools","name":"Free Tools","isFree":true,"supported_parameters":["tools"]},
              {"id":"free/missing","name":"Missing","isFree":true}
            ]}
        """.trimIndent()
        val models = LightProtocol.parseKiloCatalog(body)
        assertEquals(listOf("kilo-auto/free", "free/tools"), models.map { it.id })
    }

    @Test
    fun kiloCatalogToleratesGarbage() {
        assertTrue(LightProtocol.parseKiloCatalog("not json").isEmpty())
        assertTrue(LightProtocol.parseKiloCatalog("{}").isEmpty())
    }

    @Test
    fun pathTraversalOutsideWorkspaceIsBlocked() {
        val root = File(temporary.root, "workspace").apply { mkdirs() }
        File(root, "src").mkdirs()
        assertNotNull(LightProtocol.resolveWorkspacePath(root, "src/Main.kt"))
        assertNotNull(LightProtocol.resolveWorkspacePath(root, "."))
        assertNull(LightProtocol.resolveWorkspacePath(root, "../secret.txt"))
        assertNull(LightProtocol.resolveWorkspacePath(root, "src/../../secret.txt"))
        assertNull(LightProtocol.resolveWorkspacePath(root, "/etc/passwd"))
        assertNull(LightProtocol.resolveWorkspacePath(root, "~/secret.txt"))
    }

    @Test
    fun symlinkEscapingWorkspaceIsBlocked() {
        val root = File(temporary.root, "workspace").apply { mkdirs() }
        val outside = File(temporary.root, "outside.txt").apply { writeText("secret") }
        val link = File(root, "link.txt")
        runCatching {
            java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())
        }.getOrElse { return }
        assertNull(LightProtocol.resolveWorkspacePath(root, "link.txt"))
    }

    @Test
    fun heavyTaskDetectionCoversShellBuildGitInstallTestServerRefactor() {
        assertTrue(LightProtocol.isHeavyTask("tolong build apk-nya"))
        assertTrue(LightProtocol.isHeavyTask("jalankan perintah git status"))
        assertTrue(LightProtocol.isHeavyTask("install paket ini lalu jalankan tes"))
        assertTrue(LightProtocol.isHeavyTask("nyalakan server lokal"))
        assertTrue(LightProtocol.isHeavyTask("refactor semua file di proyek ini"))
        assertTrue(LightProtocol.isHeavyTask("commit dan push perubahan ini"))
        assertFalse(LightProtocol.isHeavyTask("buatkan file catatan.txt isi halo"))
        assertFalse(LightProtocol.isHeavyTask("jelaskan isi file README"))
        assertFalse(LightProtocol.isHeavyTask("ingat warna favorit saya biru"))
    }

    @Test
    fun irreversibleDetection() {
        assertTrue(LightProtocol.isIrreversible("hapus file lama lalu push"))
        assertTrue(LightProtocol.isIrreversible("deploy ke production"))
        assertFalse(LightProtocol.isIrreversible("build dan jalankan tes"))
    }

    @Test
    fun streamLineParsesDeltaToolCallsUsageAndDone() {
        val delta = LightProtocol.parseStreamLine(
            """data: {"choices":[{"delta":{"content":"Halo"}}]}""",
        )
        assertEquals(LightProtocol.StreamEvent.Delta("Halo"), delta)

        val tool = LightProtocol.parseStreamLine(
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1",""" +
                """"function":{"name":"tulis_file","arguments":"{\"path\":"}}]}}]}""",
        )
        assertTrue(tool is LightProtocol.StreamEvent.ToolCalls)

        val usage = LightProtocol.parseStreamLine(
            """data: {"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":50,""" +
                """"prompt_tokens_details":{"cached_tokens":25}}}""",
        )
        assertTrue(usage is LightProtocol.StreamEvent.UsageChunk)
        val parsed = (usage as LightProtocol.StreamEvent.UsageChunk).usage
        assertEquals(100, parsed.promptTokens)
        assertEquals(50, parsed.completionTokens)
        assertEquals(25, parsed.cachedTokens)

        assertEquals(
            LightProtocol.StreamEvent.Done,
            LightProtocol.parseStreamLine("data: [DONE]"),
        )
        assertEquals(
            LightProtocol.StreamEvent.Ignore,
            LightProtocol.parseStreamLine(": keep-alive"),
        )
    }

    @Test
    fun toolCallFragmentsAccumulateInOrder() {
        val accumulator = LightProtocol.ToolCallAccumulator()
        accumulator.add(
            listOf(
                LightProtocol.ToolCallChunk(0, "call_1", "tulis_file", "{\"path\":\"a.txt\","),
                LightProtocol.ToolCallChunk(1, "call_2", "baca_file", "{\"path\":"),
            ),
        )
        accumulator.add(
            listOf(
                LightProtocol.ToolCallChunk(0, null, null, "\"isi\":\"halo\"}"),
                LightProtocol.ToolCallChunk(1, null, null, "\"b.txt\"}"),
            ),
        )
        val calls = accumulator.calls()
        assertEquals(2, calls.size)
        assertEquals("tulis_file", calls[0].name)
        assertEquals("{\"path\":\"a.txt\",\"isi\":\"halo\"}", calls[0].argumentsJson)
        assertEquals("baca_file", calls[1].name)
    }

    @Test
    fun fetchHostGuardBlocksPrivateAndLocal() {
        assertTrue(LightProtocol.isBlockedFetchHost("localhost"))
        assertTrue(LightProtocol.isBlockedFetchHost("127.0.0.1"))
        assertTrue(LightProtocol.isBlockedFetchHost("192.168.1.1"))
        assertTrue(LightProtocol.isBlockedFetchHost("10.0.0.5"))
        assertTrue(LightProtocol.isBlockedFetchHost("router.local"))
        assertFalse(LightProtocol.isBlockedFetchHost("example.com"))
        assertFalse(LightProtocol.isBlockedFetchHost("8.8.8.8"))
    }

    @Test
    fun diffPreviewShowsAddedAndRemovedLines() {
        val diff = LightProtocol.diffPreview("a.txt", "satu\ndua\ntiga", "satu\nDUA\ntiga")
        assertTrue(diff.contains("- dua"))
        assertTrue(diff.contains("+ DUA"))
        val created = LightProtocol.diffPreview("baru.txt", null, "halo")
        assertTrue(created.contains("+ halo"))
    }
}
