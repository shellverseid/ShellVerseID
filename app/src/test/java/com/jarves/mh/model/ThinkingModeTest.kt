package com.jarves.mh.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ThinkingModeTest {
    @Test
    fun chipCyclesAutoFastBalancedDeep() {
        assertEquals(ThinkingMode.FAST, ThinkingMode.AUTO.next())
        assertEquals(ThinkingMode.BALANCED, ThinkingMode.FAST.next())
        assertEquals(ThinkingMode.DEEP, ThinkingMode.BALANCED.next())
        assertEquals(ThinkingMode.AUTO, ThinkingMode.DEEP.next())
    }

    @Test
    fun storedValueDefaultsToAuto() {
        assertEquals(ThinkingMode.AUTO, ThinkingMode.fromStored(null))
        assertEquals(ThinkingMode.AUTO, ThinkingMode.fromStored("bogus"))
        assertEquals(ThinkingMode.DEEP, ThinkingMode.fromStored("deep"))
    }

    @Test
    fun effortMapping() {
        assertEquals("low", ThinkingMode.FAST.reasoningEffort)
        assertEquals("medium", ThinkingMode.BALANCED.reasoningEffort)
        assertEquals("high", ThinkingMode.DEEP.reasoningEffort)
        assertEquals(1_024, ThinkingMode.FAST.thinkingBudgetTokens)
        assertEquals(4_096, ThinkingMode.BALANCED.thinkingBudgetTokens)
        assertEquals(16_384, ThinkingMode.DEEP.thinkingBudgetTokens)
    }

    @Test
    fun localGenerationLengthMapping() {
        assertEquals(512, ThinkingMode.FAST.localMaxTokens(2_048))
        assertEquals(256, ThinkingMode.FAST.localMaxTokens(256))
        assertEquals(1_024, ThinkingMode.BALANCED.localMaxTokens(1_024))
        assertEquals(2_048, ThinkingMode.DEEP.localMaxTokens(512))
        assertEquals(4_096, ThinkingMode.DEEP.localMaxTokens(4_096))
    }

    @Test
    fun autoGreetingAndShortQuestionAreFast() {
        assertEquals(ThinkingMode.FAST, ThinkingMode.AUTO.resolve("halo bro"))
        assertEquals(ThinkingMode.FAST, ThinkingMode.AUTO.resolve("makasih banyak"))
        assertEquals(ThinkingMode.FAST, ThinkingMode.AUTO.resolve("berapa harga bensin?"))
    }

    @Test
    fun autoOrdinaryTaskIsBalanced() {
        assertEquals(
            ThinkingMode.BALANCED,
            ThinkingMode.AUTO.resolve("tambahin tombol simpan di halaman profil dan sesuaikan warnanya"),
        )
        assertEquals(
            ThinkingMode.BALANCED,
            ThinkingMode.AUTO.resolve("lihat lampiran ini", attachmentCount = 1, attachmentBytes = 10_000),
        )
    }

    @Test
    fun autoDebugAndComplexCodingAreDeep() {
        assertEquals(
            ThinkingMode.DEEP,
            ThinkingMode.AUTO.resolve("debug error ini, stack trace-nya di bawah"),
        )
        assertEquals(
            ThinkingMode.DEEP,
            ThinkingMode.AUTO.resolve("refactor arsitektur modul pembayaran"),
        )
        assertEquals(
            ThinkingMode.DEEP,
            ThinkingMode.AUTO.resolve("riset dan bandingkan tiga provider ini"),
        )
        assertEquals(
            ThinkingMode.DEEP,
            ThinkingMode.AUTO.resolve("x".repeat(700)),
        )
        assertEquals(
            ThinkingMode.DEEP,
            ThinkingMode.AUTO.resolve("cek file ini", attachmentCount = 1, attachmentBytes = 2_000_000),
        )
    }

    @Test
    fun autoRetryAfterFailureIsDeep() {
        assertEquals(
            ThinkingMode.DEEP,
            ThinkingMode.AUTO.resolve("halo", isRetry = true),
        )
    }

    @Test
    fun concreteModesResolveToThemselves() {
        assertEquals(ThinkingMode.FAST, ThinkingMode.FAST.resolve("debug error besar", isRetry = true))
        assertEquals(ThinkingMode.DEEP, ThinkingMode.DEEP.resolve("halo"))
    }
}
