package com.jarves.mh.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderEndpointNormalizeTest {
    @Test
    fun stripsQueryFragmentAndUserinfo() {
        assertEquals(
            "https://api.example.com/v1",
            normalizeProviderBaseUrl("https://user:pass@api.example.com/v1?key=1#frag"),
        )
    }

    @Test
    fun stripsFullEndpointSuffix() {
        assertEquals("https://api.example.com/v1", normalizeProviderBaseUrl("https://api.example.com/v1/chat/completions"))
        assertEquals("https://api.example.com/v1", normalizeProviderBaseUrl("https://api.example.com/v1/messages/"))
        assertEquals("https://api.example.com", normalizeProviderBaseUrl("https://api.example.com/models"))
    }

    @Test
    fun completionBodyCheck() {
        assertTrue(isPlausibleCompletionBody("""{"id":"x","choices":[]}"""))
        assertTrue(isPlausibleCompletionBody("""{"content":[{"type":"text","text":"OK"}]}"""))
        assertFalse(isPlausibleCompletionBody("<html>hello</html>"))
        assertFalse(isPlausibleCompletionBody("""{"error":{"message":"no"}}"""))
        assertFalse(isPlausibleCompletionBody(""))
    }
}
