package com.jarves.mh.runtime.local

import java.io.File

/** One read-only tool call parsed from local model output. */
data class LocalToolCall(val name: String, val args: Map<String, String>)

/**
 * Tolerant tool-call parser for small local models. Accepts the Qwen
 * `<tool_call>{...}</tool_call>` shape, a fenced json block, or a bare JSON
 * object, with `name`/`tool` and `arguments`/`args`/`parameters` keys
 * (arguments as object or as a JSON string). Only a reply that is entirely
 * one tool call counts, so ordinary answers mentioning JSON stay answers.
 */
object LocalToolCallParser {
    private val knownTools = setOf(
        "list_files", "read_file", "search_text", "memory_search", "memory_save",
        "reminder_set", "reminder_list", "reminder_cancel",
    )

    fun parse(raw: String): LocalToolCall? {
        var text = raw.trim()
        // Strip a think block the splitter may have left in.
        text = text.replace(Regex("(?s)<think>.*?</think>"), "").trim()
        if (text.startsWith("<tool_call>")) {
            text = text.removePrefix("<tool_call>").substringBefore("</tool_call>").trim()
        } else if (text.startsWith("```")) {
            text = text.removePrefix("```json").removePrefix("```")
                .substringBefore("```").trim()
        }
        if (!text.startsWith("{")) return null
        val json = extractObject(text) ?: return null
        if (json.length != text.length) return null
        val fields = parseFlatObject(json) ?: return null
        val name = (fields["name"] ?: fields["tool"])?.trim()?.lowercase() ?: return null
        if (name !in knownTools) return null
        val argsRaw = fields["arguments"] ?: fields["args"] ?: fields["parameters"]
        val args = when {
            argsRaw == null -> emptyMap()
            argsRaw.trim().startsWith("{") -> parseFlatObject(argsRaw.trim()) ?: return null
            else -> parseFlatObject(unescapeJsonString(argsRaw.trim())) ?: return null
        }
        return LocalToolCall(name, args)
    }

    /** First balanced {...} span, respecting JSON strings; null if unbalanced. */
    private fun extractObject(text: String): String? {
        var depth = 0
        var inString = false
        var escaped = false
        for ((index, char) in text.withIndex()) {
            when {
                escaped -> escaped = false
                char == '\\' && inString -> escaped = true
                char == '"' -> inString = !inString
                !inString && char == '{' -> depth++
                !inString && char == '}' -> {
                    depth--
                    if (depth == 0) return text.substring(0, index + 1)
                }
            }
        }
        return null
    }

    /**
     * Parses a flat JSON object into string values. Nested objects/arrays are
     * kept as their raw JSON text so the caller can parse arguments itself.
     */
    private fun parseFlatObject(json: String): Map<String, String>? {
        val body = json.trim().removePrefix("{").removeSuffix("}").trim()
        if (body.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, String>()
        var index = 0
        while (index < body.length) {
            val keyEnd = scanString(body, index) ?: return null
            val key = unescapeJsonString(body.substring(index, keyEnd))
            index = skipWhitespaceAndColon(body, keyEnd) ?: return null
            val valueEnd = scanValue(body, index) ?: return null
            val rawValue = body.substring(index, valueEnd).trim()
            result[key] = if (rawValue.startsWith("\"")) {
                unescapeJsonString(rawValue)
            } else {
                rawValue
            }
            index = valueEnd
            while (index < body.length && (body[index].isWhitespace() || body[index] == ',')) index++
        }
        return result
    }

    /** End index (exclusive) of the JSON string starting at [start], or null. */
    private fun scanString(text: String, start: Int): Int? {
        var index = start
        while (index < text.length && text[index].isWhitespace()) index++
        if (index >= text.length || text[index] != '"') return null
        index++
        while (index < text.length) {
            when (text[index]) {
                '\\' -> index += 2
                '"' -> return index + 1
                else -> index++
            }
        }
        return null
    }

    private fun skipWhitespaceAndColon(text: String, start: Int): Int? {
        var index = start
        while (index < text.length && text[index].isWhitespace()) index++
        if (index >= text.length || text[index] != ':') return null
        index++
        while (index < text.length && text[index].isWhitespace()) index++
        return index
    }

    /** End index (exclusive) of the JSON value starting at [start], or null. */
    private fun scanValue(text: String, start: Int): Int? {
        if (start >= text.length) return null
        return when (text[start]) {
            '"' -> scanString(text, start)
            '{', '[' -> {
                val open = text[start]
                val close = if (open == '{') '}' else ']'
                var depth = 0
                var inString = false
                var escaped = false
                var index = start
                while (index < text.length) {
                    val char = text[index]
                    when {
                        escaped -> escaped = false
                        char == '\\' && inString -> escaped = true
                        char == '"' -> inString = !inString
                        !inString && char == open -> depth++
                        !inString && char == close -> {
                            depth--
                            if (depth == 0) return index + 1
                        }
                    }
                    index++
                }
                null
            }
            else -> {
                var index = start
                while (index < text.length && text[index] != ',') index++
                index
            }
        }
    }

    private fun unescapeJsonString(raw: String): String {
        val body = raw.trim().removeSurrounding("\"")
        val out = StringBuilder()
        var index = 0
        while (index < body.length) {
            val char = body[index]
            if (char == '\\' && index + 1 < body.length) {
                when (val next = body[index + 1]) {
                    'n' -> { out.append('\n'); index += 2 }
                    't' -> { out.append('\t'); index += 2 }
                    'r' -> { out.append('\r'); index += 2 }
                    'u' -> {
                        val hex = body.substring(index + 2, minOf(index + 6, body.length))
                        val code = hex.toIntOrNull(16)
                        if (code != null && hex.length == 4) {
                            out.append(code.toChar()); index += 6
                        } else {
                            out.append(next); index += 2
                        }
                    }
                    else -> { out.append(next); index += 2 }
                }
            } else {
                out.append(char); index++
            }
        }
        return out.toString()
    }
}

/**
 * Executes the stage-1 read-only tools inside one project workspace.
 * Every path is canonicalized and must stay inside the workspace; results
 * are size-capped so a small local context window is never flooded.
 * Memory tools delegate to the existing agent-memory store via callbacks.
 */
class LocalToolExecutor(
    private val workspace: File,
    private val memorySearch: (query: String) -> String,
    private val memorySave: (text: String, scope: String) -> String,
    private val reminderSet: (text: String, at: String, inMinutes: Long, repeat: String) -> String =
        { _, _, _, _ -> "Reminders are unavailable." },
    private val reminderList: () -> String = { "Reminders are unavailable." },
    private val reminderCancel: (id: String) -> String = { "Reminders are unavailable." },
) {
    fun execute(call: LocalToolCall): String = runCatching {
        when (call.name) {
            "list_files" -> listFiles(call.args["path"].orEmpty())
            "read_file" -> readFile(call.args["path"].orEmpty())
            "search_text" -> searchText(
                call.args["query"].orEmpty(),
                call.args["path"].orEmpty(),
            )
            "memory_search" -> memorySearch(call.args["query"].orEmpty())
            "memory_save" -> memorySave(
                call.args["text"].orEmpty(),
                call.args["scope"]?.lowercase().orEmpty(),
            )
            "reminder_set" -> reminderSet(
                call.args["text"].orEmpty(),
                call.args["at"].orEmpty(),
                call.args["in_minutes"]?.toLongOrNull() ?: 0L,
                call.args["repeat"]?.lowercase().orEmpty(),
            )
            "reminder_list" -> reminderList()
            "reminder_cancel" -> reminderCancel(call.args["id"].orEmpty())
            else -> "Unknown tool: ${call.name}"
        }
    }.getOrElse { error -> "Tool error: ${error.message ?: "failed"}" }
        .take(MAX_RESULT_CHARS)

    private fun resolveInside(relative: String): File? {
        val root = workspace.canonicalFile
        val target = File(root, relative.trim().trimStart('/')).canonicalFile
        return target.takeIf { it.path == root.path || it.path.startsWith(root.path + File.separator) }
    }

    private fun listFiles(relative: String): String {
        val dir = resolveInside(relative) ?: return "Path is outside the project."
        if (!dir.isDirectory) return "Not a folder: ${relative.ifBlank { "." }}"
        val entries = dir.listFiles().orEmpty()
            .filterNot { it.name in SKIPPED_DIRS }
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            .take(MAX_LIST_ENTRIES)
        if (entries.isEmpty()) return "(empty folder)"
        return entries.joinToString("\n") { entry ->
            if (entry.isDirectory) "${entry.name}/" else "${entry.name} (${entry.length()} bytes)"
        }
    }

    private fun readFile(relative: String): String {
        if (relative.isBlank()) return "read_file needs a path."
        val file = resolveInside(relative) ?: return "Path is outside the project."
        if (!file.isFile) return "File not found: $relative"
        if (file.length() > MAX_FILE_BYTES) {
            return "File too large to read (${file.length()} bytes): $relative"
        }
        val bytes = file.readBytes()
        if (bytes.any { it == 0.toByte() }) return "Binary file, cannot read as text: $relative"
        val text = bytes.toString(Charsets.UTF_8)
        return if (text.length > MAX_READ_CHARS) {
            text.take(MAX_READ_CHARS) + "\n... (truncated, ${text.length} chars total)"
        } else {
            text
        }
    }

    private fun searchText(query: String, relative: String): String {
        if (query.isBlank()) return "search_text needs a query."
        val root = resolveInside(relative) ?: return "Path is outside the project."
        if (!root.exists()) return "Path not found: ${relative.ifBlank { "." }}"
        val hits = mutableListOf<String>()
        val files = if (root.isFile) listOf(root) else {
            root.walkTopDown()
                .onEnter { dir -> dir == root || dir.name !in SKIPPED_DIRS }
                .filter { it.isFile && it.length() <= MAX_FILE_BYTES }
                .take(MAX_SEARCH_FILES)
                .toList()
        }
        for (file in files) {
            if (hits.size >= MAX_SEARCH_HITS) break
            val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrNull() ?: continue
            lines.forEachIndexed { index, line ->
                if (hits.size < MAX_SEARCH_HITS && line.contains(query, ignoreCase = true)) {
                    val rel = file.relativeTo(workspace.canonicalFile).invariantSeparatorsPath
                    hits += "$rel:${index + 1}: ${line.trim().take(200)}"
                }
            }
        }
        return if (hits.isEmpty()) "No matches for \"$query\"." else hits.joinToString("\n")
    }

    companion object {
        const val MAX_RESULT_CHARS = 8_000
        private const val MAX_READ_CHARS = 8_000
        private const val MAX_FILE_BYTES = 512_000L
        private const val MAX_LIST_ENTRIES = 200
        private const val MAX_SEARCH_FILES = 500
        private const val MAX_SEARCH_HITS = 50
        private val SKIPPED_DIRS = setOf(
            ".git", "node_modules", ".gradle", "build", ".idea", "__pycache__",
        )
    }
}
