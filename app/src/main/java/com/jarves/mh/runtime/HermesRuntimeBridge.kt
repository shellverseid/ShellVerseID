package com.jarves.mh.runtime

import com.jarves.mh.model.ChangeItem
import com.jarves.mh.model.ChatMessage
import com.jarves.mh.model.ProjectKind
import com.jarves.mh.model.ProviderProfile
import com.jarves.mh.model.RuntimeEvent
import com.jarves.mh.model.ToolRequest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * User-visible Hermes failure messages. Defaults are Indonesian (the app's
 * primary language for this feature); the ViewModel injects localized
 * strings so this file stays free of string resources, like LocalGgufBridge.
 */
data class HermesMessages(
    val connecting: String = "Menghubungkan ke server Hermes…",
    val notConfigured: String =
        "Server Hermes belum diatur. Buka tab Agent → Hermes, isi URL server dan API key kamu.",
    val invalidUrl: String =
        "URL server Hermes tidak valid. Pakai https:// untuk server publik.",
    val unauthorized: String = "API key Hermes salah atau ditolak server. Periksa lagi key-nya.",
    val unreachable: String =
        "Server Hermes tidak terjangkau. Periksa URL-nya dan pastikan servernya menyala.",
    val timeout: String =
        "Server Hermes lama merespons (mungkin sedang bangun dari idle). Coba kirim lagi.",
    val httpError: (Int) -> String = { code -> "Server Hermes error (HTTP $code)." },
    val emptyResponse: String = "Server Hermes tidak mengirim jawaban. Coba lagi.",
    val stopped: String = "Dihentikan pengguna",
) {
    fun forError(error: HermesException): String = when (error.kind) {
        HermesErrorKind.NOT_CONFIGURED -> notConfigured
        HermesErrorKind.INVALID_URL -> invalidUrl
        HermesErrorKind.UNAUTHORIZED -> unauthorized
        HermesErrorKind.UNREACHABLE -> unreachable
        HermesErrorKind.TIMEOUT -> timeout
        HermesErrorKind.HTTP ->
            if (error.httpCode > 0) httpError(error.httpCode)
            else error.message?.takeIf { it.isNotBlank() && it != error.kind.name }
                ?: httpError(0)
        HermesErrorKind.EMPTY_RESPONSE -> emptyResponse
        HermesErrorKind.STOPPED -> stopped
    }
}

/** Everything the bridge needs for one turn; the key never leaves the device except to [baseUrl]. */
data class HermesTurnConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
)

/**
 * [RuntimeBridge] that chats with a Hermes Agent running on the user's own
 * server over its OpenAI-compatible API. Chat only from the app's side: the
 * server-side agent does its own tool work, so approvals and file changes
 * are no-ops here. Sessions are serialized; [startSession] suspends until
 * the stream ends, like the other bridges.
 */
class HermesRuntimeBridge(
    private val config: () -> HermesTurnConfig?,
    private val messages: HermesMessages = HermesMessages(),
    private val client: HermesClient = HermesClient(),
) : RuntimeBridge {

    private val eventBus = MutableSharedFlow<RuntimeEvent>(extraBufferCapacity = 1024)
    override val events: Flow<RuntimeEvent> = eventBus

    private val sessionMutex = Mutex()

    @Volatile private var activeSessionId: String? = null
    @Volatile private var stopRequested: Boolean = false

    override suspend fun startSession(
        projectId: String,
        projectSlug: String,
        projectKind: ProjectKind,
        prompt: String,
        conversationHistory: List<ChatMessage>,
        provider: ProviderProfile,
        selectedSkill: String?,
    ): String = withContext(Dispatchers.IO + NonCancellable) {
        val sessionId = UUID.randomUUID().toString()
        sessionMutex.withLock {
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

    private suspend fun runSession(
        sessionId: String,
        prompt: String,
        conversationHistory: List<ChatMessage>,
    ) {
        val turn = config()
        if (turn == null || HermesProtocol.normalizeBaseUrl(turn.baseUrl) == null) {
            eventBus.emit(
                RuntimeEvent.SessionFailed(
                    sessionId,
                    if (turn == null || turn.baseUrl.isBlank()) messages.notConfigured
                    else messages.invalidUrl,
                ),
            )
            return
        }
        eventBus.emit(RuntimeEvent.RuntimeLog(sessionId, "Hermes", messages.connecting))
        // SSE pieces arrive on the IO thread; coalesce anything that does
        // not fit the buffer instead of dropping text.
        val pending = StringBuilder()
        fun emitDelta(text: String) {
            pending.append(text)
            if (eventBus.tryEmit(RuntimeEvent.AssistantDelta(sessionId, pending.toString()))) {
                pending.setLength(0)
            }
        }
        try {
            client.streamChat(
                baseUrl = turn.baseUrl,
                apiKey = turn.apiKey,
                model = turn.model,
                history = conversationHistory,
                prompt = prompt,
                isStopped = { stopRequested },
                onDelta = ::emitDelta,
            )
            if (pending.isNotEmpty()) {
                eventBus.emit(RuntimeEvent.AssistantDelta(sessionId, pending.toString()))
                pending.setLength(0)
            }
            eventBus.emit(RuntimeEvent.SessionCompleted(sessionId))
        } catch (error: HermesException) {
            if (pending.isNotEmpty()) {
                eventBus.emit(RuntimeEvent.AssistantDelta(sessionId, pending.toString()))
                pending.setLength(0)
            }
            eventBus.emit(RuntimeEvent.SessionFailed(sessionId, messages.forError(error)))
        } catch (error: Exception) {
            eventBus.emit(
                RuntimeEvent.SessionFailed(
                    sessionId,
                    if (stopRequested) messages.stopped else messages.unreachable,
                ),
            )
        }
    }

    override suspend fun respondToApproval(request: ToolRequest, approved: Boolean) {
        // The server-side agent handles its own approvals.
    }

    override suspend fun stopSession(sessionId: String) {
        if (activeSessionId != sessionId) return
        stopRequested = true
        client.stopActive()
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
}
