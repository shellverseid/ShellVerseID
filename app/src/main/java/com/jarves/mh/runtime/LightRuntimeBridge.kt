package com.jarves.mh.runtime

import android.content.Context
import com.jarves.mh.R
import com.jarves.mh.model.ChangeItem
import com.jarves.mh.model.ChatMessage
import com.jarves.mh.model.ProjectKind
import com.jarves.mh.model.ProviderProfile
import com.jarves.mh.model.RiskLevel
import com.jarves.mh.model.RuntimeEvent
import com.jarves.mh.model.ToolRequest
import com.jarves.mh.ui.AppStrings
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Endpoint the light agent talks to for one turn, resolved by the ViewModel. */
data class LightEndpoint(
    /** Full chat-completions URL. */
    val chatUrl: String,
    val model: String,
    /** Null for the keyless free sources: no Authorization header is sent. */
    val apiKey: String? = null,
    val label: String,
)

/** Everything one light turn needs; built fresh by the ViewModel per prompt. */
data class LightTurnConfig(
    val primary: LightEndpoint,
    /** Tried once when the primary fails before producing anything (Kilo → Pollinations). */
    val fallback: LightEndpoint? = null,
    /** True when hand-off to the special agent needs no approval card. */
    val handoffAuto: Boolean = false,
    /** Display name of the hand-off target, e.g. "OpenCode". */
    val handoffTargetTitle: String = "OpenCode",
)

/**
 * The light agent: a native Kotlin engine speaking OpenAI-compatible chat
 * completions with tool calling, straight from the app process. No PRoot,
 * no Linux bundle, no shell, no delete tool. File tools are confined to the
 * active project workspace, writes go through the existing approval card,
 * and heavy work is handed to the selected special agent through
 * [onHandoff] so the result lands back in the same chat and workspace.
 */
class LightRuntimeBridge(
    context: Context,
    /** Resolved per turn by the ViewModel (provider, model, hand-off prefs). */
    private val configProvider: () -> LightTurnConfig,
    /** Called when the model hands the task to the special agent; summary rides along. */
    private val onHandoff: (summary: String) -> Unit,
) : RuntimeBridge {
    private val appContext = context.applicationContext
    private val checkpoints = WorkspaceCheckpoints(appContext.filesDir, appContext)
    private val memoryStore = AgentMemoryStore(appContext)

    private val eventFlow = MutableSharedFlow<RuntimeEvent>(extraBufferCapacity = 256)
    override val events: SharedFlow<RuntimeEvent> = eventFlow

    @Volatile private var activeSessionId: String? = null
    @Volatile private var activeConnection: HttpURLConnection? = null
    @Volatile private var stopRequested = false
    private val pendingApprovals = ConcurrentHashMap<String, CompletableDeferred<ApprovalDecision>>()

    private enum class ApprovalDecision { ONCE, ALWAYS, REJECT }

    private fun text(id: Int, vararg args: Any): String = AppStrings.get(appContext, id, *args)

    /** Same workspace root mapping as the special agents, so hand-off shares the folder. */
    fun configureProjectRoot(projectId: String, rootPath: String) {
        checkpoints.configureProjectRoot(projectId, rootPath)
    }

    override suspend fun startSession(
        projectId: String,
        projectSlug: String,
        projectKind: ProjectKind,
        prompt: String,
        conversationHistory: List<ChatMessage>,
        provider: ProviderProfile,
        selectedSkill: String?,
    ): String {
        val sessionId = UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        activeSessionId = sessionId
        stopRequested = false
        val alwaysAllowed = mutableSetOf<String>()
        val changedPaths = linkedSetOf<String>()
        val config = configProvider()
        eventFlow.emit(RuntimeEvent.SessionStarted(sessionId))
        try {
            val workspace = checkpoints.ensureWorkspace(projectId)
            checkpoints.createCheckpoint(projectId, workspace)
            saveExplicitMemory(projectId, prompt, sessionId)
            val messages = buildMessages(projectId, projectSlug, prompt, conversationHistory)
            var usage = LightProtocol.Usage(null, null, null)
            try {
                usage = runTurn(sessionId, projectId, workspace, config.primary, config, messages, alwaysAllowed, changedPaths)
            } catch (failure: LightTurnFailure) {
                val fallback = config.fallback
                if (fallback == null || failure.progressMade || stopRequested) throw failure
                eventFlow.emit(
                    RuntimeEvent.RuntimeLog(
                        sessionId,
                        text(R.string.light_fallback_title),
                        text(R.string.light_fallback_log, config.primary.label, fallback.label),
                    ),
                )
                usage = runTurn(
                    sessionId, projectId, workspace, fallback, config,
                    buildMessages(projectId, projectSlug, prompt, conversationHistory),
                    alwaysAllowed, changedPaths,
                )
            }
            if (changedPaths.isNotEmpty()) {
                checkpoints.saveChangedPaths(projectId, changedPaths.toList())
                eventFlow.emit(
                    RuntimeEvent.FilesChanged(
                        sessionId,
                        checkpoints.buildChangeDetails(projectId, workspace, changedPaths.toList()),
                    ),
                )
            }
            eventFlow.emit(
                RuntimeEvent.UsageSummary(
                    sessionId = sessionId,
                    elapsedMillis = System.currentTimeMillis() - startedAt,
                    promptTokens = usage.promptTokens,
                    completionTokens = usage.completionTokens,
                    cachedTokens = usage.cachedTokens,
                ),
            )
            eventFlow.emit(RuntimeEvent.SessionCompleted(sessionId))
        } catch (cancelled: CancellationException) {
            eventFlow.emit(RuntimeEvent.SessionFailed(sessionId, text(R.string.light_stopped)))
            throw cancelled
        } catch (failure: Exception) {
            val message = when {
                stopRequested -> text(R.string.light_stopped)
                failure is LightTurnFailure -> failure.message.orEmpty()
                else -> failure.message?.takeIf(String::isNotBlank) ?: text(R.string.light_failed)
            }
            eventFlow.emit(RuntimeEvent.SessionFailed(sessionId, message))
        } finally {
            if (activeSessionId == sessionId) activeSessionId = null
            activeConnection = null
        }
        return sessionId
    }

    private class LightTurnFailure(message: String, val progressMade: Boolean) : Exception(message)

    /**
     * One provider's full turn: stream, run tool calls, repeat up to
     * [LightProtocol.MAX_TOOL_ROUNDS] rounds. Returns summed provider usage.
     */
    private suspend fun runTurn(
        sessionId: String,
        projectId: String,
        workspace: File,
        endpoint: LightEndpoint,
        config: LightTurnConfig,
        messages: MutableList<JSONObject>,
        alwaysAllowed: MutableSet<String>,
        changedPaths: MutableSet<String>,
    ): LightProtocol.Usage {
        var promptTokens: Int? = null
        var completionTokens: Int? = null
        var cachedTokens: Int? = null
        var progressMade = false
        repeat(LightProtocol.MAX_TOOL_ROUNDS + 1) { round ->
            currentCoroutineContext().ensureActive()
            if (stopRequested) throw LightTurnFailure(text(R.string.light_stopped), progressMade)
            val result = streamCompletion(sessionId, endpoint, messages)
            result.usage?.let { usage ->
                usage.promptTokens?.let { promptTokens = (promptTokens ?: 0) + it }
                usage.completionTokens?.let { completionTokens = (completionTokens ?: 0) + it }
                usage.cachedTokens?.let { cachedTokens = (cachedTokens ?: 0) + it }
            }
            if (result.text.isNotEmpty() || result.calls.isNotEmpty()) progressMade = true
            if (result.calls.isEmpty()) {
                return LightProtocol.Usage(promptTokens, completionTokens, cachedTokens)
            }
            if (round == LightProtocol.MAX_TOOL_ROUNDS) {
                eventFlow.emit(RuntimeEvent.AssistantDelta(sessionId, "\n" + text(R.string.light_tool_limit)))
                return LightProtocol.Usage(promptTokens, completionTokens, cachedTokens)
            }
            messages += assistantToolMessage(result)
            for (call in result.calls) {
                eventFlow.emit(RuntimeEvent.ToolStarted(sessionId, call.name, toolDetail(call)))
                val output = executeTool(
                    sessionId, projectId, workspace, config, call, alwaysAllowed, changedPaths,
                )
                eventFlow.emit(RuntimeEvent.ToolCompleted(sessionId, call.name, output.take(240)))
                messages += JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", call.id)
                    .put("content", output)
            }
        }
        return LightProtocol.Usage(promptTokens, completionTokens, cachedTokens)
    }

    private data class CompletionResult(
        val text: String,
        val calls: List<LightProtocol.LightToolCall>,
        val usage: LightProtocol.Usage?,
    )

    /** Streams one completion, forwarding text deltas as they arrive. */
    private suspend fun streamCompletion(
        sessionId: String,
        endpoint: LightEndpoint,
        messages: List<JSONObject>,
    ): CompletionResult = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("model", endpoint.model)
            .put("stream", true)
            .put("stream_options", JSONObject().put("include_usage", true))
            .put("messages", JSONArray(messages))
            .put("tools", toolDefinitions())
            .toString()
        val connection = (URL(endpoint.chatUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 120_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "text/event-stream")
            // Keyless free sources must not carry an Authorization header.
            endpoint.apiKey?.takeIf(String::isNotBlank)?.let {
                setRequestProperty("Authorization", "Bearer $it")
            }
            instanceFollowRedirects = false
        }
        activeConnection = connection
        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val detail = runCatching {
                    connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                }.getOrDefault("")
                throw LightTurnFailure(providerErrorMessage(code, detail), progressMade = false)
            }
            val contentType = connection.contentType.orEmpty()
            if (!contentType.contains("event-stream", ignoreCase = true)) {
                // Some gateways answer with one JSON body instead of SSE.
                val raw = connection.inputStream.bufferedReader().use { it.readText() }
                return@withContext parseJsonCompletion(sessionId, raw)
            }
            val text = StringBuilder()
            val accumulator = LightProtocol.ToolCallAccumulator()
            var usage: LightProtocol.Usage? = null
            connection.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (stopRequested) break
                    when (val event = LightProtocol.parseStreamLine(line)) {
                        is LightProtocol.StreamEvent.Delta -> {
                            text.append(event.text)
                            eventFlow.tryEmit(RuntimeEvent.AssistantDelta(sessionId, event.text))
                        }
                        is LightProtocol.StreamEvent.ToolCalls -> accumulator.add(event.calls)
                        is LightProtocol.StreamEvent.UsageChunk -> usage = event.usage
                        is LightProtocol.StreamEvent.Error ->
                            throw LightTurnFailure(event.message, progressMade = text.isNotEmpty())
                        LightProtocol.StreamEvent.Done -> return@useLines
                        LightProtocol.StreamEvent.Ignore -> Unit
                    }
                }
            }
            CompletionResult(text.toString(), accumulator.calls(), usage)
        } catch (failure: LightTurnFailure) {
            throw failure
        } catch (failure: Exception) {
            if (stopRequested) throw LightTurnFailure(text(R.string.light_stopped), progressMade = true)
            throw LightTurnFailure(
                failure.message?.takeIf(String::isNotBlank) ?: text(R.string.light_failed),
                progressMade = false,
            )
        } finally {
            if (activeConnection === connection) activeConnection = null
            connection.disconnect()
        }
    }

    private fun parseJsonCompletion(sessionId: String, raw: String): CompletionResult {
        val json = runCatching { JSONObject(raw) }.getOrNull()
            ?: throw LightTurnFailure(text(R.string.light_failed), progressMade = false)
        json.optJSONObject("error")?.let { error ->
            throw LightTurnFailure(
                error.optString("message").ifBlank { text(R.string.light_failed) },
                progressMade = false,
            )
        }
        val message = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?: throw LightTurnFailure(text(R.string.light_failed), progressMade = false)
        val content = message.optString("content")
        if (content.isNotEmpty()) {
            eventFlow.tryEmit(RuntimeEvent.AssistantDelta(sessionId, content))
        }
        val calls = message.optJSONArray("tool_calls")?.let { array ->
            (0 until array.length()).mapNotNull { i ->
                val call = array.optJSONObject(i) ?: return@mapNotNull null
                val function = call.optJSONObject("function") ?: return@mapNotNull null
                val name = function.optString("name").trim()
                if (name.isEmpty()) return@mapNotNull null
                LightProtocol.LightToolCall(
                    id = call.optString("id").ifBlank { "call_$name" },
                    name = name,
                    argumentsJson = function.optString("arguments").ifBlank { "{}" },
                )
            }
        }.orEmpty()
        return CompletionResult(content, calls, LightProtocol.parseUsage(json))
    }

    private fun providerErrorMessage(code: Int, detail: String): String {
        val parsed = runCatching {
            JSONObject(detail).optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault("")
        return when {
            code == 429 -> text(R.string.light_rate_limited)
            parsed.isNotBlank() -> text(R.string.light_provider_error, code, parsed.take(300))
            else -> text(R.string.light_provider_error, code, detail.trim().take(300).ifBlank { "-" })
        }
    }

    private fun assistantToolMessage(result: CompletionResult): JSONObject {
        val calls = JSONArray()
        for (call in result.calls) {
            calls.put(
                JSONObject()
                    .put("id", call.id)
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject().put("name", call.name).put("arguments", call.argumentsJson),
                    ),
            )
        }
        return JSONObject()
            .put("role", "assistant")
            .put("content", result.text.ifEmpty { JSONObject.NULL })
            .put("tool_calls", calls)
    }

    // ── Prompt ──────────────────────────────────────────────────────────

    private fun buildMessages(
        projectId: String,
        projectName: String,
        prompt: String,
        history: List<ChatMessage>,
    ): MutableList<JSONObject> {
        val memory = runCatching { memoryStore.summaryForPrompt(projectId) }.getOrDefault("")
        val system = buildString {
            append(text(R.string.light_system_prompt, projectName))
            if (memory.isNotBlank()) {
                append("\n\n").append(text(R.string.light_memory_heading)).append('\n').append(memory)
            }
        }
        val messages = mutableListOf(JSONObject().put("role", "system").put("content", system))
        // Recent turns only, so a long chat cannot blow up the free quota.
        // The last user turn is the current prompt, appended below.
        val prior = history.dropLastWhile { it.fromUser }.takeLast(12)
        for (message in prior) {
            if (message.text.isBlank()) continue
            messages += JSONObject()
                .put("role", if (message.fromUser) "user" else "assistant")
                .put("content", message.text.take(4_000))
        }
        val attachmentNames = history.lastOrNull { it.fromUser }?.attachments
            ?.map { it.displayName }?.filter(String::isNotBlank).orEmpty()
        val user = buildString {
            append(prompt)
            if (attachmentNames.isNotEmpty()) {
                append("\n\n").append(
                    text(R.string.light_attachments_note, attachmentNames.joinToString(", ")),
                )
            }
        }
        messages += JSONObject().put("role", "user").put("content", user)
        return messages
    }

    private fun saveExplicitMemory(projectId: String, prompt: String, sessionId: String) {
        val request = parseExplicitMemoryRequest(prompt) ?: return
        runCatching {
            memoryStore.add(request.scope, projectId, request.text, source = "agent")
        }.onSuccess {
            eventFlow.tryEmit(
                RuntimeEvent.RuntimeLog(
                    sessionId,
                    text(R.string.light_memory_saved_title),
                    text(R.string.light_memory_saved),
                ),
            )
        }
    }

    // ── Tools ───────────────────────────────────────────────────────────

    private fun toolDefinitions(): JSONArray {
        fun tool(name: String, description: String, properties: JSONObject, required: List<String>): JSONObject =
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", name)
                        .put("description", description)
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put("properties", properties)
                                .put("required", JSONArray(required)),
                        ),
                )
        fun stringProp(description: String) =
            JSONObject().put("type", "string").put("description", description)
        return JSONArray()
            .put(
                tool(
                    "daftar_file",
                    "List files in the project workspace (relative path, '.' for root).",
                    JSONObject().put("path", stringProp("Relative directory, default '.'")),
                    emptyList(),
                ),
            )
            .put(
                tool(
                    "baca_file",
                    "Read a text file from the project workspace.",
                    JSONObject().put("path", stringProp("Relative file path")),
                    listOf("path"),
                ),
            )
            .put(
                tool(
                    "tulis_file",
                    "Create or overwrite a text file in the workspace. Needs user approval.",
                    JSONObject()
                        .put("path", stringProp("Relative file path"))
                        .put("isi", stringProp("Full new file content")),
                    listOf("path", "isi"),
                ),
            )
            .put(
                tool(
                    "edit_file",
                    "Replace one exact occurrence of text in a workspace file. Needs user approval.",
                    JSONObject()
                        .put("path", stringProp("Relative file path"))
                        .put("cari", stringProp("Exact text to replace (must occur once)"))
                        .put("ganti", stringProp("Replacement text")),
                    listOf("path", "cari", "ganti"),
                ),
            )
            .put(
                tool(
                    "cari_teks",
                    "Search text across workspace files.",
                    JSONObject().put("query", stringProp("Text to search for")),
                    listOf("query"),
                ),
            )
            .put(
                tool(
                    "ingatan_cari",
                    "Search saved long-term memory (global and this project).",
                    JSONObject().put("query", stringProp("Search keywords")),
                    listOf("query"),
                ),
            )
            .put(
                tool(
                    "ingatan_simpan",
                    "Save a durable fact/preference to long-term memory. Never save secrets.",
                    JSONObject()
                        .put("teks", stringProp("The fact to remember"))
                        .put("scope", stringProp("'global' or 'project', default 'project'")),
                    listOf("teks"),
                ),
            )
            .put(
                tool(
                    "ambil_url",
                    "Fetch one public https URL as text. Needs user approval.",
                    JSONObject().put("url", stringProp("https URL to fetch")),
                    listOf("url"),
                ),
            )
            .put(
                tool(
                    "serahkan_ke_agen_khusus",
                    "Hand this task to the special agent (shell/build/git/install/test/server/" +
                        "many-file refactor). Provide a concise summary of goal and progress.",
                    JSONObject()
                        .put("ringkasan", stringProp("Task summary for the special agent"))
                        .put("alasan", stringProp("Why this needs the special agent")),
                    listOf("ringkasan"),
                ),
            )
    }

    /** Short human detail for the live work list, e.g. the path being read. */
    private fun toolDetail(call: LightProtocol.LightToolCall): String {
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrDefault(JSONObject())
        return listOf("path", "url", "query", "ringkasan")
            .firstNotNullOfOrNull { key -> args.optString(key).trim().takeIf(String::isNotEmpty) }
            ?.take(120)
            .orEmpty()
    }

    private suspend fun executeTool(
        sessionId: String,
        projectId: String,
        workspace: File,
        config: LightTurnConfig,
        call: LightProtocol.LightToolCall,
        alwaysAllowed: MutableSet<String>,
        changedPaths: MutableSet<String>,
    ): String {
        val args = runCatching { JSONObject(call.argumentsJson) }.getOrDefault(JSONObject())
        return try {
            withContext(Dispatchers.IO) {
                when (call.name) {
                    "daftar_file" -> listFiles(workspace, args.optString("path", "."))
                    "baca_file" -> readFile(workspace, args.optString("path"))
                    "cari_teks" -> searchText(workspace, args.optString("query"))
                    "ingatan_cari" -> searchMemory(projectId, args.optString("query"))
                    "ingatan_simpan" -> saveMemory(projectId, args)
                    "tulis_file" -> writeFile(
                        sessionId, workspace, args.optString("path"), args.optString("isi"),
                        alwaysAllowed, changedPaths,
                    )
                    "edit_file" -> editFile(
                        sessionId, workspace, args, alwaysAllowed, changedPaths,
                    )
                    "ambil_url" -> fetchUrl(sessionId, args.optString("url"), alwaysAllowed)
                    "serahkan_ke_agen_khusus" -> handoff(sessionId, config, args, alwaysAllowed)
                    else -> "Tool tidak dikenal: ${call.name}"
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            "Error: ${failure.message ?: failure.javaClass.simpleName}"
        }
    }

    private fun relativePath(workspace: File, file: File): String =
        file.relativeTo(workspace.canonicalFile).invariantSeparatorsPath

    private fun listFiles(workspace: File, path: String): String {
        val dir = LightProtocol.resolveWorkspacePath(workspace, path.ifBlank { "." })
            ?: return "Error: path di luar workspace ditolak."
        if (!dir.isDirectory) return "Error: bukan folder: $path"
        val entries = dir.walkTopDown()
            .maxDepth(4)
            .onEnter { it == dir || !checkpoints.isInternalRuntimePath(relativePath(workspace, it)) }
            .filter { it != dir && !checkpoints.isInternalRuntimePath(relativePath(workspace, it)) }
            .take(200)
            .map { file ->
                val rel = relativePath(workspace, file)
                if (file.isDirectory) "$rel/" else "$rel (${file.length()} B)"
            }
            .toList()
        return if (entries.isEmpty()) "(workspace kosong)" else entries.joinToString("\n")
    }

    private fun readFile(workspace: File, path: String): String {
        val file = LightProtocol.resolveWorkspacePath(workspace, path)
            ?: return "Error: path di luar workspace ditolak."
        if (!file.isFile) return "Error: file tidak ditemukan: $path"
        if (file.length() > MAX_READ_BYTES) return "Error: file terlalu besar (${file.length()} B)."
        val bytes = file.readBytes()
        if (bytes.any { it == 0.toByte() }) return "Error: file biner, tidak bisa dibaca sebagai teks."
        val content = bytes.decodeToString()
        return if (content.length > MAX_READ_CHARS) {
            content.take(MAX_READ_CHARS) + "\n… (terpotong, total ${content.length} karakter)"
        } else {
            content
        }
    }

    private fun searchText(workspace: File, query: String): String {
        if (query.isBlank()) return "Error: query kosong."
        val hits = mutableListOf<String>()
        workspace.walkTopDown()
            .onEnter { it == workspace || !checkpoints.isInternalRuntimePath(relativePath(workspace, it)) }
            .filter { it.isFile && it.length() in 1..MAX_READ_BYTES }
            .forEach { file ->
                if (hits.size >= MAX_SEARCH_HITS) return@forEach
                val rel = relativePath(workspace, file)
                if (checkpoints.isInternalRuntimePath(rel)) return@forEach
                runCatching {
                    file.readLines().forEachIndexed { index, line ->
                        if (hits.size < MAX_SEARCH_HITS && line.contains(query, ignoreCase = true)) {
                            hits += "$rel:${index + 1}: ${line.trim().take(160)}"
                        }
                    }
                }
            }
        return if (hits.isEmpty()) "Tidak ditemukan: $query" else hits.joinToString("\n")
    }

    private fun searchMemory(projectId: String, query: String): String {
        val entries = memoryStore.search(query, projectId)
        if (entries.isEmpty()) return "Tidak ada ingatan yang cocok."
        return entries.joinToString("\n") { entry ->
            "- [${if (entry.scope == MemoryScope.GLOBAL) "global" else "project"}] ${entry.text}"
        }
    }

    private fun saveMemory(projectId: String, args: JSONObject): String {
        val scope = if (args.optString("scope").equals("global", ignoreCase = true)) {
            MemoryScope.GLOBAL
        } else {
            MemoryScope.PROJECT
        }
        val entry = memoryStore.add(scope, projectId, args.optString("teks"), source = "agent")
        return "Ingatan tersimpan (${entry.scope.name.lowercase()}): ${entry.text}"
    }

    private suspend fun writeFile(
        sessionId: String,
        workspace: File,
        path: String,
        content: String,
        alwaysAllowed: MutableSet<String>,
        changedPaths: MutableSet<String>,
    ): String {
        if (path.isBlank()) return "Error: path kosong."
        val file = LightProtocol.resolveWorkspacePath(workspace, path)
            ?: return "Error: path di luar workspace ditolak."
        if (file.isDirectory) return "Error: path adalah folder: $path"
        val before = if (file.isFile) runCatching { file.readText() }.getOrNull() else null
        val approved = requestApproval(
            sessionId = sessionId,
            toolName = "tulis_file",
            explanation = text(
                if (before == null) R.string.light_approve_create else R.string.light_approve_write,
                path,
            ),
            affectedPaths = listOf(path),
            diffPreview = LightProtocol.diffPreview(path, before, content),
            alwaysAllowed = alwaysAllowed,
        )
        if (!approved) return "Ditolak pengguna. File tidak ditulis."
        file.parentFile?.mkdirs()
        file.writeText(content)
        changedPaths += relativePath(workspace, file)
        return "File ditulis: $path (${content.length} karakter)."
    }

    private suspend fun editFile(
        sessionId: String,
        workspace: File,
        args: JSONObject,
        alwaysAllowed: MutableSet<String>,
        changedPaths: MutableSet<String>,
    ): String {
        val path = args.optString("path")
        val find = args.optString("cari")
        val replace = args.optString("ganti")
        if (path.isBlank() || find.isEmpty()) return "Error: path/cari kosong."
        val file = LightProtocol.resolveWorkspacePath(workspace, path)
            ?: return "Error: path di luar workspace ditolak."
        if (!file.isFile) return "Error: file tidak ditemukan: $path"
        val before = file.readText()
        val occurrences = before.split(find).size - 1
        if (occurrences == 0) return "Error: teks yang dicari tidak ditemukan di $path."
        if (occurrences > 1) return "Error: teks muncul $occurrences kali di $path; buat lebih spesifik."
        val after = before.replaceFirst(find, replace)
        val approved = requestApproval(
            sessionId = sessionId,
            toolName = "edit_file",
            explanation = text(R.string.light_approve_edit, path),
            affectedPaths = listOf(path),
            diffPreview = LightProtocol.diffPreview(path, before, after),
            alwaysAllowed = alwaysAllowed,
        )
        if (!approved) return "Ditolak pengguna. File tidak diubah."
        file.writeText(after)
        changedPaths += relativePath(workspace, file)
        return "File diubah: $path."
    }

    private suspend fun fetchUrl(
        sessionId: String,
        rawUrl: String,
        alwaysAllowed: MutableSet<String>,
    ): String {
        val url = runCatching { URL(rawUrl.trim()) }.getOrNull()
            ?: return "Error: URL tidak valid."
        if (!url.protocol.equals("https", ignoreCase = true)) {
            return "Error: hanya URL https yang boleh diambil."
        }
        if (LightProtocol.isBlockedFetchHost(url.host.orEmpty())) {
            return "Error: host lokal/privat ditolak."
        }
        val approved = requestApproval(
            sessionId = sessionId,
            toolName = "ambil_url",
            explanation = text(R.string.light_approve_fetch, url.toString()),
            affectedPaths = emptyList(),
            diffPreview = null,
            alwaysAllowed = alwaysAllowed,
        )
        if (!approved) return "Ditolak pengguna. URL tidak diambil."
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 20_000
            setRequestProperty("Accept", "text/html, text/plain, application/json")
            setRequestProperty("User-Agent", "ShellVerseID-LightAgent")
            instanceFollowRedirects = true
        }
        activeConnection = connection
        try {
            val code = connection.responseCode
            if (code !in 200..299) return "Error: HTTP $code dari ${url.host}."
            // Re-check the final host after redirects.
            if (LightProtocol.isBlockedFetchHost(connection.url.host.orEmpty())) {
                return "Error: redirect ke host lokal/privat ditolak."
            }
            val raw = connection.inputStream.use { input ->
                val buffer = ByteArray(MAX_FETCH_BYTES)
                var total = 0
                while (total < buffer.size) {
                    val read = input.read(buffer, total, buffer.size - total)
                    if (read < 0) break
                    total += read
                }
                String(buffer, 0, total, Charsets.UTF_8)
            }
            val plain = raw
                .replace(Regex("(?is)<script.*?</script>|<style.*?</style>"), " ")
                .replace(Regex("<[^>]+>"), " ")
                .replace(Regex("&(amp|lt|gt|quot|#39|nbsp);")) { match ->
                    when (match.groupValues[1]) {
                        "amp" -> "&"; "lt" -> "<"; "gt" -> ">"; "quot" -> "\""
                        "#39" -> "'"; else -> " "
                    }
                }
                .replace(Regex("\\s+"), " ")
                .trim()
            return if (plain.length > MAX_FETCH_CHARS) {
                plain.take(MAX_FETCH_CHARS) + "\n… (terpotong)"
            } else {
                plain.ifBlank { "(halaman kosong)" }
            }
        } finally {
            if (activeConnection === connection) activeConnection = null
            connection.disconnect()
        }
    }

    private suspend fun handoff(
        sessionId: String,
        config: LightTurnConfig,
        args: JSONObject,
        alwaysAllowed: MutableSet<String>,
    ): String {
        val summary = args.optString("ringkasan").trim()
        if (summary.isEmpty()) return "Error: ringkasan kosong."
        val irreversible = LightProtocol.isIrreversible(summary)
        if (!config.handoffAuto || irreversible) {
            val approved = requestApproval(
                sessionId = sessionId,
                toolName = "serahkan_ke_agen_khusus",
                explanation = text(R.string.light_approve_handoff, config.handoffTargetTitle),
                affectedPaths = emptyList(),
                diffPreview = summary,
                alwaysAllowed = alwaysAllowed,
                offerAlways = false,
            )
            if (!approved) return "Pengguna menolak serah-terima. Lanjutkan sebisanya atau jelaskan batasannya."
        }
        onHandoff(summary)
        return "Tugas diserahkan ke ${config.handoffTargetTitle}. Berhenti di sini; " +
            "agen khusus melanjutkan di workspace dan obrolan yang sama."
    }

    /**
     * Existing approval card flow: emit ToolRequested and suspend until the
     * user answers. "Always" is remembered per tool for this session only.
     */
    private suspend fun requestApproval(
        sessionId: String,
        toolName: String,
        explanation: String,
        affectedPaths: List<String>,
        diffPreview: String?,
        alwaysAllowed: MutableSet<String>,
        offerAlways: Boolean = true,
    ): Boolean {
        if (offerAlways && toolName in alwaysAllowed) return true
        val request = ToolRequest(
            sessionId = sessionId,
            toolName = toolName,
            explanation = explanation,
            affectedPaths = affectedPaths,
            risk = RiskLevel.REVIEW,
            diffPreview = diffPreview,
            allowAlways = offerAlways,
        )
        val deferred = CompletableDeferred<ApprovalDecision>()
        pendingApprovals[request.approvalId] = deferred
        eventFlow.emit(RuntimeEvent.ToolRequested(sessionId, request))
        val decision = try {
            deferred.await()
        } finally {
            pendingApprovals.remove(request.approvalId)
        }
        if (decision == ApprovalDecision.ALWAYS) alwaysAllowed += toolName
        val approved = decision != ApprovalDecision.REJECT
        eventFlow.emit(
            if (approved) {
                RuntimeEvent.ToolApproved(sessionId, request.approvalId)
            } else {
                RuntimeEvent.ToolRejected(sessionId, request.approvalId)
            },
        )
        return approved
    }

    override suspend fun respondToApproval(request: ToolRequest, approved: Boolean) {
        pendingApprovals[request.approvalId]?.complete(
            if (approved) ApprovalDecision.ONCE else ApprovalDecision.REJECT,
        )
    }

    override suspend fun respondToApprovalAlways(request: ToolRequest) {
        pendingApprovals[request.approvalId]?.complete(ApprovalDecision.ALWAYS)
    }

    override suspend fun stopSession(sessionId: String) {
        if (activeSessionId == sessionId) stopActiveSession()
    }

    override suspend fun stopActiveSession() {
        stopRequested = true
        pendingApprovals.values.forEach { it.complete(ApprovalDecision.REJECT) }
        runCatching { activeConnection?.disconnect() }
    }

    // ── Changes review, shared with the special agents ──────────────────

    override suspend fun loadPendingChanges(projectId: String): List<ChangeItem> = withContext(Dispatchers.IO) {
        val workspace = checkpoints.ensureWorkspace(projectId)
        val paths = checkpoints.readChangedPaths(projectId)
        if (paths.isEmpty()) emptyList() else checkpoints.buildChangeDetails(projectId, workspace, paths)
    }

    override suspend fun acceptLastChanges(projectId: String) {
        withContext(Dispatchers.IO) { checkpoints.checkpointDir(projectId).deleteRecursively() }
    }

    override suspend fun undoLastChanges(projectId: String): Boolean = withContext(Dispatchers.IO) {
        val workspace = checkpoints.ensureWorkspace(projectId)
        val backup = File(checkpoints.checkpointDir(projectId), "project")
        var ok = true
        for (path in checkpoints.readChangedPaths(projectId)) {
            ok = restorePath(workspace, backup, path) && ok
        }
        if (ok) checkpoints.checkpointDir(projectId).deleteRecursively()
        ok
    }

    override suspend fun acceptFileChange(projectId: String, path: String): Boolean =
        withContext(Dispatchers.IO) {
            checkpoints.removeChangedPath(projectId, path)
            true
        }

    override suspend fun undoFileChange(projectId: String, path: String): Boolean =
        withContext(Dispatchers.IO) {
            val workspace = checkpoints.ensureWorkspace(projectId)
            val backup = File(checkpoints.checkpointDir(projectId), "project")
            val ok = restorePath(workspace, backup, path)
            if (ok) checkpoints.removeChangedPath(projectId, path)
            ok
        }

    private fun restorePath(workspace: File, backup: File, path: String): Boolean {
        val target = LightProtocol.resolveWorkspacePath(workspace, path) ?: return false
        val source = File(backup, path)
        return runCatching {
            if (source.isFile) {
                target.parentFile?.mkdirs()
                source.copyTo(target, overwrite = true)
            } else {
                target.delete()
            }
            true
        }.getOrDefault(false)
    }

    private companion object {
        const val MAX_READ_BYTES = 512_000L
        const val MAX_READ_CHARS = 24_000
        const val MAX_SEARCH_HITS = 60
        const val MAX_FETCH_BYTES = 256_000
        const val MAX_FETCH_CHARS = 12_000
    }
}
