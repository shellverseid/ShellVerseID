package com.jarves.mh.model

import java.security.MessageDigest
import java.time.Instant
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import kotlin.random.Random

enum class ProviderProtocol { CLAUDE_LOGIN, ANTHROPIC, ANTHROPIC_GATEWAY, OPENROUTER, OPENAI_RESPONSES, OPENAI_CHAT }

/**
 * Top-level agent mode. [LIGHT] is the native Kotlin engine (no PRoot, no
 * bundle download); [SPECIAL] is the four existing agents in [AgentKind].
 * The light engine is deliberately not an [AgentKind]: it is not a fifth
 * peer tab, and the selected special agent stays remembered underneath it
 * as the hand-off target.
 */
enum class AgentMode(val stableId: String) {
    LIGHT("light"),
    SPECIAL("special"),
    ;

    companion object {
        fun fromStored(value: String?): AgentMode? =
            entries.firstOrNull { it.stableId == value || it.name == value }
    }
}

/** Where the light agent gets its brain. Free sources need no API key. */
enum class LightSource(val stableId: String) {
    FREE_KILO("free-kilo"),
    FREE_POLLINATIONS("free-pollinations"),
    OWN_KEY("own-key"),
    ;

    companion object {
        fun fromStored(value: String?): LightSource =
            entries.firstOrNull { it.stableId == value || it.name == value } ?: FREE_KILO
    }
}

enum class ProviderKind(
    val title: String,
    val subtitle: String,
    val protocol: ProviderProtocol,
    val defaultBaseUrl: String,
    val defaultModel: String,
    val experimental: Boolean = false,
    val fixedBaseUrl: Boolean = false,
    val fixedProtocol: Boolean = false,
) {
    CLAUDE("Claude subscription", "Pro, Max, Team or Enterprise", ProviderProtocol.CLAUDE_LOGIN, "", "default"),
    ANTHROPIC("Anthropic API", "Usage billed through Console", ProviderProtocol.ANTHROPIC, "https://api.anthropic.com", "claude-sonnet-4-6"),
    LLM_ROUTER("OpenRouter", "Free models (:free), resets daily", ProviderProtocol.OPENROUTER, "https://openrouter.ai/api", "openrouter/free"),
    DEEPSEEK("DeepSeek", "Use your DeepSeek API key", ProviderProtocol.ANTHROPIC_GATEWAY, "https://api.deepseek.com/anthropic", "deepseek-v4-flash"),
    KIMI("Kimi", "Anthropic-compatible endpoint", ProviderProtocol.ANTHROPIC_GATEWAY, "https://api.moonshot.ai/anthropic", "kimi-k2.6", true),
    OPENCODE_ZEN(
        "OpenCode Zen",
        "Models through the OpenCode Zen gateway",
        ProviderProtocol.OPENAI_RESPONSES,
        "https://opencode.ai/zen/v1",
        "deepseek-v4-flash",
        fixedBaseUrl = true,
        fixedProtocol = true,
    ),
    OPENCODE_GO(
        "OpenCode Go",
        "Models through the OpenCode Go subscription",
        ProviderProtocol.ANTHROPIC_GATEWAY,
        "https://opencode.ai/inference/go/anthropic",
        "deepseek-v4.1-flash",
        fixedBaseUrl = true,
        fixedProtocol = true,
    ),
    NVIDIA_NIM(
        "NVIDIA NIM",
        "Free endpoints, incl. GLM-5.3 Flash",
        ProviderProtocol.OPENAI_CHAT,
        "https://integrate.api.nvidia.com/v1",
        "z-ai/glm-5.3-flash",
        fixedBaseUrl = true,
        fixedProtocol = true,
    ),
    GEMINI(
        "Google Gemini",
        "Free daily quota, Flash-Lite",
        ProviderProtocol.OPENAI_CHAT,
        "https://generativelanguage.googleapis.com/v1beta/openai",
        "gemini-3.1-flash-lite",
        fixedBaseUrl = true,
        fixedProtocol = true,
    ),
    GROQ(
        "Groq",
        "Free and very fast, small limits",
        ProviderProtocol.OPENAI_CHAT,
        "https://api.groq.com/openai/v1",
        "openai/gpt-oss-120b",
        fixedBaseUrl = true,
        fixedProtocol = true,
    ),
    KILO(
        "Kilo Gateway",
        "Free models, 200 requests/hour",
        ProviderProtocol.OPENAI_CHAT,
        "https://ai-gateway.kilo.ai/api/v1",
        "kilo-auto/free",
        fixedBaseUrl = true,
        fixedProtocol = true,
    ),
    ZAI(
        "Z.ai",
        "Free GLM Flash models",
        ProviderProtocol.OPENAI_CHAT,
        "https://api.z.ai/api/paas/v4",
        "glm-4.7-flash",
        fixedBaseUrl = true,
        fixedProtocol = true,
    ),
    CUSTOM("Custom API", "Your own endpoint, any protocol", ProviderProtocol.ANTHROPIC_GATEWAY, "", "", true),
}

/**
 * Coding agent engine installed in the private Linux runtime.
 * Each coding agent is installed independently on demand over the shared Core runtime.
 */
enum class AgentKind(
    val stableId: String,
    val title: String,
    val subtitle: String,
    val downloadNote: String,
) {
    OPENCODE(
        "opencode",
        "OpenCode",
        "Open-source coding agent · broad provider support",
        "129 MB",
    ),
    // Retired from setup/UI in favour of OpenCode. Kept in the enum so stored
    // preferences, conversations and an already-installed binary keep loading;
    // fromStored maps it to OPENCODE and it is never offered for selection.
    CLAUDE_CODE(
        "claude-code",
        "Claude Code",
        "Anthropic's coding agent · broad provider support",
        "71.8 MB",
    ),
    DEEPSEEK_HARNESS(
        "deepseek-harness",
        "DeepSeek Harness",
        "Official DeepSeek coding agent · API-key providers",
        "26.5 MB",
    ),
    ANTIGRAVITY(
        "antigravity",
        "Antigravity CLI",
        "Google's official coding agent · Google account",
        "39.9 MB",
    ),
    // On-device GGUF chat. No Linux runtime bundle, provider or API key: the
    // user imports a .gguf file and inference runs locally, without tools.
    LOCAL_GGUF(
        "local-gguf",
        "Import GGUF",
        "Offline local chat · import a GGUF model, no tools",
        "GGUF",
    ),
    // Remote Hermes Agent on the user's own server. No Linux runtime bundle:
    // the app only stores the server URL the user enters plus their API key
    // in the on-device vault, and chats over its OpenAI-compatible API.
    HERMES(
        "hermes",
        "Hermes",
        "Your own Hermes Agent server · URL + API key",
        "Remote",
    ),
    ;

    companion object {
        fun fromStored(value: String?): AgentKind {
            val stored = entries.firstOrNull { it.stableId == value || it.name == value }
            // Claude Code and Hermes were retired from the UI; migrate stored
            // selections instead of crashing or resurrecting a retired choice.
            return if (stored == null || stored == CLAUDE_CODE || stored == HERMES) OPENCODE else stored
        }
    }
}

/** Agents offered in setup/UI. CLAUDE_CODE and HERMES are retired and intentionally absent. */
val SELECTABLE_AGENT_KINDS: List<AgentKind> = listOf(
    AgentKind.OPENCODE,
    AgentKind.DEEPSEEK_HARNESS,
    AgentKind.ANTIGRAVITY,
    AgentKind.LOCAL_GGUF,
)

/** Whether an agent can answer right now, for honest picker status labels. */
enum class AgentReadiness { READY, NOT_INSTALLED, NOT_SIGNED_IN, NO_MODEL }

fun agentReadiness(
    kind: AgentKind,
    installed: Boolean,
    antigravitySignedIn: Boolean,
    hasLocalModel: Boolean,
): AgentReadiness = when (kind) {
    AgentKind.OPENCODE, AgentKind.DEEPSEEK_HARNESS ->
        if (installed) AgentReadiness.READY else AgentReadiness.NOT_INSTALLED
    AgentKind.ANTIGRAVITY -> when {
        !installed -> AgentReadiness.NOT_INSTALLED
        !antigravitySignedIn -> AgentReadiness.NOT_SIGNED_IN
        else -> AgentReadiness.READY
    }
    AgentKind.LOCAL_GGUF ->
        if (hasLocalModel) AgentReadiness.READY else AgentReadiness.NO_MODEL
    else -> AgentReadiness.NOT_INSTALLED
}

/** One selectable brain/model for the active agent, shown in the chat model picker. */
data class ModelChoice(
    val id: String,
    val displayName: String = id,
    val isFree: Boolean = false,
)

/**
 * Builds the chat model-picker list: dedupes by id, always keeps the current
 * model selectable even when discovery did not return it, filters by the
 * search query, and puts the active model first, then free models, then A-Z.
 */
fun modelChoices(
    currentId: String,
    discovered: List<ModelChoice>,
    query: String = "",
): List<ModelChoice> {
    val current = currentId.trim()
    val byId = LinkedHashMap<String, ModelChoice>()
    for (choice in discovered) {
        val id = choice.id.trim()
        if (id.isNotEmpty() && id !in byId) {
            byId[id] = choice.copy(id = id, displayName = choice.displayName.ifBlank { id })
        }
    }
    if (current.isNotEmpty() && current !in byId) {
        byId[current] = ModelChoice(current)
    }
    val q = query.trim()
    return byId.values
        .filter { q.isBlank() || it.id.contains(q, ignoreCase = true) || it.displayName.contains(q, ignoreCase = true) }
        .sortedWith(
            compareByDescending<ModelChoice> { it.id == current }
                .thenByDescending { it.isFree }
                .thenBy { it.displayName.lowercase(Locale.ROOT) },
        )
}

/** True for the on-device GGUF agent: no runtime bundle, provider or API key. */
val AgentKind.isLocalGguf: Boolean get() = this == AgentKind.LOCAL_GGUF

/** True for the remote Hermes agent: no runtime bundle or provider profile. */
val AgentKind.isHermes: Boolean get() = this == AgentKind.HERMES

/** Agents that chat without the Linux runtime bundle or a provider profile. */
val AgentKind.isBundleFree: Boolean get() = isLocalGguf || isHermes

/**
 * Curated free providers, in recommendation order. Paid presets (Anthropic,
 * DeepSeek, Kimi, OpenCode Go) stay in the enum so saved profiles still load,
 * but they are no longer offered; Custom API remains for any other endpoint.
 */
val FREE_PROVIDERS: List<ProviderKind> = listOf(
    ProviderKind.NVIDIA_NIM,
    ProviderKind.GEMINI,
    ProviderKind.KILO,
    ProviderKind.LLM_ROUTER,
    ProviderKind.ZAI,
    ProviderKind.GROQ,
    ProviderKind.CUSTOM,
)

/** Provider kinds usable with [AgentKind.OPENCODE]: key-based only, no Claude subscription login. */
val OPENCODE_PROVIDERS: Set<ProviderKind> = FREE_PROVIDERS.toSet()

/** Provider kinds usable with [AgentKind.DEEPSEEK_HARNESS]. Claude OAuth login has no dsh equivalent. */
val DEEPSEEK_HARNESS_PROVIDERS: Set<ProviderKind> = FREE_PROVIDERS.toSet()

val DSH_PROTOCOL_PROVIDERS: Set<ProviderKind> = setOf(
    ProviderKind.KIMI,
    ProviderKind.OPENCODE_ZEN,
    ProviderKind.NVIDIA_NIM,
    ProviderKind.GEMINI,
    ProviderKind.GROQ,
    ProviderKind.CUSTOM,
)

fun defaultDshApiForProvider(kind: ProviderKind): String = when (kind) {
    ProviderKind.OPENCODE_ZEN -> "openai-responses"
    ProviderKind.OPENCODE_GO -> "anthropic-messages"
    ProviderKind.NVIDIA_NIM, ProviderKind.GEMINI, ProviderKind.GROQ, ProviderKind.KILO, ProviderKind.ZAI -> "openai-completions"
    else -> "anthropic-messages"
}

/**
 * Best-effort protocol choice for a user-entered custom gateway URL.
 * The picker remains editable because a URL alone cannot prove a gateway's wire format.
 */
fun inferredDshApiForUrl(baseUrl: String): String {
    val normalized = baseUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
    return when {
        normalized.endsWith("/responses") -> "openai-responses"
        normalized.endsWith("/chat/completions") -> "openai-completions"
        "/anthropic" in normalized || "api.anthropic.com" in normalized ||
            normalized.endsWith("/messages") -> "anthropic-messages"
        // OpenAI-compatible gateways commonly expose a versioned root (…/v1) or an
        // explicit OpenAI root such as Gemini's …/v1beta/openai. The latter used to
        // fall through to Anthropic and silently overwrite the user's picker choice.
        normalized.endsWith("/v1") || normalized.endsWith("/openai") -> "openai-completions"
        else -> "anthropic-messages"
    }
}

/** Canonical gateway-protocol id, or null when a stored value is not a known protocol. */
fun normalizedGatewayApi(value: String): String? = when (value.trim().lowercase(Locale.ROOT)) {
    "anthropic-messages" -> "anthropic-messages"
    "openai-completions" -> "openai-completions"
    "openai-responses" -> "openai-responses"
    else -> null
}

/**
 * Resolves the wire protocol that will actually be used for this saved profile.
 *
 * A protocol the user picked for a selectable gateway provider (Custom API, Kimi)
 * is part of the provider profile, not of one coding agent: validation, model
 * discovery and both agent runtimes must honour the same choice. Previously the
 * choice was only honoured for DeepSeek Harness, so the same profile silently
 * fell back to the provider's Anthropic default everywhere else.
 */
@Suppress("UNUSED_PARAMETER") // agent kept for call-site clarity; protocol belongs to the profile
fun providerProtocolForAgent(profile: ProviderProfile, agent: AgentKind): ProviderProtocol {
    if (profile.kind.fixedProtocol) {
        return when (defaultDshApiForProvider(profile.kind)) {
            "openai-completions" -> ProviderProtocol.OPENAI_CHAT
            "openai-responses" -> ProviderProtocol.OPENAI_RESPONSES
            else -> profile.kind.protocol
        }
    }
    if (profile.kind !in DSH_PROTOCOL_PROVIDERS) {
        return profile.kind.protocol
    }
    return when (normalizedGatewayApi(profile.dshApi)) {
        "openai-completions" -> ProviderProtocol.OPENAI_CHAT
        "openai-responses" -> ProviderProtocol.OPENAI_RESPONSES
        "anthropic-messages" -> ProviderProtocol.ANTHROPIC_GATEWAY
        // Blank/unknown stored values keep the provider's own default instead of
        // inventing a protocol; the picker only ever writes the three ids above.
        else -> profile.kind.protocol
    }
}

/**
 * Provider choices shown for the selected coding agent. OpenCode Zen is no longer offered: its
 * gateway does not permit use from third-party clients. The enum entry stays so saved profiles
 * still load; [AppPreferences.loadProvider] moves them to the agent's default provider.
 */
fun providersForAgent(agent: AgentKind): List<ProviderKind> = when (agent) {
    AgentKind.OPENCODE, AgentKind.DEEPSEEK_HARNESS -> FREE_PROVIDERS
    AgentKind.CLAUDE_CODE -> ProviderKind.entries.filterNot { it == ProviderKind.OPENCODE_ZEN }
    AgentKind.ANTIGRAVITY -> emptyList()
    AgentKind.LOCAL_GGUF -> emptyList()
    AgentKind.HERMES -> emptyList()
}

data class ProviderProfile(
    val kind: ProviderKind,
    val baseUrl: String = kind.defaultBaseUrl,
    val model: String = kind.defaultModel,
    val hasSecret: Boolean = false,
    /** dsh custom-route wire protocol for CUSTOM: anthropic-messages | openai-completions | openai-responses. */
    val dshApi: String = defaultDshApiForProvider(kind),
    /** Comma-separated OpenRouter provider slugs, tried in order. Blank keeps automatic routing. */
    val openRouterProviderOrder: String = "",
    /** Whether OpenRouter may use providers outside [openRouterProviderOrder]. */
    val openRouterAllowFallbacks: Boolean = true,
    val customHeaders: String = "",
) {
    /** Effective base URL: fixed kinds always resolve to their constant, ignoring stored drift. */
    val resolvedBaseUrl: String get() = if (kind.fixedBaseUrl) kind.defaultBaseUrl else baseUrl

    val openRouterProviders: List<String>
        get() = openRouterProviderOrder.split(',')
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinct()
}

/**
 * Canonical form of a provider base URL for credential binding: scheme and
 * host lowercased, default ports and trailing slashes removed. Path case is
 * preserved because some gateways route case-sensitively.
 */
fun normalizedProviderBaseUrl(kind: ProviderKind, baseUrl: String): String {
    val raw = (if (kind.fixedBaseUrl) kind.defaultBaseUrl else baseUrl).trim().trimEnd('/')
    if (raw.isBlank()) return ""
    val schemeEnd = raw.indexOf("://")
    if (schemeEnd < 0) return raw.lowercase(Locale.ROOT)
    val scheme = raw.substring(0, schemeEnd).lowercase(Locale.ROOT)
    val rest = raw.substring(schemeEnd + 3)
    val pathStart = rest.indexOf('/')
    val authority = if (pathStart < 0) rest else rest.substring(0, pathStart)
    val path = if (pathStart < 0) "" else rest.substring(pathStart).trimEnd('/')
    val hostPort = authority.substringAfterLast('@')
    val host = hostPort.substringBefore(':').lowercase(Locale.ROOT)
    val port = hostPort.substringAfter(':', "")
    val isDefaultPort = (scheme == "https" && port == "443") || (scheme == "http" && port == "80")
    val authorityOut = if (port.isBlank() || isDefaultPort) host else "$host:$port"
    return "$scheme://$authorityOut$path"
}

/**
 * Vault scope for a provider's API keys. Keys are bound to the exact base URL
 * they were saved for, so editing the endpoint can never send a key saved for
 * one host to another. Fixed-URL providers keep the plain kind scope, which
 * also keeps their previously saved keys working. Keys saved before this
 * binding existed under the plain kind scope are deliberately not picked up
 * for editable-URL providers; the user re-enters the key once per endpoint.
 */
fun apiKeyVaultId(kind: ProviderKind, baseUrl: String): String {
    val normalized = normalizedProviderBaseUrl(kind, baseUrl)
    if (kind.fixedBaseUrl || normalized.isBlank()) return kind.name
    val digest = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(Charsets.UTF_8))
    val suffix = digest.take(8).joinToString("") { "%02x".format(it) }
    return "${kind.name}@$suffix"
}

val ProviderProfile.apiKeyVaultId: String get() = apiKeyVaultId(kind, baseUrl)

/** Parses the same newline-delimited HTTP header format that Claude Code accepts. */
internal fun parseCustomProviderHeaders(text: String): Map<String, String>? {
    val headers = linkedMapOf<String, String>()
    val names = mutableSetOf<String>()
    val headerName = Regex("[!#\$%&'*+.^_`|~0-9A-Za-z-]+")
    for (line in text.lineSequence().filter(String::isNotBlank)) {
        val separator = line.indexOf(':')
        if (separator <= 0) return null
        val name = line.substring(0, separator).trim()
        val value = line.substring(separator + 1).trim(' ', '\t')
        if (!headerName.matches(name) || value.isEmpty() ||
            name.lowercase(Locale.ROOT) in setOf("host", "content-length", "content-type", "cookie") ||
            value.any { it != '\t' && it !in ' '..'~' } ||
            !names.add(name.lowercase(Locale.ROOT))
        ) return null
        headers[name] = value
    }
    return headers
}

enum class ProjectKind { PROJECT, QUICK_PROJECT }

enum class ProjectType { GENERAL, ANDROID }

enum class AndroidTemplate(val label: String) {
    COMPOSE("Jetpack Compose"),
    XML("Kotlin + XML"),
}

data class Project(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val description: String,
    val language: String,
    val slug: String = projectSlug(name),
    val rootPath: String = "",
    val updatedAtMillis: Long = System.currentTimeMillis(),
    val kind: ProjectKind = ProjectKind.PROJECT,
    val type: ProjectType = ProjectType.GENERAL,
    val androidTemplate: AndroidTemplate? = null,
) {
    val formattedUpdatedAt: String
        get() {
            val diff = System.currentTimeMillis() - updatedAtMillis
            val seconds = diff / 1000
            val minutes = seconds / 60
            val hours = minutes / 60
            val days = hours / 24

            return when {
                diff < 0 || seconds < 60 -> "Just now"
                minutes < 60 -> "${minutes}m ago"
                hours < 24 -> "${hours}h ago"
                days == 1L -> "Yesterday"
                days < 7 -> "${days}d ago"
                else -> {
                    val sdf = java.text.SimpleDateFormat("MMM d", java.util.Locale.getDefault())
                    sdf.format(java.util.Date(updatedAtMillis))
                }
            }
        }
}

fun projectSlug(name: String): String {
    val ascii = Normalizer.normalize(name, Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "")
        .lowercase(Locale.US)
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
        .take(48)
        .trimEnd('-')
    return ascii.ifBlank { "project" }
}

data class QuickChatIdentity(val displayName: String, val slug: String)

fun generateQuickChatIdentity(usedSlugs: Set<String>, random: Random = Random.Default): QuickChatIdentity {
    val adjectives = listOf("bright", "calm", "clever", "curious", "gentle", "nimble", "quiet", "swift", "wise", "bold")
    val pioneers = listOf("turing", "lovelace", "hopper", "tesla", "curie", "ramanujan", "bose", "kalam", "faraday", "darwin")
    repeat(20) {
        val base = "${adjectives.random(random)}-${pioneers.random(random)}"
        if (base !in usedSlugs) return QuickChatIdentity(base.toDisplayName(), base)
    }
    val base = "${adjectives.random(random)}-${pioneers.random(random)}"
    val slug = generateSequence(2) { it + 1 }.map { "$base-$it" }.first { it !in usedSlugs }
    return QuickChatIdentity(slug.toDisplayName(), slug)
}

private fun String.toDisplayName(): String = split('-').joinToString(" ") { word ->
    word.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
}

data class WorkspaceEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val depth: Int,
    val sizeBytes: Long = 0,
    /** Null until the directory's direct children have been counted off the UI thread. */
    val childCount: Int? = null,
)

enum class RiskLevel { SAFE, REVIEW, HIGH }

/**
 * Optional development toolchains the user can pick during onboarding.
 * Node.js, npm, Git, and Claude Code itself are always installed because the
 * agent runtime depends on them; these stacks add heavier extras on demand.
 */
enum class DevStack(
    val label: String,
    val description: String,
    val installsSummary: String,
) {
    WEB(
        "Web (JavaScript / TypeScript)",
        "Websites and web apps with HTML, CSS, and JS frameworks.",
        "Node.js and npm (already included)",
    ),
    PYTHON(
        "Python",
        "Scripts, automation, data work, and Python backends.",
        "python3, pip, venv, and build tools",
    ),
    ANDROID(
        "Android (Java / Kotlin)",
        "Build Android app projects and install them directly on this phone.",
        "JDK 17, ARM64 Android SDK 36, Build Tools 35, Gradle 8.14.3, and an offline Maven cache",
    ),
    CPP(
        "C / C++",
        "Fast compiled programs, algorithms, and systems code.",
        "gcc, g++, make, cmake, gdb",
    ),
    PHP(
        "PHP",
        "Websites and apps with PHP — classic sites and Laravel projects.",
        "php-cli, common extensions, and Composer",
    ),
}

data class ToolRequest(
    val approvalId: String = UUID.randomUUID().toString(),
    val sessionId: String,
    val toolName: String,
    val explanation: String,
    val affectedPaths: List<String> = emptyList(),
    val commandPreview: String? = null,
    val risk: RiskLevel,
    /** Unified-diff style preview shown in the approval card, when the action edits files. */
    val diffPreview: String? = null,
    /** Whether the card may offer "allow always for this session" (light agent file/web tools). */
    val allowAlways: Boolean = false,
)

sealed interface RuntimeEvent {
    val sessionId: String

    data class SessionStarted(override val sessionId: String) : RuntimeEvent
    data class AssistantDelta(override val sessionId: String, val text: String) : RuntimeEvent
    data class ReasoningProgress(override val sessionId: String, val estimatedTokens: Int) : RuntimeEvent
    data class ReasoningSummary(
        override val sessionId: String,
        val summary: String,
        val blockId: Long,
        val startsNewBlock: Boolean = false,
        val isFinal: Boolean = false,
    ) : RuntimeEvent
    data class ToolStarted(
        override val sessionId: String,
        val toolName: String,
        val detail: String,
    ) : RuntimeEvent
    data class ToolProgress(
        override val sessionId: String,
        val toolName: String,
        val detail: String,
    ) : RuntimeEvent
    data class RuntimeLog(
        override val sessionId: String,
        val title: String,
        val detail: String,
    ) : RuntimeEvent
    data class ToolRequested(override val sessionId: String, val request: ToolRequest) : RuntimeEvent
    data class ToolApproved(override val sessionId: String, val approvalId: String) : RuntimeEvent
    data class ToolRejected(override val sessionId: String, val approvalId: String) : RuntimeEvent
    data class ToolCompleted(override val sessionId: String, val toolName: String, val summary: String) : RuntimeEvent
    data class FilesChanged(override val sessionId: String, val changes: List<ChangeItem>) : RuntimeEvent {
        val paths: List<String> get() = changes.map { it.path }
    }
    data class PreviewStarted(override val sessionId: String, val url: String) : RuntimeEvent
    /**
     * Final work summary from the light agent. Token fields are null when the
     * provider sent no usage data; the UI must not invent numbers.
     */
    data class UsageSummary(
        override val sessionId: String,
        val elapsedMillis: Long,
        val promptTokens: Int? = null,
        val completionTokens: Int? = null,
        val cachedTokens: Int? = null,
    ) : RuntimeEvent
    data class SessionCompleted(override val sessionId: String) : RuntimeEvent
    data class SessionFailed(override val sessionId: String, val reason: String) : RuntimeEvent
}

/**
 * True when a session has visibly started working: assistant text, any tool
 * activity, file changes, or a preview. Re-running the whole prompt after
 * this point could repeat edits and commands, so API-key failover must not
 * restart the session once this is true. Reasoning alone has no side
 * effects and does not count.
 */
fun runtimeEventImpliesProgress(event: RuntimeEvent): Boolean = when (event) {
    is RuntimeEvent.AssistantDelta -> event.text.isNotBlank()
    is RuntimeEvent.ToolStarted,
    is RuntimeEvent.ToolProgress,
    is RuntimeEvent.ToolRequested,
    is RuntimeEvent.ToolApproved,
    is RuntimeEvent.ToolCompleted,
    is RuntimeEvent.FilesChanged,
    is RuntimeEvent.PreviewStarted -> true
    else -> false
}

/**
 * Narrow API-key failure detection for key failover. Bare words like
 * "expired", "quota", or "authentication" also appear in unrelated errors
 * (and in assistant text about other systems), so only concrete credential
 * rejections and HTTP auth/rate-limit statuses count.
 */
fun isApiKeyFailureReason(reason: String): Boolean {
    val value = reason.lowercase(Locale.ROOT)
    if (Regex("""\bhttp\s*(401|403|429)\b""").containsMatchIn(value)) return true
    if (Regex("""\b(401|403|429)\b.*\b(unauthorized|forbidden|too many requests)\b""").containsMatchIn(value)) return true
    val markers = listOf(
        "invalid api key", "api key is invalid", "api key invalid",
        "rejected the saved api key", "api key was rejected", "api key rejected",
        "no api key", "api key is missing", "missing api key",
        "api key expired", "api key has expired", "key expired", "key revoked",
        "user not found", "unauthorized", "authentication failed",
        "authentication error", "invalid authentication", "invalid credentials",
        "rate limit", "rate-limit", "quota exceeded", "insufficient quota",
        "out of credits", "insufficient credits", "insufficient balance",
    )
    return markers.any { it in value }
}

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val fromUser: Boolean,
    val text: String,
    val createdAt: Instant = Instant.now(),
    val attachments: List<ChatAttachment> = emptyList(),
    val workItems: List<ActivityItem> = emptyList(),
    val workedMillis: Long = 0L,
)

data class ChatAttachment(
    val id: String = UUID.randomUUID().toString(),
    val displayName: String,
    val relativePath: String,
    val mimeType: String,
    val sizeBytes: Long,
)

data class ProjectChat(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "New chat",
    val createdAtMillis: Long = System.currentTimeMillis(),
    val updatedAtMillis: Long = System.currentTimeMillis(),
)

enum class DiffLineType { CONTEXT, ADDITION, DELETION, INFO }

data class DiffLine(
    val type: DiffLineType,
    val text: String,
    val oldLine: Int? = null,
    val newLine: Int? = null,
)

data class ChangeItem(
    val path: String,
    val additions: Int,
    val deletions: Int,
    val diffLines: List<DiffLine> = emptyList(),
    val binary: Boolean = false,
    val accepted: Boolean? = null,
)

data class ActivityItem(
    val title: String,
    val detail: String,
    val isComplete: Boolean = true,
    val isCommand: Boolean = false,
)
