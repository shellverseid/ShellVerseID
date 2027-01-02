package com.jarves.mh.runtime.local

import android.content.Context
import com.jarves.mh.model.ChangeItem
import com.jarves.mh.model.ChatMessage
import com.jarves.mh.model.ProjectKind
import com.jarves.mh.model.ProviderProfile
import com.jarves.mh.model.RuntimeEvent
import com.jarves.mh.model.ThinkingMode
import com.jarves.mh.model.ToolRequest
import com.jarves.mh.runtime.AgentMemoryStore
import com.jarves.mh.runtime.MemoryScope
import com.jarves.mh.runtime.ReminderRepeat
import com.jarves.mh.runtime.ReminderScheduler
import com.jarves.mh.runtime.ReminderStore
import com.jarves.mh.runtime.formatReminderTime
import com.jarves.mh.runtime.parseReminderTime
import com.jarves.mh.runtime.RuntimeBridge
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One chat turn in the shape llama.cpp chat templates expect. */
data class LocalChatMessage(
    val role: String,
    val content: String,
)

/**
 * User-visible failure messages for [LocalGgufBridge]. The defaults are
 * short English sentences, matching the other runtime bridges; the UI layer
 * can inject localized strings through the bridge constructor instead of
 * this file depending on string resources.
 */
data class LocalGgufMessages(
    val noActiveModel: String =
        "No local model is selected. Import a .gguf model and select it first.",
    val nativeUnavailable: String =
        "The local llama.cpp engine is not available in this build.",
    val cpuUnsupported: String =
        "This phone's CPU does not support the dotprod instruction the local " +
            "engine needs. Local GGUF chat is unavailable on this device.",
    val modelLoadFailed: (modelName: String) -> String = { modelName ->
        "Could not load local model \"$modelName\". " +
            "The file may be corrupt, unsupported, or too large for this device."
    },
    val generationFailed: String =
        "Local generation failed. Try a smaller model or a shorter prompt.",
    val stopped: String = "Stopped by user",
)

/**
 * [RuntimeBridge] that chats with a user-imported GGUF model through the
 * bundled llama.cpp engine ([LlamaNative]). Stage-1 tool calling is
 * read-only (list/read/search project files, memory search/save); there
 * are no approvals and no file changes, so those bridge operations are
 * no-ops returning false/empty.
 *
 * The model is loaded once and the native handle cached; it is reloaded
 * only when the active model or the context-size setting changes. Sessions
 * are serialized on a mutex because one handle generates one reply at a
 * time. [startSession] suspends until generation finishes (like the other
 * bridges) and streams [RuntimeEvent.AssistantDelta] pieces as the native
 * side produces them.
 *
 * Wiring: `LocalGgufBridge(context)` works standalone; pass shared [store]
 * and [preferences] instances when the UI also uses them, e.g.
 * `LocalGgufBridge(context, store, preferences)`.
 */
class LocalGgufBridge(
    private val appContext: Context,
    private val store: LocalModelStore = LocalModelStore(appContext),
    private val preferences: LocalGgufPreferences = LocalGgufPreferences(appContext),
    private val systemPrompt: String? = DEFAULT_SYSTEM_PROMPT,
    private val messages: LocalGgufMessages = LocalGgufMessages(),
    private val thinkingMode: () -> ThinkingMode = { ThinkingMode.BALANCED },
) : RuntimeBridge {

    private val native = LlamaNative()
    private val eventBus = MutableSharedFlow<RuntimeEvent>(extraBufferCapacity = 1024)
    override val events: Flow<RuntimeEvent> = eventBus

    /** Serializes load/generate/release so the cached handle is never used concurrently. */
    private val generationMutex = Mutex()

    @Volatile private var activeSessionId: String? = null
    @Volatile private var stopRequested: Boolean = false

    // Cached native model; only touched while holding generationMutex,
    // except loadedHandle which stopSession reads to interrupt generation.
    @Volatile private var loadedHandle: Long = 0L
    private var loadedModelPath: String? = null
    private var loadedContextSize: Int = 0

    override suspend fun startSession(
        projectId: String,
        projectSlug: String,
        projectKind: ProjectKind,
        prompt: String,
        conversationHistory: List<ChatMessage>,
        provider: ProviderProfile,
        selectedSkill: String?,
    ): String = withContext(Dispatchers.Default + NonCancellable) {
        val sessionId = UUID.randomUUID().toString()
        generationMutex.withLock {
            activeSessionId = sessionId
            stopRequested = false
            try {
                eventBus.emit(RuntimeEvent.SessionStarted(sessionId))
                runSession(sessionId, projectId, prompt, conversationHistory)
            } finally {
                if (activeSessionId == sessionId) activeSessionId = null
            }
        }
        sessionId
    }

    /** Runs one generation; caller holds [generationMutex] and emitted SessionStarted. */
    private suspend fun runSession(
        sessionId: String,
        projectId: String,
        prompt: String,
        conversationHistory: List<ChatMessage>,
    ) {
        if (!LlamaNative.isAvailable) {
            eventBus.emit(RuntimeEvent.SessionFailed(sessionId, messages.nativeUnavailable))
            return
        }
        if (!cpuSupportsDotProd()) {
            eventBus.emit(RuntimeEvent.SessionFailed(sessionId, messages.cpuUnsupported))
            return
        }
        val model = store.activeModel()
        if (model == null) {
            eventBus.emit(RuntimeEvent.SessionFailed(sessionId, messages.noActiveModel))
            return
        }
        val settings = preferences.settings()
        val handle = ensureLoaded(model, settings.contextSize)
        if (handle == 0L) {
            eventBus.emit(
                RuntimeEvent.SessionFailed(sessionId, messages.modelLoadFailed(model.name)),
            )
            return
        }

        val memoryStore = AgentMemoryStore(appContext)
        val executor = LocalToolExecutor(
            workspace = File(appContext.filesDir, "workspaces/$projectId").apply { mkdirs() },
            memorySearch = { query ->
                val hits = memoryStore.search(query, projectId)
                if (hits.isEmpty()) "No memories match \"$query\"."
                else hits.joinToString("\n") { "- ${it.text}" }
            },
            memorySave = { text, scope ->
                runCatching {
                    val entry = memoryStore.add(
                        scope = if (scope == "project") MemoryScope.PROJECT else MemoryScope.GLOBAL,
                        projectId = projectId,
                        text = text,
                        source = "agent",
                    )
                    "Saved memory: ${entry.text}"
                }.getOrElse { "Could not save memory: ${it.message}" }
            },
            reminderSet = { text, at, inMinutes, repeat ->
                runCatching {
                    val trigger = parseReminderTime(at, inMinutes, System.currentTimeMillis())
                    val reminder = ReminderStore(appContext).add(
                        text,
                        trigger,
                        when (repeat) {
                            "daily" -> ReminderRepeat.DAILY
                            "weekly" -> ReminderRepeat.WEEKLY
                            else -> ReminderRepeat.NONE
                        },
                        projectId,
                    )
                    val exact = ReminderScheduler.schedule(appContext, reminder)
                    "Reminder set for ${formatReminderTime(reminder.triggerAtMillis)}: " +
                        reminder.text +
                        if (exact) "" else " (Android may deliver it a few minutes late.)"
                }.getOrElse { "Could not set reminder: ${it.message}" }
            },
            reminderList = {
                val reminders = ReminderStore(appContext).list()
                if (reminders.isEmpty()) "No upcoming reminders."
                else reminders.joinToString("\n") {
                    "- ${formatReminderTime(it.triggerAtMillis)} (${it.repeat.name.lowercase()}) " +
                        "${it.text} (id: ${it.id})"
                }
            },
            reminderCancel = { id ->
                ReminderScheduler.cancel(appContext, id)
                if (ReminderStore(appContext).delete(id)) "Reminder cancelled."
                else "No reminder with that id."
            },
        )
        val toolSystemPrompt = listOfNotNull(
            systemPrompt?.takeIf { it.isNotBlank() },
            TOOL_INSTRUCTIONS,
            memoryStore.summaryForPrompt(projectId)
                .takeIf { it.isNotBlank() }?.let { "Saved memories:\n$it" },
        ).joinToString("\n\n")
        val chatMessages = ChatPromptBuilder.buildMessages(
            history = conversationHistory.mapNotNull { message ->
                message.text.takeIf { it.isNotBlank() }?.let { text ->
                    LocalChatMessage(role = if (message.fromUser) "user" else "assistant", content = text)
                }
            },
            prompt = prompt,
            systemPrompt = toolSystemPrompt,
            maxHistoryCharacters = historyCharacterBudget(settings.contextSize),
        ).toMutableList()

        // Tool loop: generate, and when the whole reply is one read-only
        // tool call, run it and feed the result back. Bounded steps so a
        // small model cannot loop forever.
        var toolSteps = 0
        while (true) {
            val renderedPrompt = renderPrompt(handle, chatMessages)
            val (answer, resultCode) = generateOnce(sessionId, handle, renderedPrompt, settings)
            when {
                stopRequested -> {
                    eventBus.emit(RuntimeEvent.SessionFailed(sessionId, messages.stopped))
                    return
                }
                resultCode != 0 -> {
                    eventBus.emit(RuntimeEvent.SessionFailed(sessionId, messages.generationFailed))
                    return
                }
            }
            val call = LocalToolCallParser.parse(answer)
            if (call == null || toolSteps >= MAX_TOOL_STEPS) {
                if (call != null) {
                    // Step budget spent: ask for a final answer next time is
                    // not possible, so surface what the model produced.
                    eventBus.emit(RuntimeEvent.AssistantDelta(sessionId, answer))
                }
                eventBus.emit(RuntimeEvent.SessionCompleted(sessionId))
                return
            }
            toolSteps++
            val detail = call.args.values.firstOrNull().orEmpty()
            eventBus.emit(RuntimeEvent.ToolStarted(sessionId, call.name, detail))
            val result = executor.execute(call)
            eventBus.emit(
                RuntimeEvent.ToolCompleted(
                    sessionId,
                    call.name,
                    result.lineSequence().firstOrNull().orEmpty().take(120),
                ),
            )
            chatMessages += LocalChatMessage("assistant", answer.trim())
            chatMessages += LocalChatMessage(
                "user",
                "<tool_response name=\"${call.name}\">\n$result\n</tool_response>\n" +
                    "Use this result to continue. Call another tool only if needed, " +
                    "otherwise answer the user directly.",
            )
        }
    }

    /**
     * One generation pass. Reasoning streams live; answer text streams too
     * unless it starts like a tool call, in which case it is held back so
     * tool JSON never leaks into the answer bubble. Returns the full answer
     * text (think block removed) and the native result code.
     */
    private suspend fun generateOnce(
        sessionId: String,
        handle: Long,
        renderedPrompt: String,
        settings: LocalGgufSettings,
    ): Pair<String, Int> {
        val splitter = ThinkSplitter()
        val answer = StringBuilder()
        val pendingAnswer = StringBuilder()
        var reasoningBlockStarted = false
        var answerHeld = false
        fun emitPieces(pieces: List<ThinkPiece>) {
            for (piece in pieces) {
                when (piece) {
                    is ThinkPiece.Reasoning -> {
                        eventBus.tryEmit(
                            RuntimeEvent.ReasoningSummary(
                                sessionId = sessionId,
                                summary = piece.cumulative,
                                blockId = 1L,
                                startsNewBlock = !reasoningBlockStarted,
                                isFinal = piece.isFinal,
                            ),
                        )
                        reasoningBlockStarted = true
                    }
                    is ThinkPiece.Answer -> {
                        answer.append(piece.text)
                        if (!answerHeld) {
                            val head = answer.toString().trimStart()
                            answerHeld = head.startsWith("{") ||
                                head.startsWith("<tool_call") ||
                                head.startsWith("```")
                        }
                        if (!answerHeld) {
                            pendingAnswer.append(piece.text)
                            if (eventBus.tryEmit(
                                    RuntimeEvent.AssistantDelta(sessionId, pendingAnswer.toString()),
                                )
                            ) {
                                pendingAnswer.setLength(0)
                            }
                        }
                    }
                }
            }
        }
        val callback = object : LlamaNative.TokenCallback {
            override fun onToken(text: String): Boolean {
                if (text.isNotEmpty()) emitPieces(splitter.feed(text))
                return !stopRequested
            }
        }
        val resultCode = runCatching {
            native.generate(
                handle,
                renderedPrompt,
                thinkingMode().localMaxTokens(settings.maxTokens),
                settings.temperature,
                callback,
            )
        }.getOrElse { -1 }
        emitPieces(splitter.finish())
        val fullAnswer = answer.toString()
        val isToolCall = LocalToolCallParser.parse(fullAnswer) != null
        if (!isToolCall) {
            // Flush whatever was held or coalesced as the visible answer.
            val remaining = if (answerHeld) fullAnswer else pendingAnswer.toString()
            if (remaining.isNotEmpty()) {
                eventBus.emit(RuntimeEvent.AssistantDelta(sessionId, remaining))
            }
        }
        return fullAnswer to resultCode
    }

    /**
     * Returns the cached handle when [model] and [contextSize] still match,
     * otherwise frees the old model and loads the new one. `0L` on failure.
     * Caller holds [generationMutex].
     */
    private fun ensureLoaded(model: LocalModel, contextSize: Int): Long {
        if (loadedHandle != 0L &&
            loadedModelPath == model.path &&
            loadedContextSize == contextSize
        ) {
            return loadedHandle
        }
        releaseLoadedLocked()
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, MAX_THREADS)
        val handle = runCatching { native.load(model.path, contextSize, threads) }
            .getOrDefault(0L)
        if (handle != 0L) {
            loadedHandle = handle
            loadedModelPath = model.path
            loadedContextSize = contextSize
        }
        return handle
    }

    /** Model's own chat template when it has one; ChatML fallback otherwise. */
    private fun renderPrompt(handle: Long, chatMessages: List<LocalChatMessage>): String {
        val nativeRendered = runCatching {
            native.applyChatTemplate(handle, ChatPromptBuilder.toMessagesJson(chatMessages))
        }.getOrNull()
        return nativeRendered?.takeIf { it.isNotBlank() }
            ?: ChatPromptBuilder.toChatMl(chatMessages)
    }

    /** Frees the cached model, waiting for any in-flight generation to finish first. */
    suspend fun release() {
        generationMutex.withLock { releaseLoadedLocked() }
    }

    /**
     * Native description of the currently loaded model, or null when no model
     * is loaded or a generation is in progress (never blocks behind one).
     */
    fun loadedModelInfo(): String? {
        if (!generationMutex.tryLock()) return null
        return try {
            val handle = loadedHandle
            if (handle == 0L) null
            else runCatching { native.modelInfo(handle) }.getOrNull()?.takeIf { it.isNotBlank() }
        } finally {
            generationMutex.unlock()
        }
    }

    /** Path of the model currently held in memory, if any. */
    fun loadedModelPath(): String? = loadedModelPath.takeIf { loadedHandle != 0L }

    private fun releaseLoadedLocked() {
        val handle = loadedHandle
        loadedHandle = 0L
        loadedModelPath = null
        loadedContextSize = 0
        if (handle != 0L) runCatching { native.free(handle) }
    }

    override suspend fun respondToApproval(request: ToolRequest, approved: Boolean) {
        // Chat only: the local model never requests tool approvals.
    }

    override suspend fun stopSession(sessionId: String) {
        if (activeSessionId != sessionId) return
        stopRequested = true
        val handle = loadedHandle
        if (handle != 0L) runCatching { native.stop(handle) }
        // The generate loop observes stopRequested (native stop and/or the
        // callback returning false) and emits the terminal event itself.
    }

    override suspend fun stopActiveSession() {
        activeSessionId?.let { stopSession(it) }
    }

    override suspend fun undoLastChanges(projectId: String): Boolean = false

    override suspend fun acceptLastChanges(projectId: String) {
        // Chat only: nothing to accept.
    }

    override suspend fun loadPendingChanges(projectId: String): List<ChangeItem> = emptyList()

    override suspend fun undoFileChange(projectId: String, path: String): Boolean = false

    override suspend fun acceptFileChange(projectId: String, path: String): Boolean = false

    companion object {
        const val DEFAULT_SYSTEM_PROMPT: String =
            "You are a helpful assistant running locally on the user's device. " +
                "Answer concisely and directly."

        private const val MAX_THREADS = 4

        /** Read-only tool steps allowed per user message. */
        private const val MAX_TOOL_STEPS = 5

        private const val TOOL_INSTRUCTIONS: String =
            "You can use read-only tools to inspect the user's project and memory. " +
                "To call a tool, reply with ONLY this JSON and nothing else: " +
                "{\"name\": \"read_file\", \"arguments\": {\"path\": \"README.md\"}}. " +
                "Available tools: list_files (arguments: path, optional), " +
                "read_file (path), search_text (query, path optional), " +
                "memory_search (query), memory_save (text, scope: global or project), " +
                "reminder_set (text, at as ISO local time like 2027-01-03T07:00 or in_minutes, " +
                "repeat: none/daily/weekly), reminder_list, reminder_cancel (id). " +
                "When the user asks to be reminded at a time, you MUST call reminder_set. " +
                "Never save API keys, tokens, or passwords to memory. " +
                "After a tool result arrives, answer the user or call one more tool. " +
                "For ordinary questions that need no project data, answer directly without tools."

        /**
         * Character budget for conversation history, scaled with the context
         * window (~3 characters per token is a rough average; the system
         * prompt, current prompt, and generated reply also need room).
         */
        internal fun historyCharacterBudget(contextSize: Int): Int =
            (contextSize * 3).coerceIn(4_000, 96_000)
    }
}

/**
 * Pure prompt construction for the local runtime: history trimming, the
 * JSON shape [LlamaNative.applyChatTemplate] consumes, and the ChatML
 * fallback used when a model ships no chat template. Unit-tested.
 */
object ChatPromptBuilder {

    /**
     * Assembles system + trimmed history + current prompt. History keeps the
     * newest turns within [maxHistoryCharacters] (the boundary turn is
     * truncated from the front, mirroring the other bridges); the system
     * prompt and current prompt are always included in full. A history whose
     * last turn is the current prompt (the UI appends it before starting a
     * session) is de-duplicated.
     */
    fun buildMessages(
        history: List<LocalChatMessage>,
        prompt: String,
        systemPrompt: String?,
        maxHistoryCharacters: Int,
    ): List<LocalChatMessage> {
        val priorTurns = if (history.lastOrNull()?.let { it.role == "user" && it.content == prompt } == true) {
            history.dropLast(1)
        } else {
            history
        }
        val trimmed = trimToBudget(priorTurns, maxHistoryCharacters)
        return buildList {
            systemPrompt?.takeIf { it.isNotBlank() }?.let { add(LocalChatMessage("system", it)) }
            addAll(trimmed)
            add(LocalChatMessage("user", prompt))
        }
    }

    private fun trimToBudget(
        messages: List<LocalChatMessage>,
        maxCharacters: Int,
    ): List<LocalChatMessage> {
        if (maxCharacters <= 0 || messages.isEmpty()) return emptyList()
        var remaining = maxCharacters
        val selected = ArrayDeque<LocalChatMessage>()
        for (message in messages.asReversed()) {
            if (remaining <= 0) break
            val content = if (message.content.length <= remaining) {
                message.content
            } else {
                message.content.takeLast(remaining)
            }
            selected.addFirst(message.copy(content = content))
            remaining -= content.length
            if (content.length < message.content.length) break
        }
        return selected.toList()
    }

    /** `[{"role":"user","content":"..."}]` with full JSON string escaping. */
    fun toMessagesJson(messages: List<LocalChatMessage>): String = buildString {
        append('[')
        messages.forEachIndexed { index, message ->
            if (index > 0) append(',')
            append("{\"role\":")
            appendJsonString(message.role)
            append(",\"content\":")
            appendJsonString(message.content)
            append('}')
        }
        append(']')
    }

    /**
     * ChatML rendering ending with the assistant generation prompt. ChatML
     * control tokens inside message content are defused so a pasted
     * transcript cannot forge extra turns.
     */
    fun toChatMl(messages: List<LocalChatMessage>): String = buildString {
        for (message in messages) {
            append("<|im_start|>")
            append(message.role)
            append('\n')
            append(defuseChatMlTokens(message.content))
            append("<|im_end|>\n")
        }
        append("<|im_start|>assistant\n")
    }

    private fun defuseChatMlTokens(content: String): String = content
        .replace("<|im_start|>", "<|im_start |>")
        .replace("<|im_end|>", "<|im_end |>")

    private fun StringBuilder.appendJsonString(value: String) {
        append('"')
        for (char in value) {
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (char.code < 0x20) {
                    append("\\u")
                    append(char.code.toString(16).padStart(4, '0'))
                } else {
                    append(char)
                }
            }
        }
        append('"')
    }
}

/**
 * The native engine is compiled for armv8.2-a+dotprod. Executing it on a CPU
 * without dotprod (Cortex-A53/A72/A73 class) would SIGILL, so check the
 * kernel-reported feature flags before the first native call. Unknown or
 * unreadable cpuinfo is treated as supported: every phone since ~2019 has
 * dotprod, and refusing on a parse miss would break working devices.
 */
internal fun cpuSupportsDotProd(cpuInfo: String? = readCpuInfo()): Boolean {
    if (cpuInfo.isNullOrBlank()) return true
    val features = cpuInfo.lineSequence()
        .firstOrNull { it.startsWith("Features", ignoreCase = true) }
        ?: return true
    return features.split(Regex("\\s+")).any { it == "asimddp" }
}

private fun readCpuInfo(): String? =
    runCatching { java.io.File("/proc/cpuinfo").readText() }.getOrNull()
