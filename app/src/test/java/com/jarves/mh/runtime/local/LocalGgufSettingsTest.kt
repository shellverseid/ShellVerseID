package com.jarves.mh.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Covers the pure clamp logic behind [LocalGgufPreferences] (the
 * SharedPreferences wrapper itself needs an Android runtime) plus the
 * import file-name helpers from [LocalModelStore].
 */
class LocalGgufSettingsTest {

    @Test
    fun defaultsMatchSpecification() {
        val settings = LocalGgufSettings()
        assertNull(settings.activeModelPath)
        assertEquals(4096, settings.contextSize)
        assertEquals(0.7f, settings.temperature, 0.0f)
        assertEquals(512, settings.maxTokens)
    }

    @Test
    fun contextSizeIsClamped() {
        assertEquals(512, LocalGgufSettings.clampContextSize(0))
        assertEquals(512, LocalGgufSettings.clampContextSize(-100))
        assertEquals(4096, LocalGgufSettings.clampContextSize(4096))
        assertEquals(32768, LocalGgufSettings.clampContextSize(1_000_000))
    }

    @Test
    fun temperatureIsClampedAndNaNFallsBackToDefault() {
        assertEquals(0.0f, LocalGgufSettings.clampTemperature(-1.0f), 0.0f)
        assertEquals(0.7f, LocalGgufSettings.clampTemperature(0.7f), 0.0f)
        assertEquals(2.0f, LocalGgufSettings.clampTemperature(9.0f), 0.0f)
        assertEquals(0.7f, LocalGgufSettings.clampTemperature(Float.NaN), 0.0f)
        assertEquals(2.0f, LocalGgufSettings.clampTemperature(Float.POSITIVE_INFINITY), 0.0f)
    }

    @Test
    fun maxTokensIsClamped() {
        assertEquals(1, LocalGgufSettings.clampMaxTokens(0))
        assertEquals(512, LocalGgufSettings.clampMaxTokens(512))
        assertEquals(8192, LocalGgufSettings.clampMaxTokens(100_000))
    }

    @Test
    fun clampedNormalizesWholeSettings() {
        val clamped = LocalGgufSettings(
            activeModelPath = "  ",
            contextSize = 10,
            temperature = Float.NaN,
            maxTokens = -3,
        ).clamped()
        assertNull(clamped.activeModelPath)
        assertEquals(512, clamped.contextSize)
        assertEquals(0.7f, clamped.temperature, 0.0f)
        assertEquals(1, clamped.maxTokens)
    }

    @Test
    fun sanitizeModelFileNameKeepsGgufNames() {
        assertEquals("model.gguf", sanitizeModelFileName("model.gguf"))
        assertEquals("Qwen2.5-1.5B.Q4_K_M.gguf", sanitizeModelFileName("Qwen2.5-1.5B.Q4_K_M.gguf"))
        assertEquals("model.gguf", sanitizeModelFileName("model.GGUF"))
    }

    @Test
    fun sanitizeModelFileNameStripsPathsAndForeignExtensions() {
        assertEquals("model.gguf", sanitizeModelFileName("/storage/emulated/0/Download/model.gguf"))
        assertEquals("model.gguf", sanitizeModelFileName("C:\\models\\model.gguf"))
        assertEquals("model.gguf", sanitizeModelFileName("model.bin"))
        assertEquals("model.gguf", sanitizeModelFileName("model"))
        assertEquals("model.gguf", sanitizeModelFileName(null))
        assertEquals("model.gguf", sanitizeModelFileName(""))
        assertEquals("passwd.gguf", sanitizeModelFileName("../../etc/passwd"))
    }

    @Test
    fun uniqueModelFileNameAddsNumericSuffix() {
        assertEquals("model.gguf", uniqueModelFileName("model.gguf", emptySet()))
        assertEquals(
            "model-1.gguf",
            uniqueModelFileName("model.gguf", setOf("model.gguf")),
        )
        assertEquals(
            "model-3.gguf",
            uniqueModelFileName(
                "model.gguf",
                setOf("model.gguf", "model-1.gguf", "model-2.gguf"),
            ),
        )
    }
}
