package com.jarves.mh.runtime.local

import android.content.Context
import com.jarves.mh.model.ChangeItem
import com.jarves.mh.model.ChatMessage
import com.jarves.mh.model.ProjectKind
import com.jarves.mh.model.ProviderProfile
import com.jarves.mh.model.RuntimeEvent
import com.jarves.mh.model.ThinkingMode
import com.jarves.mh.model.ToolRequest
import com.jarves.mh.runtime.RuntimeBridge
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
 * bundled llama.cpp engine ([LlamaNative]). Chat only: there are no tools,
 * no approvals, and no file changes, so those bridge operations are no-ops
 * returning false/empty.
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
    context: Context,
    private val store: LocalModelStore = LocalModelStore(context),
    private val preferences: LocalGgufPreferences = LocalGgufPreferences(context),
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
                runSession(sessionId, prompt, conversationHistory)
            } finally {
                if (activeSessionId == sessionId) activeSessionId = null
            }
        }
        sessionId
    }

    /** Runs one generation; caller holds [generationMutex] and emitted SessionStarted. */
    private suspend fun runSession(
        sessionId: String,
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

        val chatMessages = ChatPromptBuilder.buildMessages(
            history = conversationHistory.mapNotNull { message ->
                message.text.takeIf { it.isNotBlank() }?.let { text ->
                    LocalChatMessage(role = if (message.fromUser) "user" else "assistant", content = text)
                }
            },
            prompt = prompt,
            systemPrompt = systemPrompt,
            maxHistoryCharacters = historyCharacterBudget(settings.contextSize),
        )
        val renderedPrompt = renderPrompt(handle, chatMessages)

        // The native callback runs on this thread and cannot suspend, so
        // deltas go through tryEmit; anything that does not fit the buffer
        // is coalesced into the next piece instead of being dropped.
        // Reasoning models wrap their chain of thought in <think>...</think>.
        // Route that part to the reasoning block instead of the answer bubble.
        val splitter = ThinkSplitter()
        val pendingAnswer = StringBuilder()
        var reasoningBlockStarted = false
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
        val callback = object : LlamaNative.TokenCallback {
            override fun onToken(text: String): Boolean {
                if (text.isNotEmpty()) emitPieces(splitter.feed(text))
                return !stopRequested
            }
        }
        val resultCode = runCatching {
            native.generate(handle, renderedPrompt, thinkingMode().localMaxTokens(settings.maxTokens), settings.temperature, callback)
        }.getOrElse { -1 }
        emitPieces(splitter.finish())
        if (pendingAnswer.isNotEmpty()) {
            eventBus.emit(RuntimeEvent.AssistantDelta(sessionId, pendingAnswer.toString()))
            pendingAnswer.setLength(0)
        }
        when {
            stopRequested ->
                eventBus.emit(RuntimeEvent.SessionFailed(sessionId, messages.stopped))
            resultCode != 0 ->
                eventBus.emit(RuntimeEvent.SessionFailed(sessionId, messages.generationFailed))
            else ->
                eventBus.emit(RuntimeEvent.SessionCompleted(sessionId))
        }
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
