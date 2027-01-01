package com.jarves.mh.runtime

import com.jarves.mh.model.AgentKind
import com.jarves.mh.model.ChatMessage
import com.jarves.mh.model.SELECTABLE_AGENT_KINDS
import com.jarves.mh.model.providersForAgent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesProtocolTest {

    @Test
    fun `normalizes bare host to https`() {
        assertEquals(
            "https://example.com",
            HermesProtocol.normalizeBaseUrl("example.com"),
        )
        assertEquals(
            "https://example.com",
            HermesProtocol.normalizeBaseUrl("  https://example.com/  "),
        )
    }

    @Test
    fun `strips openai suffixes so pasted endpoints still work`() {
        assertEquals(
            "https://example.com",
            HermesProtocol.normalizeBaseUrl("https://example.com/v1"),
        )
        assertEquals(
            "https://example.com",
            HermesProtocol.normalizeBaseUrl("https://example.com/v1/models"),
        )
        assertEquals(
            "https://example.com",
            HermesProtocol.normalizeBaseUrl("https://example.com/v1/chat/completions"),
        )
        assertEquals(
            "https://example.com",
            HermesProtocol.normalizeBaseUrl("https://example.com/health"),
        )
        assertEquals(
            "https://example.com/hermes",
            HermesProtocol.normalizeBaseUrl("https://example.com/hermes/v1"),
        )
    }

    @Test
    fun `local hosts may use plain http, public hosts may not`() {
        assertEquals(
            "http://192.168.1.10:8642",
            HermesProtocol.normalizeBaseUrl("192.168.1.10:8642"),
        )
        assertEquals(
            "http://localhost:8642",
            HermesProtocol.normalizeBaseUrl("http://localhost:8642"),
        )
        assertNull(HermesProtocol.normalizeBaseUrl("http://example.com"))
    }

    @Test
    fun `rejects blank and malformed urls`() {
        assertNull(HermesProtocol.normalizeBaseUrl(""))
        assertNull(HermesProtocol.normalizeBaseUrl("   "))
        assertNull(HermesProtocol.normalizeBaseUrl("https://exa mple.com"))
        assertNull(HermesProtocol.normalizeBaseUrl("ftp://example.com"))
        assertNull(HermesProtocol.normalizeBaseUrl("https://user:pass@example.com"))
    }

    @Test
    fun `vault id is stable per url and leaks nothing`() {
        val id = HermesProtocol.vaultIdFor("https://example.com")
        assertEquals(id, HermesProtocol.vaultIdFor("https://example.com/v1"))
        assertNotEquals(id, HermesProtocol.vaultIdFor("https://other.example.com"))
        assertFalse(id.contains("example.com"))
        assertTrue(id.startsWith("hermes@"))
    }

    @Test
    fun `parses health payload`() {
        val body = """{"status":"ok","platform":"hermes-agent","version":"1.1.0"}"""
        assertTrue(HermesProtocol.isHealthy(body))
        assertEquals("1.1.0", HermesProtocol.parseHealthVersion(body))
        assertFalse(HermesProtocol.isHealthy("not json"))
        assertEquals("", HermesProtocol.parseHealthVersion("{}"))
    }

    @Test
    fun `parses model list in server order without duplicates`() {
        val body = """{"data":[{"id":"hermes-agent"},{"id":"other-model"},{"id":"hermes-agent"}]}"""
        assertEquals(listOf("hermes-agent", "other-model"), HermesProtocol.parseModels(body))
        assertEquals(emptyList<String>(), HermesProtocol.parseModels("{}"))
        assertEquals(emptyList<String>(), HermesProtocol.parseModels("junk"))
    }

    @Test
    fun `parses sse delta lines`() {
        val event = HermesProtocol.parseSseLine(
            """data: {"choices":[{"delta":{"content":"halo"}}]}""",
        )
        assertEquals(HermesProtocol.SseEvent.Delta("halo"), event)
        assertEquals(
            HermesProtocol.SseEvent.Done,
            HermesProtocol.parseSseLine("data: [DONE]"),
        )
        assertEquals(
            HermesProtocol.SseEvent.Ignore,
            HermesProtocol.parseSseLine(": keep-alive"),
        )
        assertEquals(
            HermesProtocol.SseEvent.Ignore,
            HermesProtocol.parseSseLine("""data: {"choices":[{"delta":{}}]}"""),
        )
    }

    @Test
    fun `parses sse error lines`() {
        val event = HermesProtocol.parseSseLine(
            """data: {"error":{"message":"key salah"}}""",
        )
        assertEquals(HermesProtocol.SseEvent.Error("key salah"), event)
    }

    @Test
    fun `builds streaming chat request without duplicating the prompt`() {
        val history = listOf(
            ChatMessage(fromUser = true, text = "pertanyaan lama"),
            ChatMessage(fromUser = false, text = "jawaban lama"),
            ChatMessage(fromUser = true, text = "prompt baru"),
        )
        val json = JSONObject(
            HermesProtocol.buildChatRequestJson("", history, "prompt baru"),
        )
        assertEquals(DEFAULT_HERMES_MODEL, json.getString("model"))
        assertTrue(json.getBoolean("stream"))
        val messages = json.getJSONArray("messages")
        assertEquals(3, messages.length())
        assertEquals("user", messages.getJSONObject(0).getString("role"))
        assertEquals("assistant", messages.getJSONObject(1).getString("role"))
        assertEquals("prompt baru", messages.getJSONObject(2).getString("content"))
    }

    @Test
    fun `hermes is the fifth selectable agent with no provider list`() {
        assertEquals(AgentKind.HERMES, SELECTABLE_AGENT_KINDS.last())
        assertEquals(5, SELECTABLE_AGENT_KINDS.size)
        assertTrue(providersForAgent(AgentKind.HERMES).isEmpty())
    }
}
