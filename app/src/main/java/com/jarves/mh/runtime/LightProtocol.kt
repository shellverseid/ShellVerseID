package com.jarves.mh.runtime

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure wire-format and policy helpers for the light (native) agent.
 *
 * Everything here is free of Android APIs so catalog filtering, streaming
 * parsing, heavy-task detection and path safety are unit tested. The light
 * agent speaks plain OpenAI-compatible chat completions with tool calling;
 * no PRoot, no CLI, no extra dependency.
 */
object LightProtocol {
    /** Keyless Kilo gateway. Requests go out with no Authorization header. */
    const val KILO_BASE_URL = "https://api.kilo.ai/api/gateway"
    const val KILO_DEFAULT_MODEL = "kilo-auto/free"

    /** Keyless Pollinations fallback, OpenAI-compatible chat completions. */
    const val POLLINATIONS_CHAT_URL = "https://text.pollinations.ai/openai"
    const val POLLINATIONS_MODEL = "openai-fast"

    const val MAX_TOOL_ROUNDS = 8

    data class CatalogModel(val id: String, val displayName: String)

    /**
     * Free, tool-capable models from a Kilo `/models` catalog body.
     * An entry counts only when `isFree` is true and its
     * `supported_parameters` contains "tools"; anything else would either
     * cost money or break the tool loop.
     */
    fun parseKiloCatalog(body: String): List<CatalogModel> = runCatching {
        val data = JSONObject(body).optJSONArray("data") ?: return@runCatching emptyList()
        buildList {
            for (index in 0 until data.length()) {
                val item = data.optJSONObject(index) ?: continue
                val id = item.optString("id").trim()
                if (id.isEmpty() || !item.optBoolean("isFree", false)) continue
                val params = item.optJSONArray("supported_parameters")
                val supportsTools = params != null && (0 until params.length()).any {
                    params.optString(it).equals("tools", ignoreCase = true)
                }
                if (!supportsTools) continue
                val name = item.optString("name").trim().ifBlank { id }
                add(CatalogModel(id, name))
            }
        }.distinctBy { it.id }
            .sortedWith(
                compareByDescending<CatalogModel> { it.id == KILO_DEFAULT_MODEL }
                    .thenBy { it.displayName.lowercase(Locale.ROOT) },
            )
    }.getOrDefault(emptyList())

    /** Fetches the keyless Kilo catalog. No Authorization header is sent. */
    suspend fun fetchKiloCatalog(): List<CatalogModel> = withContext(Dispatchers.IO) {
        val connection = (URL("$KILO_BASE_URL/models").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/json")
            instanceFollowRedirects = false
        }
        try {
            if (connection.responseCode !in 200..299) return@withContext emptyList()
            val body = connection.inputStream.bufferedReader().use { it.readText() }
            parseKiloCatalog(body)
        } catch (_: Exception) {
            emptyList()
        } finally {
            connection.disconnect()
        }
    }

    // ── Streaming chat completions ──────────────────────────────────────

    data class ToolCallChunk(
        val index: Int,
        val id: String?,
        val name: String?,
        val argumentsDelta: String,
    )

    data class Usage(val promptTokens: Int?, val completionTokens: Int?, val cachedTokens: Int?)

    sealed interface StreamEvent {
        data class Delta(val text: String) : StreamEvent
        data class ToolCalls(val calls: List<ToolCallChunk>) : StreamEvent
        data class UsageChunk(val usage: Usage) : StreamEvent
        data class Error(val message: String) : StreamEvent
        data object Done : StreamEvent
        data object Ignore : StreamEvent
    }

    /** One SSE line from a streaming chat completion. */
    fun parseStreamLine(line: String): StreamEvent {
        val trimmed = line.trim()
        if (!trimmed.startsWith("data:")) return StreamEvent.Ignore
        val payload = trimmed.removePrefix("data:").trim()
        if (payload.isEmpty()) return StreamEvent.Ignore
        if (payload == "[DONE]") return StreamEvent.Done
        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return StreamEvent.Ignore
        json.optJSONObject("error")?.let { error ->
            val message = error.optString("message").trim()
            return StreamEvent.Error(message.ifBlank { "Provider error" })
        }
        parseUsage(json)?.let { return StreamEvent.UsageChunk(it) }
        val choice = json.optJSONArray("choices")?.optJSONObject(0) ?: return StreamEvent.Ignore
        val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
            ?: return StreamEvent.Ignore
        val calls = delta.optJSONArray("tool_calls")
        if (calls != null && calls.length() > 0) {
            val parsed = (0 until calls.length()).mapNotNull { i ->
                val call = calls.optJSONObject(i) ?: return@mapNotNull null
                val function = call.optJSONObject("function")
                ToolCallChunk(
                    index = call.optInt("index", i),
                    id = call.optString("id").trim().takeIf(String::isNotEmpty),
                    name = function?.optString("name")?.trim()?.takeIf(String::isNotEmpty),
                    argumentsDelta = function?.optString("arguments").orEmpty(),
                )
            }
            if (parsed.isNotEmpty()) return StreamEvent.ToolCalls(parsed)
        }
        val content = delta.optString("content")
        return if (content.isEmpty()) StreamEvent.Ignore else StreamEvent.Delta(content)
    }

    /** Usage object from a completion chunk, or null when the provider sent none. */
    fun parseUsage(json: JSONObject): Usage? {
        val usage = json.optJSONObject("usage") ?: return null
        fun intField(name: String): Int? =
            if (usage.has(name) && !usage.isNull(name)) usage.optInt(name, -1).takeIf { it >= 0 } else null
        val cached = usage.optJSONObject("prompt_tokens_details")?.let { details ->
            if (details.has("cached_tokens") && !details.isNull("cached_tokens")) {
                details.optInt("cached_tokens", -1).takeIf { it >= 0 }
            } else {
                null
            }
        } ?: intField("cached_tokens")
        val parsed = Usage(intField("prompt_tokens"), intField("completion_tokens"), cached)
        return if (parsed.promptTokens == null && parsed.completionTokens == null &&
            parsed.cachedTokens == null
        ) {
            null
        } else {
            parsed
        }
    }

    /** Accumulates streamed tool-call fragments into complete calls, in index order. */
    class ToolCallAccumulator {
        private data class Partial(var id: String = "", var name: String = "", val arguments: StringBuilder = StringBuilder())

        private val partials = sortedMapOf<Int, Partial>()

        fun add(chunks: List<ToolCallChunk>) {
            for (chunk in chunks) {
                val partial = partials.getOrPut(chunk.index) { Partial() }
                chunk.id?.let { partial.id = it }
                chunk.name?.let { partial.name = it }
                partial.arguments.append(chunk.argumentsDelta)
            }
        }

        val isEmpty: Boolean get() = partials.isEmpty()

        /** Complete calls; fragments without a name are dropped as unusable. */
        fun calls(): List<LightToolCall> = partials.values
            .filter { it.name.isNotBlank() }
            .map { partial ->
                LightToolCall(
                    id = partial.id.ifBlank { "call_${partial.name}" },
                    name = partial.name,
                    argumentsJson = partial.arguments.toString().ifBlank { "{}" },
                )
            }
    }

    data class LightToolCall(val id: String, val name: String, val argumentsJson: String)

    // ── Heavy-task detection ────────────────────────────────────────────

    private val heavyMarkers = listOf(
        // Shell / terminal work the light agent cannot do.
        "jalankan perintah", "run command", "terminal", "shell", "bash",
        // Build / test / install / server.
        "build", "compile", "kompilasi", "gradle", "assemble", "jalankan tes",
        "run test", "unit test", "install", "instal", "pasang paket",
        "npm ", "pip ", "apt ", "server", "deploy", "rilis", "release",
        // Git.
        "git ", "commit", "push", "pull request", "merge", "rebase",
        // Large refactors.
        "refactor", "refaktor", "semua file", "banyak file", "seluruh proyek",
        "whole project", "all files",
    )

    private val irreversibleMarkers = listOf(
        "hapus", "delete", "remove file", "push", "deploy", "publish",
        "terbitkan", "reset --hard", "force", "timpa semua", "overwrite all",
    )

    /**
     * True when a prompt clearly needs the special agent: shell, build,
     * test, install, server, git, or a many-file refactor. Keyword based on
     * purpose — the model can also hand off itself via its tool.
     */
    fun isHeavyTask(prompt: String): Boolean {
        val text = " ${prompt.lowercase(Locale.ROOT)} "
        return heavyMarkers.any { marker ->
            if (marker.endsWith(' ')) marker in text else Regex("""\b${Regex.escape(marker)}\b""").containsMatchIn(text)
        }
    }

    /** Actions that cannot be undone; these always need approval, even in auto hand-off mode. */
    fun isIrreversible(prompt: String): Boolean {
        val text = prompt.lowercase(Locale.ROOT)
        return irreversibleMarkers.any { it in text }
    }

    // ── Workspace path safety ───────────────────────────────────────────

    /**
     * Resolves [relative] inside [root], or null when it escapes the
     * workspace (path traversal, absolute paths, or a symlink pointing out).
     * The canonical target must stay under the canonical root.
     */
    fun resolveWorkspacePath(root: File, relative: String): File? {
        val clean = relative.trim().replace('\\', '/')
        if (clean.isEmpty() || clean == ".") return root.canonicalFile
        if (clean.startsWith("/") || clean.startsWith("~")) return null
        val rootCanonical = root.canonicalFile
        val target = File(rootCanonical, clean)
        // Canonicalizing resolves ".." and symlinks for the existing part;
        // for a not-yet-existing file the parent chain still canonicalizes.
        val canonical = runCatching { target.canonicalFile }.getOrNull() ?: return null
        val rootPath = rootCanonical.toPath()
        return if (canonical.toPath() == rootPath || canonical.toPath().startsWith(rootPath)) {
            canonical
        } else {
            null
        }
    }

    /** True for hosts the web-fetch tool must never touch (SSRF guard). */
    fun isBlockedFetchHost(host: String): Boolean {
        val clean = host.trim().lowercase(Locale.ROOT).trim('[', ']')
        if (clean.isEmpty() || clean == "localhost" || clean.endsWith(".local")) return true
        val parts = clean.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            return a == 10 || a == 127 || a == 0 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 169 && b == 254)
        }
        return clean == "::1" || clean.startsWith("fe80:") || clean.startsWith("fc") && ':' in clean
    }

    /** Compact unified-diff style preview for the approval card. */
    fun diffPreview(path: String, before: String?, after: String, maxLines: Int = 60): String {
        val beforeLines = before?.lines().orEmpty()
        val afterLines = after.lines()
        val out = StringBuilder()
        out.append("--- ").append(path).append('\n')
        out.append("+++ ").append(path).append('\n')
        if (before == null) {
            afterLines.take(maxLines).forEach { out.append("+ ").append(it).append('\n') }
            if (afterLines.size > maxLines) out.append("… ${afterLines.size - maxLines} baris lagi\n")
            return out.toString().trimEnd()
        }
        // Common prefix/suffix trim keeps the preview honest and short
        // without a full LCS table on the approval path.
        var start = 0
        while (start < beforeLines.size && start < afterLines.size &&
            beforeLines[start] == afterLines[start]
        ) {
            start++
        }
        var beforeEnd = beforeLines.lastIndex
        var afterEnd = afterLines.lastIndex
        while (beforeEnd >= start && afterEnd >= start &&
            beforeLines[beforeEnd] == afterLines[afterEnd]
        ) {
            beforeEnd--
            afterEnd--
        }
        val contextFrom = maxOf(0, start - 2)
        for (i in contextFrom until start) out.append("  ").append(beforeLines[i]).append('\n')
        var shown = 0
        for (i in start..beforeEnd) {
            if (shown++ >= maxLines) break
            out.append("- ").append(beforeLines[i]).append('\n')
        }
        for (i in start..afterEnd) {
            if (shown++ >= maxLines) break
            out.append("+ ").append(afterLines[i]).append('\n')
        }
        val hidden = (beforeEnd - start + 1) + (afterEnd - start + 1) - shown
        if (hidden > 0) out.append("… $hidden baris lagi\n")
        val contextTo = minOf(beforeLines.lastIndex, beforeEnd + 2)
        for (i in beforeEnd + 1..contextTo) out.append("  ").append(beforeLines[i]).append('\n')
        return out.toString().trimEnd()
    }
}
