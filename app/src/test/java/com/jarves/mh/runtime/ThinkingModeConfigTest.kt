package com.jarves.mh.runtime

import com.jarves.mh.model.ProviderKind
import com.jarves.mh.model.ProviderProfile
import com.jarves.mh.model.ThinkingMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThinkingModeConfigTest {
    @Test
    fun openCodeConfigCarriesReasoningEffortAndBudget() {
        val profile = ProviderProfile(
            kind = ProviderKind.GEMINI,
            model = "gemini-3.1-flash-lite",
        )
        val fast = modelSettings(buildOpenCodeConfig(profile, mode = ThinkingMode.FAST))
        assertEquals("low", fast.getString("reasoningEffort"))
        assertEquals(1_024, fast.getJSONObject("thinking").getInt("budgetTokens"))

        val deep = modelSettings(buildOpenCodeConfig(profile, mode = ThinkingMode.DEEP))
        assertEquals("high", deep.getString("reasoningEffort"))
        assertEquals(16_384, deep.getJSONObject("thinking").getInt("budgetTokens"))
    }

    private fun modelSettings(config: String): JSONObject =
        JSONObject(config)
            .getJSONObject("providers")
            .getJSONObject("shellverse")
            .getJSONObject("models")
            .getJSONObject("gemini-3.1-flash-lite")
            .getJSONObject("settings")

    @Test
    fun dshCustomRouteDeclaresReasoningLevels() {
        val profile = ProviderProfile(kind = ProviderKind.NVIDIA_NIM, model = "z-ai/glm-5.3-flash")
        val yaml = buildDshSettings(DshRouteMapper.forProfile(profile), profile, ThinkingMode.DEEP)
        assertTrue(yaml, yaml.contains("reasoning: high"))
        assertTrue(yaml, yaml.contains("reasoningEfforts:"))
        assertTrue(yaml, yaml.contains("low: low"))
        assertTrue(yaml, yaml.contains("medium: medium"))
        assertTrue(yaml, yaml.contains("high: high"))
    }

    @Test
    fun dshAnthropicRouteCarriesThinkingBudgets() {
        val profile = ProviderProfile(kind = ProviderKind.ANTHROPIC, model = "claude-sonnet-4-6")
        val yaml = buildDshSettings(DshRouteMapper.forProfile(profile), profile, ThinkingMode.FAST)
        assertTrue(yaml, yaml.contains("reasoning: low"))
        assertTrue(yaml, yaml.contains("thinkingBudgets:"))
        assertTrue(yaml, yaml.contains("low: 1024"))
        assertTrue(yaml, yaml.contains("high: 16384"))
    }

    @Test
    fun dshOfficialRouteCarriesReasoningEffort() {
        val profile = ProviderProfile(kind = ProviderKind.DEEPSEEK, model = "deepseek-v4-flash")
        val yaml = buildDshSettings(DshRouteMapper.forProfile(profile), profile, ThinkingMode.BALANCED)
        assertTrue(yaml, yaml.contains("llm-deepseek:"))
        assertTrue(yaml, yaml.contains("reasoningEffort: medium"))
    }
}
