package com.jarves.mh.model

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentReadinessTest {
    @Test
    fun `cli agents need their bundle installed`() {
        assertEquals(
            AgentReadiness.READY,
            agentReadiness(AgentKind.OPENCODE, installed = true, antigravitySignedIn = false, hasLocalModel = false),
        )
        assertEquals(
            AgentReadiness.NOT_INSTALLED,
            agentReadiness(AgentKind.DEEPSEEK_HARNESS, installed = false, antigravitySignedIn = false, hasLocalModel = false),
        )
    }

    @Test
    fun `antigravity needs install and sign in`() {
        assertEquals(
            AgentReadiness.NOT_INSTALLED,
            agentReadiness(AgentKind.ANTIGRAVITY, installed = false, antigravitySignedIn = true, hasLocalModel = false),
        )
        assertEquals(
            AgentReadiness.NOT_SIGNED_IN,
            agentReadiness(AgentKind.ANTIGRAVITY, installed = true, antigravitySignedIn = false, hasLocalModel = false),
        )
        assertEquals(
            AgentReadiness.READY,
            agentReadiness(AgentKind.ANTIGRAVITY, installed = true, antigravitySignedIn = true, hasLocalModel = false),
        )
    }

    @Test
    fun `local gguf needs an imported model`() {
        assertEquals(
            AgentReadiness.NO_MODEL,
            agentReadiness(AgentKind.LOCAL_GGUF, installed = false, antigravitySignedIn = false, hasLocalModel = false),
        )
        assertEquals(
            AgentReadiness.READY,
            agentReadiness(AgentKind.LOCAL_GGUF, installed = false, antigravitySignedIn = false, hasLocalModel = true),
        )
    }
}
