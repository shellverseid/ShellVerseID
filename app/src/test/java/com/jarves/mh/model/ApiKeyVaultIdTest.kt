package com.jarves.mh.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ApiKeyVaultIdTest {
    @Test
    fun customKeyScopeChangesWithBaseUrl() {
        val inferway = apiKeyVaultId(ProviderKind.CUSTOM, "https://api.inferway.example/v1")
        val gemini = apiKeyVaultId(ProviderKind.CUSTOM, "https://generativelanguage.googleapis.com/v1beta/openai")
        assertNotEquals(inferway, gemini)
    }

    @Test
    fun equivalentBaseUrlsShareScope() {
        val a = apiKeyVaultId(ProviderKind.CUSTOM, "https://API.Example.com:443/v1/")
        val b = apiKeyVaultId(ProviderKind.CUSTOM, "https://api.example.com/v1")
        assertEquals(a, b)
    }

    @Test
    fun differentPathsAndPortsGetDifferentScopes() {
        val base = apiKeyVaultId(ProviderKind.CUSTOM, "https://api.example.com/v1")
        assertNotEquals(base, apiKeyVaultId(ProviderKind.CUSTOM, "https://api.example.com/v2"))
        assertNotEquals(base, apiKeyVaultId(ProviderKind.CUSTOM, "https://api.example.com:8443/v1"))
        assertNotEquals(base, apiKeyVaultId(ProviderKind.CUSTOM, "http://api.example.com/v1"))
    }

    @Test
    fun fixedBaseUrlProvidersKeepKindScope() {
        assertEquals(
            ProviderKind.NVIDIA_NIM.name,
            apiKeyVaultId(ProviderKind.NVIDIA_NIM, "https://anything.example/v1"),
        )
        assertEquals(ProviderKind.CLAUDE.name, apiKeyVaultId(ProviderKind.CLAUDE, ""))
    }

    @Test
    fun editableProviderDefaultUrlIsScoped() {
        val scope = apiKeyVaultId(ProviderKind.ANTHROPIC, ProviderKind.ANTHROPIC.defaultBaseUrl)
        assertNotEquals(ProviderKind.ANTHROPIC.name, scope)
        assertEquals(scope, ProviderProfile(ProviderKind.ANTHROPIC).apiKeyVaultId)
    }
}
