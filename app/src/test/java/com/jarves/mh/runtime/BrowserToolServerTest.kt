package com.jarves.mh.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserToolServerTest {
    @Test
    fun bareHostsGainHttps() {
        assertEquals("https://example.com/docs", normalizeBrowserUrl("example.com/docs"))
        assertEquals("https://example.com", normalizeBrowserUrl("  example.com "))
    }

    @Test
    fun httpAndHttpsPassThrough() {
        assertEquals("http://127.0.0.1:3000/", normalizeBrowserUrl("http://127.0.0.1:3000/"))
        assertEquals("https://example.com/a?b=c", normalizeBrowserUrl("https://example.com/a?b=c"))
    }

    @Test
    fun nonWebSchemesAreRejected() {
        assertNull(normalizeBrowserUrl("file:///etc/passwd"))
        assertNull(normalizeBrowserUrl("javascript:alert(1)"))
        assertNull(normalizeBrowserUrl("intent://scan"))
        assertNull(normalizeBrowserUrl(""))
        assertNull(normalizeBrowserUrl("https://"))
    }

    @Test
    fun javascriptStringResultsDecode() {
        assertEquals("{\"title\":\"Halo\"}", decodeJsString("\"{\\\"title\\\":\\\"Halo\\\"}\""))
        assertNull(decodeJsString("null"))
        assertNull(decodeJsString(null))
    }
}
