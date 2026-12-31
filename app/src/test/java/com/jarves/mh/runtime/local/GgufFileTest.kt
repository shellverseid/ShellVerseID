package com.jarves.mh.runtime.local

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GgufFileTest {

    // ---- header validation -------------------------------------------------

    @Test
    fun validMagicAndVersionsAreAccepted() {
        for (version in 1..3) {
            assertTrue("version $version", GgufFile.isGgufHeader(header(version)))
        }
    }

    @Test
    fun invalidMagicVersionAndShortInputAreRejected() {
        assertFalse(GgufFile.isGgufHeader(ByteArray(0)))
        assertFalse(GgufFile.isGgufHeader("GGU".toByteArray()))
        assertFalse(GgufFile.isGgufHeader("GGUF".toByteArray()))
        assertFalse(GgufFile.isGgufHeader(header(3, magic = "GGUX")))
        assertFalse(GgufFile.isGgufHeader(header(0)))
        assertFalse(GgufFile.isGgufHeader(header(99)))
    }

    // ---- metadata parsing --------------------------------------------------

    @Test
    fun parsesNameArchitectureParameterCountAndContextLength() {
        val bytes = gguf(version = 3, tensorCount = 291, entries = listOf(
            stringEntry("general.architecture", "llama"),
            stringEntry("general.name", "Llama 3.2 3B Instruct"),
            stringEntry("general.size_label", "3B"),
            uint64Entry("general.parameter_count", 3_212_749_824L),
            uint32Entry("llama.context_length", 131072),
            uint32Entry("llama.embedding_length", 3072),
            boolEntry("tokenizer.ggml.add_bos_token", true),
            float32Entry("some.float", 1.5f),
            stringArrayEntry("tokenizer.ggml.tokens", listOf("<unk>", "<s>", "</s>", "hello")),
            int32ArrayEntry("tokenizer.ggml.token_type", listOf(2, 3, 3, 1)),
        ))
        val metadata = GgufFile.parseMetadata(bytes)
        assertEquals(3, metadata?.version)
        assertEquals(291L, metadata?.tensorCount)
        assertEquals(10L, metadata?.metadataCount)
        assertEquals("Llama 3.2 3B Instruct", metadata?.modelName)
        assertEquals("llama", metadata?.architecture)
        assertEquals("3B", metadata?.sizeLabel)
        assertEquals(3_212_749_824L, metadata?.parameterCount)
        assertEquals(131072L, metadata?.contextLength)
    }

    @Test
    fun parameterCountFallsBackToSizeLabel() {
        val bytes = gguf(version = 3, entries = listOf(
            stringEntry("general.architecture", "qwen2"),
            stringEntry("general.size_label", "1.5B"),
        ))
        assertEquals(1_500_000_000L, GgufFile.parseMetadata(bytes)?.parameterCount)
    }

    @Test
    fun parsesV2AndV1Layouts() {
        val v2 = gguf(version = 2, entries = listOf(stringEntry("general.name", "Old Model", version = 2)))
        assertEquals("Old Model", GgufFile.parseMetadata(v2)?.modelName)

        val v1 = gguf(version = 1, entries = listOf(stringEntry("general.name", "Ancient Model", version = 1)))
        val metadata = GgufFile.parseMetadata(v1)
        assertEquals(1, metadata?.version)
        assertEquals("Ancient Model", metadata?.modelName)
    }

    @Test
    fun nonGgufAndTruncatedHeadersReturnNull() {
        assertNull(GgufFile.parseMetadata(ByteArray(64)))
        assertNull(GgufFile.parseMetadata("not a model at all, just text".toByteArray()))
        assertNull(GgufFile.parseMetadata(header(3))) // magic+version only, counts missing
        assertNull(GgufFile.parseMetadata(header(99) + ByteArray(16)))
    }

    @Test
    fun truncatedMetadataReturnsPartialResultInsteadOfCrashing() {
        val full = gguf(version = 3, entries = listOf(
            stringEntry("general.name", "Partial Model"),
            stringArrayEntry("tokenizer.ggml.tokens", listOf("a", "b", "c")),
            stringEntry("general.architecture", "llama"),
        ))
        // Cut inside the token array: name already parsed, architecture not reached.
        val truncated = full.copyOf(full.size - 30)
        val metadata = GgufFile.parseMetadata(truncated)
        assertEquals("Partial Model", metadata?.modelName)
        assertNull(metadata?.architecture)
    }

    @Test
    fun corruptLengthsDoNotCrashOrAllocateHugely() {
        // A string entry claiming a 4 GB value in a tiny file.
        val out = ByteArrayOutputStream()
        out.write(header(3))
        out.writeU64(1) // tensor count
        out.writeU64(1) // metadata count
        out.writeGgufString("general.name", version = 3)
        out.writeU32(8) // STRING
        out.writeU64(4_000_000_000L)
        out.write("tiny".toByteArray())
        val metadata = GgufFile.parseMetadata(out.toByteArray())
        assertEquals(3, metadata?.version)
        assertNull(metadata?.modelName)
    }

    @Test
    fun unknownValueTypeStopsParsingButKeepsEarlierFields() {
        val out = ByteArrayOutputStream()
        out.write(header(3))
        out.writeU64(0)
        out.writeU64(2)
        out.writeGgufString("general.architecture", version = 3)
        out.writeU32(8)
        out.writeGgufString("gemma3", version = 3)
        out.writeGgufString("mystery", version = 3)
        out.writeU32(42) // not a GGUF type
        out.write(ByteArray(16))
        val metadata = GgufFile.parseMetadata(out.toByteArray())
        assertEquals("gemma3", metadata?.architecture)
    }

    // ---- formatting --------------------------------------------------------

    @Test
    fun formatFileSizeUsesBinaryUnits() {
        assertEquals("0 B", GgufFile.formatFileSize(0))
        assertEquals("0 B", GgufFile.formatFileSize(-5))
        assertEquals("512 B", GgufFile.formatFileSize(512))
        assertEquals("1 KB", GgufFile.formatFileSize(1024))
        assertEquals("1.5 KB", GgufFile.formatFileSize(1536))
        assertEquals("700 MB", GgufFile.formatFileSize(700L * 1024 * 1024))
        assertEquals("4.1 GB", GgufFile.formatFileSize(4_400_000_000L))
        assertEquals("2 TB", GgufFile.formatFileSize(2L * 1024 * 1024 * 1024 * 1024))
    }

    @Test
    fun formatParameterCountUsesDecimalUnits() {
        assertEquals("0", GgufFile.formatParameterCount(0))
        assertEquals("999", GgufFile.formatParameterCount(999))
        assertEquals("270M", GgufFile.formatParameterCount(270_000_000))
        assertEquals("1.5B", GgufFile.formatParameterCount(1_500_000_000))
        assertEquals("7B", GgufFile.formatParameterCount(7_000_000_000))
    }

    @Test
    fun parseSizeLabelHandlesCommonLabels() {
        assertEquals(7_000_000_000L, GgufFile.parseSizeLabel("7B"))
        assertEquals(270_000_000L, GgufFile.parseSizeLabel("270M"))
        assertEquals(1_500_000_000L, GgufFile.parseSizeLabel("1.5B"))
        assertNull(GgufFile.parseSizeLabel(null))
        assertNull(GgufFile.parseSizeLabel(""))
        assertNull(GgufFile.parseSizeLabel("unknown"))
    }

    // ---- RAM warning -------------------------------------------------------

    @Test
    fun ramWarningThresholds() {
        val gb = 1024L * 1024 * 1024
        // 1 GB model in 8 GB available: comfortably fine.
        assertEquals(GgufRamWarning.OK, GgufFile.ramWarning(1 * gb, 8 * gb))
        // 4 GB model in 6 GB available: estimated ~5.3 GB, tight.
        assertEquals(GgufRamWarning.TIGHT, GgufFile.ramWarning(4 * gb, 6 * gb))
        // 7 GB model in 6 GB available: too large.
        assertEquals(GgufRamWarning.TOO_LARGE, GgufFile.ramWarning(7 * gb, 6 * gb))
        // Missing figures: no judgement.
        assertEquals(GgufRamWarning.UNKNOWN, GgufFile.ramWarning(0, 8 * gb))
        assertEquals(GgufRamWarning.UNKNOWN, GgufFile.ramWarning(1 * gb, 0))
    }

    @Test
    fun estimatedRamExceedsFileSize() {
        val gb = 1024L * 1024 * 1024
        assertTrue(GgufFile.estimatedRamBytes(2 * gb) > 2 * gb)
        assertEquals(0L, GgufFile.estimatedRamBytes(0))
    }

    // ---- synthetic GGUF writer ----------------------------------------------

    private fun header(version: Int, magic: String = "GGUF"): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(magic.toByteArray(Charsets.US_ASCII))
        out.writeU32(version.toLong())
        return out.toByteArray()
    }

    private fun gguf(
        version: Int,
        tensorCount: Long = 0,
        entries: List<ByteArray>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(header(version))
        if (version == 1) {
            out.writeU32(tensorCount)
            out.writeU32(entries.size.toLong())
        } else {
            out.writeU64(tensorCount)
            out.writeU64(entries.size.toLong())
        }
        entries.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun entry(key: String, type: Int, version: Int, value: ByteArrayOutputStream.() -> Unit): ByteArray {
        val out = ByteArrayOutputStream()
        out.writeGgufString(key, version)
        out.writeU32(type.toLong())
        out.value()
        return out.toByteArray()
    }

    private fun stringEntry(key: String, value: String, version: Int = 3): ByteArray =
        entry(key, 8, version) { writeGgufString(value, version) }

    private fun uint32Entry(key: String, value: Long, version: Int = 3): ByteArray =
        entry(key, 4, version) { writeU32(value) }

    private fun uint64Entry(key: String, value: Long, version: Int = 3): ByteArray =
        entry(key, 10, version) { writeU64(value) }

    private fun boolEntry(key: String, value: Boolean, version: Int = 3): ByteArray =
        entry(key, 7, version) { write(if (value) 1 else 0) }

    private fun float32Entry(key: String, value: Float, version: Int = 3): ByteArray =
        entry(key, 6, version) { writeU32(value.toBits().toLong() and 0xFFFFFFFFL) }

    private fun stringArrayEntry(key: String, values: List<String>, version: Int = 3): ByteArray =
        entry(key, 9, version) {
            writeU32(8) // element type STRING
            if (version == 1) writeU32(values.size.toLong()) else writeU64(values.size.toLong())
            values.forEach { writeGgufString(it, version) }
        }

    private fun int32ArrayEntry(key: String, values: List<Int>, version: Int = 3): ByteArray =
        entry(key, 9, version) {
            writeU32(5) // element type INT32
            if (version == 1) writeU32(values.size.toLong()) else writeU64(values.size.toLong())
            values.forEach { writeU32(it.toLong() and 0xFFFFFFFFL) }
        }

    private fun ByteArrayOutputStream.writeU32(value: Long) {
        for (i in 0 until 4) write(((value shr (8 * i)) and 0xFF).toInt())
    }

    private fun ByteArrayOutputStream.writeU64(value: Long) {
        for (i in 0 until 8) write(((value shr (8 * i)) and 0xFF).toInt())
    }

    private fun ByteArrayOutputStream.writeGgufString(value: String, version: Int) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (version == 1) writeU32(bytes.size.toLong()) else writeU64(bytes.size.toLong())
        write(bytes)
    }
}
