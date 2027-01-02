package com.jarves.mh.runtime

import android.content.Context
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Long-term agent memory: durable facts, preferences, and decisions the
 * agents save explicitly and read back in later conversations.
 *
 * Entries live only in the app's internal storage on the user's phone
 * (filesDir/agent-memory/memories.json). Nothing is bundled in the APK or
 * committed to the repository. There is a global scope shared by every
 * project and a per-project scope keyed by project id.
 */
internal enum class MemoryScope { GLOBAL, PROJECT }

internal data class MemoryEntry(
    val id: String,
    val scope: MemoryScope,
    /** Project id for [MemoryScope.PROJECT] entries, empty for global ones. */
    val projectId: String,
    val text: String,
    val createdAtMillis: Long,
    val updatedAtMillis: Long,
    /** "agent" when saved through the memory tools, "user" from the UI. */
    val source: String,
)

internal class AgentMemoryStore(private val file: File) {
    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, "agent-memory/memories.json"),
    )

    fun list(): List<MemoryEntry> = synchronized(lock) { load() }

    /** Entries visible from a project: global plus that project's own. */
    fun visible(projectId: String?): List<MemoryEntry> =
        list().filter { it.scope == MemoryScope.GLOBAL || it.projectId == projectId }

    fun add(scope: MemoryScope, projectId: String?, text: String, source: String): MemoryEntry {
        val cleaned = validateMemoryText(text)
        val now = System.currentTimeMillis()
        val entry = MemoryEntry(
            id = UUID.randomUUID().toString(),
            scope = scope,
            projectId = if (scope == MemoryScope.PROJECT) projectId.orEmpty() else "",
            text = cleaned,
            createdAtMillis = now,
            updatedAtMillis = now,
            source = source,
        )
        require(scope == MemoryScope.GLOBAL || entry.projectId.isNotBlank()) {
            "Project memory needs an active project."
        }
        synchronized(lock) {
            val entries = load().toMutableList()
            // Saving the same fact twice updates its timestamp instead of duplicating it.
            val duplicate = entries.indexOfFirst {
                it.scope == entry.scope && it.projectId == entry.projectId &&
                    it.text.equals(entry.text, ignoreCase = true)
            }
            if (duplicate >= 0) {
                entries[duplicate] = entries[duplicate].copy(updatedAtMillis = now)
                save(entries)
                return entries[duplicate]
            }
            entries += entry
            save(trim(entries))
        }
        return entry
    }

    fun update(id: String, text: String): MemoryEntry {
        val cleaned = validateMemoryText(text)
        synchronized(lock) {
            val entries = load().toMutableList()
            val index = entries.indexOfFirst { it.id == id }
            require(index >= 0) { "That memory no longer exists." }
            entries[index] = entries[index].copy(
                text = cleaned,
                updatedAtMillis = System.currentTimeMillis(),
            )
            save(entries)
            return entries[index]
        }
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val entries = load()
        val remaining = entries.filterNot { it.id == id }
        if (remaining.size == entries.size) return@synchronized false
        save(remaining)
        true
    }

    fun search(query: String, projectId: String?, limit: Int = DEFAULT_SEARCH_LIMIT): List<MemoryEntry> =
        searchMemories(visible(projectId), query, limit)

    /**
     * Compact digest injected into a new conversation: global entries first,
     * then the active project's, newest first within each scope, capped by
     * characters so memory never eats the context window.
     */
    fun summaryForPrompt(projectId: String?, maxChars: Int = DEFAULT_SUMMARY_CHARS): String =
        summarizeMemories(visible(projectId), maxChars)

    private fun load(): List<MemoryEntry> {
        if (!file.isFile) return emptyList()
        val raw = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return runCatching { decodeMemories(raw) }.getOrDefault(emptyList())
    }

    private fun save(entries: List<MemoryEntry>) {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, file.name + ".tmp")
        temporary.writeText(encodeMemories(entries))
        if (!temporary.renameTo(file)) {
            file.writeText(encodeMemories(entries))
            temporary.delete()
        }
    }

    /** Keeps the store bounded: oldest entries go first, per scope bucket. */
    private fun trim(entries: List<MemoryEntry>): List<MemoryEntry> {
        if (entries.size <= MAX_ENTRIES) return entries
        return entries.sortedByDescending { it.updatedAtMillis }.take(MAX_ENTRIES)
    }

    companion object {
        private val lock = Any()
        internal const val MAX_ENTRIES = 500
        internal const val MAX_TEXT_CHARS = 1_000
        internal const val DEFAULT_SEARCH_LIMIT = 10
        internal const val DEFAULT_SUMMARY_CHARS = 2_000
    }
}

internal data class ExplicitMemoryRequest(val text: String, val scope: MemoryScope)

private val explicitMemoryPattern = Regex(
    """(?is)^\s*(?:tolong\s+|please\s+)?(?:ingat|inget|catat|simpan|remember|note|save)(?:\s+(?:ya|bro|dong|ini|this|that))?\s*(?:[:,-]\s*|\s+)(.+)$""",
)

/**
 * Deterministic safety net for explicit "remember this" requests.
 *
 * Models sometimes acknowledge such a request without calling memory_save.
 * Only a clear imperative at the start of the message is captured, so
 * questions like "do you remember ...?" and ordinary statements are left
 * to the agent's judgement. The captured text is the user's own wording
 * after the imperative; credential validation still runs in the store.
 */
internal fun parseExplicitMemoryRequest(request: String): ExplicitMemoryRequest? {
    val trimmed = request.trim()
    if (trimmed.endsWith("?")) return null
    val match = explicitMemoryPattern.matchEntire(trimmed) ?: return null
    var text = match.groupValues[1].trim()
        .removePrefix("bahwa ").removePrefix("that ")
        .trim().trimEnd('.', '!')
    // "simpan ini: <isi>" / "catat ini, <isi>" leave a leading marker behind.
    text = text.replace(Regex("""(?i)^(?:ini|this)\s*[:,.-]?\s+"""), "").trim()
    if (text.length < 8 || text.length > AgentMemoryStore.MAX_TEXT_CHARS) return null
    if (looksLikeCredential(text)) return null
    val lower = text.lowercase()
    val scope = when {
        listOf("di proyek ini", "proyek ini", "this project").any { it in lower } ->
            MemoryScope.PROJECT
        listOf(
            "semua proyek", "global", "selalu", "jangan pernah", "gua suka",
            "saya suka", "aku suka", "prefer", "always", "never",
        ).any { it in lower } -> MemoryScope.GLOBAL
        else -> MemoryScope.PROJECT
    }
    return ExplicitMemoryRequest(text.replaceFirstChar { it.uppercaseChar() }, scope)
}

internal fun encodeMemories(entries: List<MemoryEntry>): String = JSONArray(entries.map {
    JSONObject()
        .put("id", it.id)
        .put("scope", it.scope.name.lowercase())
        .put("projectId", it.projectId)
        .put("text", it.text)
        .put("createdAtMillis", it.createdAtMillis)
        .put("updatedAtMillis", it.updatedAtMillis)
        .put("source", it.source)
}).toString()

internal fun decodeMemories(json: String): List<MemoryEntry> {
    val items = JSONArray(json)
    return (0 until items.length()).mapNotNull { index ->
        val item = items.optJSONObject(index) ?: return@mapNotNull null
        val text = item.optString("text").trim()
        if (text.isEmpty()) return@mapNotNull null
        MemoryEntry(
            id = item.optString("id").ifBlank { UUID.randomUUID().toString() },
            scope = if (item.optString("scope") == "project") MemoryScope.PROJECT else MemoryScope.GLOBAL,
            projectId = item.optString("projectId"),
            text = text,
            createdAtMillis = item.optLong("createdAtMillis"),
            updatedAtMillis = item.optLong("updatedAtMillis"),
            source = item.optString("source").ifBlank { "agent" },
        )
    }
}

/**
 * Validates memory text before it is stored. Credentials are refused:
 * memory is injected into prompts and shown in the UI, so secrets must
 * never land here. Throws IllegalArgumentException with a user-facing
 * reason when the text is not storable.
 */
internal fun validateMemoryText(raw: String): String {
    val text = raw.trim().replace(Regex("\\s+"), " ")
    require(text.isNotEmpty()) { "Memory text is empty." }
    require(text.length <= AgentMemoryStore.MAX_TEXT_CHARS) {
        "Memory text is too long; keep each memory under ${AgentMemoryStore.MAX_TEXT_CHARS} characters."
    }
    require(!looksLikeCredential(text)) {
        "Refused: that looks like an API key, password, or token. " +
            "Credentials must never be stored in agent memory."
    }
    return text
}

private val credentialPatterns = listOf(
    // Well-known key prefixes.
    Regex("""(?i)\b(sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|xox[baprs]-[A-Za-z0-9-]{10,}|AKIA[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{20,}|nvapi-[A-Za-z0-9_-]{16,}|hf_[A-Za-z0-9]{20,}|glpat-[A-Za-z0-9_-]{16,})\b"""),
    // Bearer tokens and private key blocks.
    Regex("""(?i)\bbearer\s+[A-Za-z0-9._-]{16,}"""),
    Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----"""),
    // Assignments like api_key = ..., password: ..., token=...
    Regex("""(?i)\b(api[_-]?key|access[_-]?token|auth[_-]?token|secret|password|passwd|private[_-]?key)\b\s*[:=]\s*\S{6,}"""),
    // A bare long hex/base64 blob with no spaces reads as a secret, not a fact.
    Regex("""\b[A-Fa-f0-9]{40,}\b"""),
    Regex("""\b[A-Za-z0-9+/=_-]{48,}\b"""),
)

internal fun looksLikeCredential(text: String): Boolean {
    // URLs are facts, not secrets; keep long links out of the blob checks.
    val withoutUrls = text.replace(Regex("""https?://\S+"""), " ")
    return credentialPatterns.any { it.containsMatchIn(withoutUrls) }
}

/**
 * Keyword search over visible entries. Matches score by distinct query
 * words found; ties break toward recently updated entries. An empty query
 * returns the most recent entries, which doubles as a list operation.
 */
internal fun searchMemories(
    entries: List<MemoryEntry>,
    query: String,
    limit: Int = AgentMemoryStore.DEFAULT_SEARCH_LIMIT,
): List<MemoryEntry> {
    val capped = limit.coerceIn(1, 50)
    val words = query.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.distinct()
    if (words.isEmpty()) {
        return entries.sortedByDescending { it.updatedAtMillis }.take(capped)
    }
    return entries.mapNotNull { entry ->
        val haystack = entry.text.lowercase()
        val score = words.count { it in haystack }
        if (score == 0) null else entry to score
    }.sortedWith(
        compareByDescending<Pair<MemoryEntry, Int>> { it.second }
            .thenByDescending { it.first.updatedAtMillis },
    ).take(capped).map { it.first }
}

internal fun summarizeMemories(
    entries: List<MemoryEntry>,
    maxChars: Int = AgentMemoryStore.DEFAULT_SUMMARY_CHARS,
): String {
    if (entries.isEmpty() || maxChars <= 0) return ""
    val ordered = entries.sortedWith(
        compareBy<MemoryEntry> { if (it.scope == MemoryScope.GLOBAL) 0 else 1 }
            .thenByDescending { it.updatedAtMillis },
    )
    val lines = mutableListOf<String>()
    var used = 0
    for (entry in ordered) {
        val label = if (entry.scope == MemoryScope.GLOBAL) "global" else "project"
        val line = "- [$label] ${entry.text}"
        if (used + line.length + 1 > maxChars) continue
        lines += line
        used += line.length + 1
    }
    return lines.joinToString("\n")
}
