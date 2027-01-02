package com.jarves.mh.runtime

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/**
 * Long-term memory tools for the sandbox agents, exposed through the same
 * loopback-only, token-authenticated HTTP bridge pattern as the built-in
 * browser. The stdio MCP shim (assets/memory/memory-mcp.cjs) forwards tool
 * calls here; the store itself never leaves the app's internal storage.
 *
 * The server is bound to one agent session and its active project, so
 * project-scoped memories always land in the project the user is chatting
 * in, and search only sees global plus that project's entries.
 */
internal class MemoryToolServer(
    private val appContext: Context,
    private val projectId: String?,
    private val store: AgentMemoryStore = AgentMemoryStore(appContext),
) : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val token = UUID.randomUUID().toString() + UUID.randomUUID().toString()
    val url: String = "http://127.0.0.1:${server.localPort}"
    val authToken: String get() = token

    fun start(): MemoryToolServer = apply {
        Thread({ acceptLoop() }, "mh-memory-bridge").apply { isDaemon = true; start() }
    }

    /** Digest injected into the conversation so a new session starts informed. */
    fun summaryForPrompt(): String = store.summaryForPrompt(projectId)

    /**
     * Safety net: an explicit "remember this" request is stored by the app
     * itself, so it lands even when the model forgets to call memory_save.
     * Returns the stored entry, or null when the message is not an explicit
     * request. Deduplication in the store makes repeats harmless.
     */
    fun captureExplicitRequest(request: String): MemoryEntry? {
        val parsed = parseExplicitMemoryRequest(request) ?: return null
        return runCatching {
            store.add(parsed.scope, projectId, parsed.text, source = "user")
        }.getOrNull()
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
    }

    private fun acceptLoop() {
        while (running.get()) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            Thread({ socket.use(::handle) }, "mh-memory-request").apply { isDaemon = true; start() }
        }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readLine(input) ?: return
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            val split = line.indexOf(':')
            if (split > 0) headers[line.substring(0, split).lowercase()] = line.substring(split + 1).trim()
        }
        val output = BufferedOutputStream(socket.getOutputStream())
        val supplied = headers["x-memory-token"].orEmpty()
        if (!MessageDigest.isEqual(supplied.toByteArray(), token.toByteArray())) {
            writeJson(output, 401, JSONObject().put("error", "Missing or invalid memory token."))
            return
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length !in 0..MAX_REQUEST_BYTES) {
            writeJson(output, 413, JSONObject().put("error", "Request body is too large."))
            return
        }
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(body, offset, length - offset)
            if (count < 0) break
            offset += count
        }
        val path = requestLine.split(' ').getOrNull(1).orEmpty().substringBefore('?')
        if (path != "/memory") {
            writeJson(output, 404, JSONObject().put("error", "Unsupported memory endpoint."))
            return
        }
        val result = runCatching { dispatch(JSONObject(body.decodeToString())) }
        result.onSuccess { writeJson(output, 200, it) }
            .onFailure {
                writeJson(output, 200, JSONObject().put("error", it.message ?: "Memory operation failed."))
            }
    }

    private fun dispatch(request: JSONObject): JSONObject = when (val action = request.optString("action")) {
        "save" -> {
            val scope = if (request.optString("scope") == "global") {
                MemoryScope.GLOBAL
            } else {
                MemoryScope.PROJECT
            }
            val entry = store.add(scope, projectId, request.optString("text"), source = "agent")
            JSONObject().put("saved", entry.toJson())
        }
        "search" -> JSONObject().put(
            "entries",
            JSONArray(store.search(
                request.optString("query"),
                projectId,
                request.optInt("limit", AgentMemoryStore.DEFAULT_SEARCH_LIMIT),
            ).map { it.toJson() }),
        )
        "list" -> JSONObject().put(
            "entries",
            JSONArray(store.visible(projectId)
                .sortedByDescending { it.updatedAtMillis }
                .take(request.optInt("limit", 50).coerceIn(1, 100))
                .map { it.toJson() }),
        )
        "update" -> {
            val id = request.optString("id")
            require(store.visible(projectId).any { it.id == id }) {
                "That memory is not visible from this project."
            }
            JSONObject().put("updated", store.update(id, request.optString("text")).toJson())
        }
        "delete" -> {
            val id = request.optString("id")
            // Agents may only delete memories visible from this project.
            val visible = store.visible(projectId).any { it.id == id }
            JSONObject().put("deleted", visible && store.delete(id))
        }
        "reminder_set" -> {
            val reminders = ReminderStore(appContext)
            val trigger = parseReminderTime(
                request.optString("at"),
                request.optLong("in_minutes"),
                System.currentTimeMillis(),
            )
            val repeat = when (request.optString("repeat").lowercase()) {
                "daily" -> ReminderRepeat.DAILY
                "weekly" -> ReminderRepeat.WEEKLY
                else -> ReminderRepeat.NONE
            }
            val reminder = reminders.add(
                request.optString("text"), trigger, repeat, projectId.orEmpty(),
            )
            val exact = ReminderScheduler.schedule(appContext, reminder)
            JSONObject()
                .put("reminder", reminder.toJson())
                .put("exact", exact)
        }
        "reminder_list" -> JSONObject().put(
            "reminders",
            JSONArray(ReminderStore(appContext).list().map { it.toJson() }),
        )
        "reminder_cancel" -> {
            val id = request.optString("id")
            ReminderScheduler.cancel(appContext, id)
            JSONObject().put("deleted", ReminderStore(appContext).delete(id))
        }
        else -> JSONObject().put("error", "Unknown memory action: $action")
    }

    private fun Reminder.toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("text", text)
        .put("at", formatReminderTime(triggerAtMillis))
        .put("repeat", repeat.name.lowercase())

    private fun MemoryEntry.toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("scope", scope.name.lowercase())
        .put("text", text)
        .put("updatedAtMillis", updatedAtMillis)

    private fun readLine(input: BufferedInputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val next = input.read()
            if (next < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.UTF_8.name())
            if (next == '\n'.code) break
            if (next != '\r'.code) bytes.write(next)
            if (bytes.size() > 16_384) return null
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    private fun writeJson(output: BufferedOutputStream, status: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status OK\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    companion object {
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val MAX_REQUEST_BYTES = 64 * 1024
    }
}
