package com.jarves.mh.runtime

import com.jarves.mh.model.AgentKind
import com.jarves.mh.model.ProviderKind
import com.jarves.mh.model.ProviderProfile
import com.jarves.mh.model.SELECTABLE_AGENT_KINDS
import com.jarves.mh.model.providersForAgent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeBridgeTest {
    @Test
    fun claudeCodeIsRetiredAndStoredSelectionMigratesToOpenCode() {
        assertFalse(AgentKind.CLAUDE_CODE in SELECTABLE_AGENT_KINDS)
        assertEquals(AgentKind.OPENCODE, SELECTABLE_AGENT_KINDS.first())
        assertEquals(AgentKind.OPENCODE, AgentKind.fromStored("claude-code"))
        assertEquals(AgentKind.OPENCODE, AgentKind.fromStored("CLAUDE_CODE"))
        assertEquals(AgentKind.OPENCODE, AgentKind.fromStored(null))
        assertEquals(AgentKind.DEEPSEEK_HARNESS, AgentKind.fromStored("deepseek-harness"))
    }

    @Test
    fun openCodeProvidersAreKeyBasedOnly() {
        val providers = providersForAgent(AgentKind.OPENCODE)
        assertFalse(ProviderKind.CLAUDE in providers)
        assertFalse(ProviderKind.OPENCODE_ZEN in providers)
        assertTrue(ProviderKind.CUSTOM in providers)
        // Curated free list only; paid presets are no longer offered.
        assertEquals(
            listOf(
                ProviderKind.NVIDIA_NIM,
                ProviderKind.GEMINI,
                ProviderKind.KILO,
                ProviderKind.LLM_ROUTER,
                ProviderKind.ZAI,
                ProviderKind.INFERWAY,
                ProviderKind.GROQ,
                ProviderKind.CUSTOM,
            ),
            providers,
        )
    }

    @Test
    fun configUsesNativeV2ShapeAndEnvCredential() {
        val profile = ProviderProfile(
            kind = ProviderKind.CUSTOM,
            baseUrl = "https://example.com/v1",
            model = "my-model",
            dshApi = "openai-completions",
        )
        val config = JSONObject(buildOpenCodeConfig(profile))
        assertEquals("shellverse/my-model", config.getString("model"))
        val provider = config.getJSONObject("providers").getJSONObject("shellverse")
        assertEquals("@opencode/ai/providers/openai-compatible", provider.getString("package"))
        assertEquals("https://example.com/v1", provider.getJSONObject("settings").getString("baseURL"))
        assertEquals("MH_OPENCODE_API_KEY", provider.getJSONArray("env").getString(0))
        assertTrue(provider.getJSONObject("models").has("my-model"))
        assertFalse(config.toString().contains("apiKey"))
    }

    @Test
    fun anthropicGatewayUsesAnthropicCompatiblePackage() {
        val route = openCodeRouteForProfile(ProviderProfile(kind = ProviderKind.DEEPSEEK))
        assertEquals("@opencode/ai/providers/anthropic-compatible", route.runtimePackage)
        assertEquals("https://api.deepseek.com/anthropic", route.baseUrl)
    }

    @Test
    fun openRouterBaseUrlGetsV1Root() {
        val route = openCodeRouteForProfile(ProviderProfile(kind = ProviderKind.LLM_ROUTER))
        assertEquals("@opencode/ai/providers/openrouter", route.runtimePackage)
        assertEquals("https://openrouter.ai/api/v1", route.baseUrl)
    }

    @Test
    fun parsesTextToolAndErrorEvents() {
        val text = parseOpenCodeEvent("""{"type":"text","part":{"type":"text","text":"halo"}}""")
        assertEquals(OpenCodeEvent.Text("halo"), text)
        val tool = parseOpenCodeEvent(
            """{"type":"tool_use","part":{"tool":"bash","state":{"status":"completed","input":{"command":"ls"}}}}""",
        )
        assertEquals(OpenCodeEvent.Tool("bash", "ls", completed = true), tool)
        val error = parseOpenCodeEvent(
            """{"type":"error","error":{"name":"APIError","data":{"message":"401 unauthorized"}}}""",
        )
        assertEquals(OpenCodeEvent.Failed("401 unauthorized"), error)
        assertEquals(OpenCodeEvent.Ignored, parseOpenCodeEvent("""{"type":"step_start"}"""))
        assertEquals(OpenCodeEvent.Ignored, parseOpenCodeEvent("not json"))
    }

    @Test
    fun mcpConfigUsesOpenCodeV2Shape() {
        val local = nativeMcpConfig(
            AgentKind.OPENCODE,
            JSONObject("""{"command":"npx","args":["-y","server"],"env":{"A":"b"}}"""),
        )!!
        assertEquals("local", local.getString("type"))
        assertEquals("npx", local.getJSONArray("command").getString(0))
        assertEquals("b", local.getJSONObject("environment").getString("A"))
        val remote = nativeMcpConfig(
            AgentKind.OPENCODE,
            JSONObject("""{"url":"https://mcp.example.com/mcp","headers":{"X":"y"}}"""),
        )!!
        assertEquals("remote", remote.getString("type"))
        assertEquals("https://mcp.example.com/mcp", remote.getString("url"))
    }
}
