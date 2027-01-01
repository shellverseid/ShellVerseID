package com.jarves.mh.runtime

import com.jarves.mh.model.ChatMessage
import com.jarves.mh.network.LocalNetwork
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Saved connection settings for the user's own Hermes Agent server. */
data class HermesConfig(
    val baseUrl: String = "",
    val model: String = DEFAULT_HERMES_MODEL,
    val hasKey: Boolean = false,
) {
    val isConfigured: Boolean get() = HermesProtocol.normalizeBaseUrl(baseUrl) != null
}

const val DEFAULT_HERMES_MODEL = "hermes-agent"

/** Why a Hermes request failed, so the UI can localize without string matching. */
enum class HermesErrorKind {
    NOT_CONFIGURED,
    INVALID_URL,
    UNAUTHORIZED,
    UNREACHABLE,
    TIMEOUT,
    HTTP,
    EMPTY_RESPONSE,
    STOPPED,
}

class HermesException(
    val kind: HermesErrorKind,
    val httpCode: Int = 0,
    message: String = kind.name,
) : Exception(message)

data class HermesConnectionResult(
    val online: Boolean,
    val models: List<String> = emptyList(),
    val version: String = "",
    val error: HermesErrorKind? = null,
    val httpCode: Int = 0,
)

/**
 * Pure wire-format helpers for a Hermes Agent API server (OpenAI-compatible).
 * Kept free of Android APIs so URL normalization and SSE parsing are unit
 * tested. The server address always comes from the user; nothing personal
 * is baked into the app.
 */
object HermesProtocol {

    /**
     * Canonical server root: scheme added when omitted (https, or http for
     * local hosts), trailing slashes and a trailing /v1 removed so callers
     * can append /health and /v1/... uniformly. Null when unusable.
     */
    fun normalizeBaseUrl(raw: String): String? {
        var value = raw.trim().trimEnd('/')
        if (value.isBlank() || value.any { it.isWhitespace() }) return null
        if (!value.contains("://")) {
            val host = value.substringBefore('/').substringBefore(':')
            value = (if (LocalNetwork.isLocalHost(host)) "http://" else "https://") + value
        }
        val scheme = value.substringBefore("://").lowercase(Locale.ROOT)
        if (scheme != "https" && scheme != "http") return null
        val rest = value.substringAfter("://")
        val authority = rest.substringBefore('/')
        if (authority.isBlank() || '@' in authority) return null
        var path = rest.substringAfter('/', "").trimEnd('/')
        // Users often paste the OpenAI root (…/v1) or a full endpoint.
        for (suffix in listOf("/v1/chat/completions", "/v1/models", "/health", "/v1")) {
            if (path.endsWith(suffix.removePrefix("/"))) {
                path = path.removeSuffix(suffix.removePrefix("/")).trimEnd('/')
                break
            }
        }
        val normalized = buildString {
            append(scheme).append("://").append(authority.lowercase(Locale.ROOT))
            if (path.isNotBlank()) append('/').append(path)
        }
        if (!LocalNetwork.isPlainHttpAllowed(normalized)) return null
        return normalized
    }

    /**
     * Vault scope for the Hermes API key, bound to the exact server URL it
     * was saved for (same pattern as provider keys): editing the address can
     * never send a key saved for one server to another.
     */
    fun vaultIdFor(baseUrl: String): String {
        val normalized = normalizeBaseUrl(baseUrl) ?: return "hermes"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        val suffix = digest.take(8).joinToString("") { "%02x".format(it) }
        return "hermes@$suffix"
    }

    /** Version from a /health body ({"status":"ok","platform":"hermes-agent","version":"…"}), or "". */
    fun parseHealthVersion(body: String): String = runCatching {
        JSONObject(body).optString("version").trim()
    }.getOrDefault("")

    fun isHealthy(body: String): Boolean = runCatching {
        val json = JSONObject(body)
        json.optString("status").equals("ok", ignoreCase = true) ||
            json.optString("platform").isNotBlank()
    }.getOrDefault(false)

    /** Model ids from an OpenAI-style /v1/models body, in server order. */
    fun parseModels(body: String): List<String> = runCatching {
        val data = JSONObject(body).optJSONArray("data") ?: return@runCatching emptyList()
        (0 until data.length()).mapNotNull { index ->
            data.optJSONObject(index)?.optString("id")?.trim()?.takeIf(String::isNotBlank)
        }.distinct()
    }.getOrDefault(emptyList())

    sealed interface SseEvent {
        data class Delta(val text: String) : SseEvent
        data object Done : SseEvent
        data class Error(val message: String) : SseEvent
        data object Ignore : SseEvent
    }

    /** One SSE line from /v1/chat/completions with stream=true. */
    fun parseSseLine(line: String): SseEvent {
        val trimmed = line.trim()
        if (!trimmed.startsWith("data:")) return SseEvent.Ignore
        val payload = trimmed.removePrefix("data:").trim()
        if (payload.isEmpty()) return SseEvent.Ignore
        if (payload == "[DONE]") return SseEvent.Done
        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return SseEvent.Ignore
        json.optJSONObject("error")?.let { error ->
            val message = error.optString("message").trim()
            return SseEvent.Error(message.ifBlank { "Hermes error" })
        }
        val choice = json.optJSONArray("choices")?.optJSONObject(0) ?: return SseEvent.Ignore
        val delta = choice.optJSONObject("delta") ?: choice.optJSONObject("message")
        val content = delta?.optString("content").orEmpty()
        return if (content.isEmpty()) SseEvent.Ignore else SseEvent.Delta(content)
    }

    /** Assistant text from a non-streaming chat completion body, or "". */
    fun parseCompletionText(body: String): String = runCatching {
        JSONObject(body).optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content").orEmpty()
    }.getOrDefault("")

    fun buildChatRequestJson(model: String, history: List<ChatMessage>, prompt: String): String {
        val messages = JSONArray()
        val priorTurns = if (history.lastOrNull()?.let { it.fromUser && it.text.trim() == prompt.trim() } == true) {
            history.dropLast(1)
        } else {
            history
        }
        // Keep the newest turns within a generous character budget; the
        // server-side agent keeps its own memory beyond this window.
        var remaining = HISTORY_CHARACTER_BUDGET
        val selected = ArrayDeque<Pair<String, String>>()
        for (message in priorTurns.asReversed()) {
            if (remaining <= 0) break
            val text = message.text.trim()
            if (text.isEmpty()) continue
            val clipped = if (text.length <= remaining) text else text.takeLast(remaining)
            selected.addFirst((if (message.fromUser) "user" else "assistant") to clipped)
            remaining -= clipped.length
            if (clipped.length < text.length) break
        }
        for ((role, content) in selected) {
            messages.put(JSONObject().put("role", role).put("content", content))
        }
        messages.put(JSONObject().put("role", "user").put("content", prompt))
        return JSONObject()
            .put("model", model.ifBlank { DEFAULT_HERMES_MODEL })
            .put("messages", messages)
            .put("stream", true)
            .toString()
    }

    private const val HISTORY_CHARACTER_BUDGET = 96_000
}

/**
 * HTTP client for the user's Hermes server. Timeouts are generous because
 * idle-paused servers (free VPS-style hosts) can take a while to
 * wake on the first request.
 */
class HermesClient {
    @Volatile private var activeConnection: HttpURLConnection? = null

    /** Interrupts an in-flight chat stream, if any. */
    fun stopActive() {
        runCatching { activeConnection?.disconnect() }
    }

    suspend fun testConnection(baseUrl: String, apiKey: String): HermesConnectionResult =
        withContext(Dispatchers.IO) {
            val base = HermesProtocol.normalizeBaseUrl(baseUrl)
                ?: return@withContext HermesConnectionResult(
                    online = false,
                    error = if (baseUrl.isBlank()) HermesErrorKind.NOT_CONFIGURED
                    else HermesErrorKind.INVALID_URL,
                )
            try {
                val health = request("$base/health", "GET", apiKey)
                if (health.code == 401 || health.code == 403) {
                    return@withContext HermesConnectionResult(
                        online = false, error = HermesErrorKind.UNAUTHORIZED, httpCode = health.code,
                    )
                }
                if (health.code !in 200..299) {
                    return@withContext HermesConnectionResult(
                        online = false, error = HermesErrorKind.HTTP, httpCode = health.code,
                    )
                }
                val modelsResponse = request("$base/v1/models", "GET", apiKey)
                if (modelsResponse.code == 401 || modelsResponse.code == 403) {
                    return@withContext HermesConnectionResult(
                        online = false, error = HermesErrorKind.UNAUTHORIZED, httpCode = modelsResponse.code,
                    )
                }
                HermesConnectionResult(
                    online = true,
                    models = if (modelsResponse.code in 200..299) {
                        HermesProtocol.parseModels(modelsResponse.body)
                    } else {
                        emptyList()
                    },
                    version = HermesProtocol.parseHealthVersion(health.body),
                )
            } catch (error: HermesException) {
                HermesConnectionResult(online = false, error = error.kind, httpCode = error.httpCode)
            }
        }

    /**
     * Streams one chat turn, invoking [onDelta] per text piece. Throws
     * [HermesException] with a localizable [HermesErrorKind] on failure.
     * Falls back to a plain JSON completion when the server does not stream.
     */
    suspend fun streamChat(
        baseUrl: String,
        apiKey: String,
        model: String,
        history: List<ChatMessage>,
        prompt: String,
        isStopped: () -> Boolean,
        onDelta: (String) -> Unit,
    ): Unit = withContext(Dispatchers.IO) {
        val base = HermesProtocol.normalizeBaseUrl(baseUrl)
            ?: throw HermesException(
                if (baseUrl.isBlank()) HermesErrorKind.NOT_CONFIGURED else HermesErrorKind.INVALID_URL,
            )
        val body = HermesProtocol.buildChatRequestJson(model, history, prompt)
        val connection = openConnection("$base/v1/chat/completions", "POST", apiKey)
        activeConnection = connection
        try {
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code == 401 || code == 403) {
                throw HermesException(HermesErrorKind.UNAUTHORIZED, code)
            }
            if (code !in 200..299) {
                val errorBody = readBounded(connection.errorStream)
                throw HermesException(
                    HermesErrorKind.HTTP, code,
                    errorMessage(errorBody).ifBlank { "HTTP $code" },
                )
            }
            val contentType = connection.contentType.orEmpty()
            var received = false
            if (contentType.contains("text/event-stream", ignoreCase = true)) {
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        if (isStopped()) throw HermesException(HermesErrorKind.STOPPED)
                        val line = reader.readLine() ?: break
                        when (val event = HermesProtocol.parseSseLine(line)) {
                            is HermesProtocol.SseEvent.Delta -> {
                                received = true
                                onDelta(event.text)
                            }
                            is HermesProtocol.SseEvent.Error ->
                                throw HermesException(HermesErrorKind.HTTP, 0, event.message)
                            HermesProtocol.SseEvent.Done -> break
                            HermesProtocol.SseEvent.Ignore -> Unit
                        }
                    }
                }
            } else {
                val text = HermesProtocol.parseCompletionText(readBounded(connection.inputStream))
                if (text.isNotBlank()) {
                    received = true
                    onDelta(text)
                }
            }
            if (isStopped()) throw HermesException(HermesErrorKind.STOPPED)
            if (!received) throw HermesException(HermesErrorKind.EMPTY_RESPONSE)
        } catch (error: HermesException) {
            throw error
        } catch (error: SocketTimeoutException) {
            throw HermesException(HermesErrorKind.TIMEOUT, message = error.message ?: "timeout")
        } catch (error: Exception) {
            if (isStopped()) throw HermesException(HermesErrorKind.STOPPED)
            throw HermesException(HermesErrorKind.UNREACHABLE, message = error.message ?: "unreachable")
        } finally {
            if (activeConnection === connection) activeConnection = null
            runCatching { connection.disconnect() }
        }
    }

    private data class HttpResult(val code: Int, val body: String)

    private fun request(url: String, method: String, apiKey: String): HttpResult {
        val connection = openConnection(url, method, apiKey)
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            return HttpResult(code, readBounded(stream))
        } catch (error: SocketTimeoutException) {
            throw HermesException(HermesErrorKind.TIMEOUT, message = error.message ?: "timeout")
        } catch (error: HermesException) {
            throw error
        } catch (error: Exception) {
            throw HermesException(HermesErrorKind.UNREACHABLE, message = error.message ?: "unreachable")
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    private fun openConnection(url: String, method: String, apiKey: String): HttpURLConnection {
        if (!LocalNetwork.isPlainHttpAllowed(url)) {
            throw HermesException(HermesErrorKind.INVALID_URL)
        }
        return (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json, text/event-stream")
            if (method == "POST") {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            if (apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
            // Never follow redirects with the key attached.
            instanceFollowRedirects = false
        }
    }

    private fun readBounded(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        return runCatching {
            stream.bufferedReader(Charsets.UTF_8).use { reader ->
                buildString {
                    val buffer = CharArray(8 * 1024)
                    while (length < MAX_RESPONSE_CHARS) {
                        val count = reader.read(buffer, 0, minOf(buffer.size, MAX_RESPONSE_CHARS - length))
                        if (count <= 0) break
                        append(buffer, 0, count)
                    }
                }
            }
        }.getOrDefault("")
    }

    private fun errorMessage(body: String): String = runCatching {
        val json = JSONObject(body)
        json.optJSONObject("error")?.optString("message")?.trim().orEmpty()
            .ifBlank { json.optString("message").trim() }
    }.getOrDefault("")

    private companion object {
        // Idle-paused servers wake slowly; give the first byte real time.
        const val CONNECT_TIMEOUT_MS = 60_000
        const val READ_TIMEOUT_MS = 120_000
        const val MAX_RESPONSE_CHARS = 512 * 1024
    }
}
