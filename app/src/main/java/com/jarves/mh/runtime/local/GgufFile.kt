package com.jarves.mh.runtime.local

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale

/**
 * The bits of a GGUF header the UI cares about. Every field past [version]
 * is best-effort: a file whose metadata section is truncated or uses value
 * types we do not understand still yields the fields parsed before that
 * point instead of failing outright.
 */
data class GgufMetadata(
    val version: Int,
    val tensorCount: Long,
    val metadataCount: Long,
    val modelName: String? = null,
    val architecture: String? = null,
    val sizeLabel: String? = null,
    /** From `general.parameter_count`, or approximated from [sizeLabel] ("7B" → 7_000_000_000). */
    val parameterCount: Long? = null,
    /** From `<architecture>.context_length`, the model's trained context window. */
    val contextLength: Long? = null,
)

/** How comfortably a model file fits in the RAM the caller says is available. */
enum class GgufRamWarning {
    /** Estimated footprint is well within the available RAM. */
    OK,

    /** It should load, but leaves little headroom; other apps may be killed. */
    TIGHT,

    /** Estimated footprint exceeds the available RAM; loading will likely fail or OOM. */
    TOO_LARGE,

    /** No usable size/RAM figures were supplied, so no judgement is possible. */
    UNKNOWN,
}

/**
 * Pure-Kotlin GGUF header inspection: magic/version validation, a defensive
 * metadata parser (GGUF v1–v3), and size/RAM formatting helpers.
 *
 * The parser never allocates based on untrusted lengths: keys and captured
 * strings are capped, everything else (including the tokenizer vocabulary
 * arrays, which can be megabytes) is skipped in fixed-size chunks, and the
 * whole scan is bounded by [MAX_HEADER_BYTES]. Malformed input yields null
 * (bad header) or partial metadata (bad/truncated metadata section), never
 * an exception.
 */
object GgufFile {

    /** "GGUF" as stored at offset 0. */
    val MAGIC: ByteArray = byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte())

    const val MIN_SUPPORTED_VERSION = 1
    const val MAX_SUPPORTED_VERSION = 3

    /** Hard cap on bytes scanned while looking for metadata. */
    const val MAX_HEADER_BYTES: Long = 64L * 1024 * 1024

    private const val MAX_METADATA_ENTRIES = 4096
    private const val MAX_KEY_BYTES = 1024
    private const val MAX_CAPTURED_STRING_BYTES = 8192
    private const val MAX_ARRAY_ELEMENTS = 16_000_000L
    private const val RAM_OVERHEAD_BYTES: Long = 512L * 1024 * 1024

    // GGUF metadata value types (gguf.h: enum gguf_type).
    private const val TYPE_UINT8 = 0
    private const val TYPE_INT8 = 1
    private const val TYPE_UINT16 = 2
    private const val TYPE_INT16 = 3
    private const val TYPE_UINT32 = 4
    private const val TYPE_INT32 = 5
    private const val TYPE_FLOAT32 = 6
    private const val TYPE_BOOL = 7
    private const val TYPE_STRING = 8
    private const val TYPE_ARRAY = 9
    private const val TYPE_UINT64 = 10
    private const val TYPE_INT64 = 11
    private const val TYPE_FLOAT64 = 12

    /**
     * True when [bytes] starts with the GGUF magic and a supported version.
     * Needs at least the first 8 bytes of the file; extra bytes are ignored.
     * This is the cheap check used before/after copying an imported model.
     */
    fun isGgufHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        for (i in MAGIC.indices) if (bytes[i] != MAGIC[i]) return false
        val version = readU32Le(bytes, 4)
        return version in MIN_SUPPORTED_VERSION.toLong()..MAX_SUPPORTED_VERSION.toLong()
    }

    /** [isGgufHeader] against the first bytes of [file]; false when unreadable. */
    fun validate(file: File): Boolean {
        if (!file.isFile || file.length() < 8) return false
        return runCatching {
            FileInputStream(file).use { input ->
                val head = ByteArray(8)
                var read = 0
                while (read < head.size) {
                    val n = input.read(head, read, head.size - read)
                    if (n < 0) return@use false
                    read += n
                }
                isGgufHeader(head)
            }
        }.getOrDefault(false)
    }

    /** Parses metadata from the start of [file]; null when the header is not GGUF. */
    fun parseMetadata(file: File): GgufMetadata? {
        if (!file.isFile) return null
        return runCatching {
            BufferedInputStream(FileInputStream(file)).use { parseMetadata(it) }
        }.getOrNull()
    }

    /** Parses metadata from [bytes] (the start of a GGUF file); null when not GGUF. */
    fun parseMetadata(bytes: ByteArray): GgufMetadata? =
        parseMetadata(ByteArrayInputStream(bytes))

    /**
     * Parses metadata from the start of [input]. The stream is read forward
     * only and is not closed. Returns null when the magic/version/counts are
     * not a plausible GGUF header; a truncated or malformed metadata section
     * returns whatever was parsed before the problem.
     */
    fun parseMetadata(input: InputStream): GgufMetadata? {
        val reader = BoundedReader(input, MAX_HEADER_BYTES)
        val header = try {
            val magic = reader.readBytes(4)
            if (!magic.contentEquals(MAGIC)) return null
            val version = reader.readU32()
            if (version !in MIN_SUPPORTED_VERSION.toLong()..MAX_SUPPORTED_VERSION.toLong()) return null
            // v1 stored both counts as u32; v2+ widened them to u64.
            val tensorCount = if (version == 1L) reader.readU32() else reader.readU64()
            val metadataCount = if (version == 1L) reader.readU32() else reader.readU64()
            if (tensorCount < 0 || metadataCount < 0 || metadataCount > 1_000_000) return null
            GgufMetadata(
                version = version.toInt(),
                tensorCount = tensorCount,
                metadataCount = metadataCount,
            )
        } catch (e: Exception) {
            return null
        }

        var result = header
        try {
            val entries = minOf(header.metadataCount, MAX_METADATA_ENTRIES.toLong())
            repeat(entries.toInt()) {
                val key = reader.readString(header.version, MAX_KEY_BYTES)
                    ?: throw MalformedGguf("metadata key too long")
                val type = reader.readU32().toInt()
                result = when {
                    key == "general.name" && type == TYPE_STRING ->
                        result.copy(modelName = reader.readString(header.version, MAX_CAPTURED_STRING_BYTES))
                    key == "general.architecture" && type == TYPE_STRING ->
                        result.copy(architecture = reader.readString(header.version, MAX_CAPTURED_STRING_BYTES))
                    key == "general.size_label" && type == TYPE_STRING ->
                        result.copy(sizeLabel = reader.readString(header.version, MAX_CAPTURED_STRING_BYTES))
                    key == "general.parameter_count" && isNumericType(type) ->
                        result.copy(parameterCount = reader.readNumericAsLong(type))
                    key.endsWith(".context_length") && isNumericType(type) ->
                        result.copy(contextLength = reader.readNumericAsLong(type))
                    else -> {
                        reader.skipValue(header.version, type)
                        result
                    }
                }
            }
        } catch (e: Exception) {
            // Truncated/corrupt metadata section: keep what we already have.
        }
        if (result.parameterCount == null) {
            result = result.copy(parameterCount = parseSizeLabel(result.sizeLabel))
        }
        return result
    }

    /** "512 B", "1.5 KB", "4.1 GB" — 1024-based, one decimal, trailing ".0" trimmed. */
    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024.0 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        if (unit == 0) return "$bytes B"
        val formatted = String.format(Locale.US, "%.1f", value).removeSuffix(".0")
        return "$formatted ${units[unit]}"
    }

    /** "270M", "7B", "1.5B" style label for a parameter count. */
    fun formatParameterCount(count: Long): String {
        if (count <= 0) return "0"
        val units = arrayOf("", "K", "M", "B", "T")
        var value = count.toDouble()
        var unit = 0
        while (value >= 1000.0 && unit < units.lastIndex) {
            value /= 1000.0
            unit++
        }
        if (unit == 0) return count.toString()
        val formatted = String.format(Locale.US, "%.1f", value).removeSuffix(".0")
        return "$formatted${units[unit]}"
    }

    /**
     * Rough RAM footprint of running a model file: the weights themselves
     * (memory-mapped, but they still compete for RAM), ~20% for KV cache and
     * compute buffers at a modest context size, plus a fixed overhead.
     * Deliberately pessimistic — it backs a warning, not a promise.
     */
    fun estimatedRamBytes(fileSizeBytes: Long): Long {
        if (fileSizeBytes <= 0) return 0
        if (fileSizeBytes > Long.MAX_VALUE / 2) return Long.MAX_VALUE
        return fileSizeBytes + fileSizeBytes / 5 + RAM_OVERHEAD_BYTES
    }

    /**
     * Judges [fileSizeBytes] against [availableRamBytes] (e.g.
     * `ActivityManager.MemoryInfo.availMem`, or total RAM for a softer check).
     */
    fun ramWarning(fileSizeBytes: Long, availableRamBytes: Long): GgufRamWarning {
        if (fileSizeBytes <= 0 || availableRamBytes <= 0) return GgufRamWarning.UNKNOWN
        val ratio = estimatedRamBytes(fileSizeBytes).toDouble() / availableRamBytes.toDouble()
        return when {
            ratio <= 0.70 -> GgufRamWarning.OK
            ratio <= 1.0 -> GgufRamWarning.TIGHT
            else -> GgufRamWarning.TOO_LARGE
        }
    }

    /** "7B" → 7_000_000_000, "1.5B" → 1_500_000_000, "270M" → 270_000_000; null otherwise. */
    internal fun parseSizeLabel(label: String?): Long? {
        if (label.isNullOrBlank()) return null
        val match = SIZE_LABEL_REGEX.find(label) ?: return null
        val amount = match.groupValues[1].toDoubleOrNull() ?: return null
        val multiplier = when (match.groupValues[2].uppercase(Locale.US)) {
            "K" -> 1_000.0
            "M" -> 1_000_000.0
            "B" -> 1_000_000_000.0
            "T" -> 1_000_000_000_000.0
            else -> return null
        }
        val count = amount * multiplier
        return if (count > 0 && count <= Long.MAX_VALUE.toDouble()) count.toLong() else null
    }

    private val SIZE_LABEL_REGEX = Regex("""(\d+(?:\.\d+)?)\s*([KMBT])\b""", RegexOption.IGNORE_CASE)

    private fun isNumericType(type: Int): Boolean = type in TYPE_UINT8..TYPE_FLOAT64 &&
        type != TYPE_BOOL && type != TYPE_STRING && type != TYPE_ARRAY

    private fun readU32Le(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)

    private class MalformedGguf(message: String) : Exception(message)

    /**
     * Forward-only little-endian reader with a total byte budget. Every
     * failure (EOF, over-budget, implausible length) is a [MalformedGguf];
     * callers turn that into null/partial results.
     */
    private class BoundedReader(
        private val input: InputStream,
        private val maxBytes: Long,
    ) {
        private var consumed: Long = 0
        private val scratch = ByteArray(8192)

        private fun account(count: Long) {
            consumed += count
            if (consumed > maxBytes) throw MalformedGguf("header exceeds $maxBytes bytes")
        }

        fun readBytes(count: Int): ByteArray {
            account(count.toLong())
            val out = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = input.read(out, read, count - read)
                if (n < 0) throw MalformedGguf("unexpected end of stream")
                read += n
            }
            return out
        }

        fun skip(count: Long) {
            if (count < 0) throw MalformedGguf("negative skip")
            account(count)
            var remaining = count
            while (remaining > 0) {
                val n = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (n < 0) throw MalformedGguf("unexpected end of stream")
                remaining -= n
            }
        }

        fun readU8(): Long = readBytes(1)[0].toLong() and 0xFF

        fun readU16(): Long {
            val b = readBytes(2)
            return (b[0].toLong() and 0xFF) or ((b[1].toLong() and 0xFF) shl 8)
        }

        fun readU32(): Long {
            val b = readBytes(4)
            return (b[0].toLong() and 0xFF) or
                ((b[1].toLong() and 0xFF) shl 8) or
                ((b[2].toLong() and 0xFF) shl 16) or
                ((b[3].toLong() and 0xFF) shl 24)
        }

        fun readU64(): Long {
            val b = readBytes(8)
            var value = 0L
            for (i in 7 downTo 0) value = (value shl 8) or (b[i].toLong() and 0xFF)
            return value
        }

        private fun readStringLength(version: Int): Long =
            if (version == 1) readU32() else readU64()

        /**
         * Reads a GGUF string, capturing it only when it fits [maxCaptureBytes];
         * longer strings are skipped and reported as null. Lengths beyond the
         * remaining budget are malformed, not allocations.
         */
        fun readString(version: Int, maxCaptureBytes: Int): String? {
            val length = readStringLength(version)
            if (length < 0 || length > maxBytes) throw MalformedGguf("implausible string length $length")
            if (length > maxCaptureBytes) {
                skip(length)
                return null
            }
            return String(readBytes(length.toInt()), Charsets.UTF_8)
        }

        fun readNumericAsLong(type: Int): Long = when (type) {
            TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> readU8()
            TYPE_UINT16, TYPE_INT16 -> readU16()
            TYPE_UINT32, TYPE_INT32 -> readU32()
            TYPE_UINT64, TYPE_INT64 -> readU64()
            TYPE_FLOAT32 -> Float.fromBits(readU32().toInt()).toLong()
            TYPE_FLOAT64 -> Double.fromBits(readU64()).toLong()
            else -> throw MalformedGguf("not a numeric type: $type")
        }

        fun skipValue(version: Int, type: Int) {
            when (type) {
                TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> skip(1)
                TYPE_UINT16, TYPE_INT16 -> skip(2)
                TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> skip(4)
                TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> skip(8)
                TYPE_STRING -> {
                    val length = readStringLength(version)
                    if (length < 0 || length > maxBytes) {
                        throw MalformedGguf("implausible string length $length")
                    }
                    skip(length)
                }
                TYPE_ARRAY -> {
                    val elementType = readU32().toInt()
                    if (elementType == TYPE_ARRAY) throw MalformedGguf("nested arrays are not valid GGUF")
                    val count = if (version == 1) readU32() else readU64()
                    if (count < 0 || count > MAX_ARRAY_ELEMENTS) {
                        throw MalformedGguf("implausible array length $count")
                    }
                    // Fixed-size elements skip in one go; strings walk one by one
                    // (the tokenizer vocabulary case), still budget-bounded.
                    val fixedSize = fixedElementSize(elementType)
                    if (fixedSize != null) {
                        skip(count * fixedSize)
                    } else {
                        repeat(count.toInt()) { skipValue(version, elementType) }
                    }
                }
                else -> throw MalformedGguf("unknown metadata type: $type")
            }
        }

        private fun fixedElementSize(type: Int): Long? = when (type) {
            TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> 1L
            TYPE_UINT16, TYPE_INT16 -> 2L
            TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> 4L
            TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> 8L
            else -> null
        }
    }
}
