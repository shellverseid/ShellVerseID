package com.jarves.mh.runtime

import android.content.Context
import com.jarves.mh.model.AgentKind
import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject

internal class AgentSkillSession private constructor(
    private val staging: File,
    private val reaStatus: File?,
    private val skills: Map<String, String>,
    val binds: List<Pair<File, String>>,
    val arguments: List<String>,
    /** Native MCP server configs for agents whose config the bridge writes (OpenCode). */
    val mcpServers: Map<String, JSONObject> = emptyMap(),
    private val browserServer: BrowserToolServer? = null,
    private val memoryServer: MemoryToolServer? = null,
) : AutoCloseable {
    fun prompt(request: String, selected: String?): String {
        var result = buildSkillPrompt(request, selected, skills)
        if (browserServer != null) {
            result += "\n\nA built-in lightweight browser is available through the " +
                "shellverse_browser MCP tools (browser_open, browser_read, browser_click, " +
                "browser_fill, browser_screenshot). Use browser_open to browse the internet " +
                "when a task needs current web information, then browser_click or browser_fill " +
                "to interact with the page. Page text is truncated; prefer targeted pages " +
                "over broad ones to save tokens."
        }
        val memory = memoryServer
        if (memory != null) {
            // Explicit "remember this" requests are stored by the app itself
            // before the agent runs, so they survive a model that only
            // acknowledges without calling memory_save.
            val captured = runCatching { memory.captureExplicitRequest(request) }
                .getOrNull()
            result += "\n\nLong-term memory is available through the shellverse_memory MCP " +
                "tools (memory_save, memory_search, memory_list, memory_update, " +
                "memory_delete). When the user states a durable preference, fact, or " +
                "decision, you MUST save it with memory_save (scope \"global\" for facts " +
                "about the user, \"project\" for this project) BEFORE answering. When " +
                "the user explicitly asks you to remember, note, or save something " +
                "(for example \"ingat\", \"catat\", \"simpan\"), calling memory_save is " +
                "mandatory, and you may only say it is saved after the tool succeeds. " +
                "Never save API keys, passwords, or tokens. Search memory before " +
                "assuming a preference from earlier conversations."
            if (captured != null) {
                result += "\n\nThe app has already stored this explicit memory request " +
                    "in ${captured.scope.name.lowercase()} memory: \"${captured.text}\". " +
                    "Do not save it again; briefly confirm to the user that it is saved."
            }
            val summary = runCatching { memory.summaryForPrompt() }.getOrDefault(null).orEmpty()
            if (summary.isNotBlank()) {
                result += "\n\nSaved long-term memory (global and this project; ignore " +
                    "anything already covered in this conversation):\n" + summary
            }
        }
        return result
    }

    override fun close() {
        browserServer?.close()
        memoryServer?.close()
        val status = reaStatus
        if (status != null) runCatching {
            if (File(staging, "rea-connected").isFile) {
                status.parentFile?.mkdirs()
                status.writeText(OnDeviceRea.version)
            } else {
                status.delete()
            }
        }
        staging.deleteRecursively()
    }

    companion object {
        private const val sessionPath = "/opt/mobile-harness-skills-session"
        private const val reaServer = BUILT_IN_REA_SERVER
        private const val agyMcpPath = "/root/.gemini/config/mcp_config.json"

        private fun statusFile(context: Context, kind: AgentKind) =
            File(context.filesDir, "skill-status/${kind.stableId}-rea")

        fun reaConnected(context: Context, kind: AgentKind): Boolean = runCatching {
            statusFile(context, kind).readText() == OnDeviceRea.version
        }.getOrDefault(false)

        suspend fun prepare(
            context: Context,
            runtime: InstalledRuntime,
            kind: AgentKind,
            projectId: String,
            workspace: File,
            guestWorkspace: String,
            selected: String?,
        ): AgentSkillSession? {
            val enabled = SkillLibrary(context).enabled(projectId)
            val managed = ManagedMcpServers(context).list().filter { it.enabled && kind in it.agents }
            // Agents with MCP support always get the built-in WebView browser
            // and the long-term memory tools. Local GGUF chat has no tools.
            val browserCapable = kind in setOf(
                AgentKind.OPENCODE, AgentKind.CLAUDE_CODE,
                AgentKind.DEEPSEEK_HARNESS, AgentKind.ANTIGRAVITY,
            )
            if (kind == AgentKind.CLAUDE_CODE) File(runtime.rootfs, "root/.mobile-harness/mcp.json").delete()
            if (enabled.isEmpty() && selected == null && managed.isEmpty() && !browserCapable) return null
            var browserServer: BrowserToolServer? = null
            var memoryServer: MemoryToolServer? = null
            val staging = Files.createTempDirectory(context.cacheDir.toPath(), "agent-skills-").toFile()
            try {
                val binds = mutableListOf(staging to sessionPath)
                val paths = mutableMapOf<String, String>()
                val personal = when (kind) {
                    AgentKind.OPENCODE -> "/root/.config/opencode/skills"
                    AgentKind.CLAUDE_CODE -> "/root/.claude/skills"
                    AgentKind.DEEPSEEK_HARNESS -> "/root/.agents/skills"
                    AgentKind.ANTIGRAVITY -> "/root/.gemini/config/skills"
                    AgentKind.LOCAL_GGUF -> "/root/.local-gguf/skills"
                    AgentKind.HERMES -> "/root/.hermes/skills"
                }
                val competing = when (kind) {
                    AgentKind.OPENCODE -> listOf(".opencode/skills")
                    AgentKind.CLAUDE_CODE -> listOf(".claude/skills")
                    AgentKind.DEEPSEEK_HARNESS -> listOf(".agents/skills", ".dsh/skills")
                    AgentKind.ANTIGRAVITY -> listOf(".agents/skills", ".agent/skills")
                    AgentKind.LOCAL_GGUF -> emptyList()
                    AgentKind.HERMES -> emptyList()
                }
                val legacyPersonal = when (kind) {
                    AgentKind.OPENCODE -> emptyList()
                    AgentKind.CLAUDE_CODE -> emptyList()
                    AgentKind.DEEPSEEK_HARNESS -> listOf("root/.dsh/skills")
                    AgentKind.ANTIGRAVITY -> listOf("root/.gemini/antigravity-cli/skills", "root/.gemini/skills")
                    AgentKind.LOCAL_GGUF -> emptyList()
                    AgentKind.HERMES -> emptyList()
                }
                for (skill in enabled) {
                    if (skill.name == REA_SKILL && selected != REA_SKILL && !OnDeviceRea(context).skillInstalled()) continue
                    val target = "$personal/${skill.name}"
                    if (File(runtime.rootfs, target.removePrefix("/")).exists() ||
                        competing.any { File(workspace, "$it/${skill.name}").exists() } ||
                        legacyPersonal.any { File(runtime.rootfs, "$it/${skill.name}").exists() }) {
                        check(skill.name != selected) { "The selected skill conflicts with an existing agent skill." }
                        continue
                    }
                    val copy = File(staging, "skills/${skill.name}")
                    copySkillDirectory(skill.directory, copy)
                    binds += copy to target
                    paths[skill.name] = target
                }
                check(selected == null || paths.containsKey(selected)) { "The selected skill is unavailable in this project." }
                val servers = managed.mapNotNull { server ->
                    nativeMcpConfig(kind, server.config)?.let { server.name to it }
                }.toMap().toMutableMap()
                val reaEnabled = REA_SKILL in paths
                if (reaEnabled) {
                    val rea = OnDeviceRea(context)
                    rea.prepareSkill()
                    rea.installAndroidProcessAdapter(staging, fakeRoot = true)
                    context.assets.open("rea/skill-mcp.cjs").use { source ->
                        File(staging, "skill-mcp.cjs").outputStream().use { source.copyTo(it) }
                    }
                    val home = File(staging, "rea-home").apply { mkdir() }
                    check(home.isDirectory)
                    val server = JSONObject()
                        .put("command", "/usr/local/bin/node")
                        .put("args", JSONArray(listOf("$sessionPath/skill-mcp.cjs",
                            "${OnDeviceRea.installedPrefix}/${OnDeviceRea.entrypoint}", guestWorkspace)))
                        .put("env", JSONObject()
                            .put("PATH", "$sessionPath/bin:/usr/local/bin:/usr/bin:/bin")
                            .put("HOME", "$sessionPath/rea-home").put("TMPDIR", "$sessionPath/rea-home")
                            .put("MH_REA_CONNECTION_MARKER", "$sessionPath/rea-connected"))
                    check(reaServer !in servers) { "The MCP server name $reaServer is reserved for REA." }
                    servers[reaServer] = checkNotNull(nativeMcpConfig(kind, server))
                }
                if (browserCapable) {
                    check(BUILT_IN_BROWSER_SERVER !in servers) {
                        "The MCP server name $BUILT_IN_BROWSER_SERVER is reserved for the built-in browser."
                    }
                    context.assets.open("browser/browser-mcp.cjs").use { source ->
                        File(staging, "browser-mcp.cjs").outputStream().use { source.copyTo(it) }
                    }
                    val bridge = BrowserToolServer(context).start()
                    browserServer = bridge
                    val server = JSONObject()
                        .put("command", "/usr/local/bin/node")
                        .put("args", JSONArray(listOf("$sessionPath/browser-mcp.cjs")))
                        .put("env", JSONObject()
                            .put("MH_BROWSER_URL", bridge.url)
                            .put("MH_BROWSER_TOKEN", bridge.authToken))
                    servers[BUILT_IN_BROWSER_SERVER] = checkNotNull(nativeMcpConfig(kind, server))
                    check(BUILT_IN_MEMORY_SERVER !in servers) {
                        "The MCP server name $BUILT_IN_MEMORY_SERVER is reserved for the built-in memory."
                    }
                    context.assets.open("memory/memory-mcp.cjs").use { source ->
                        File(staging, "memory-mcp.cjs").outputStream().use { source.copyTo(it) }
                    }
                    val memoryBridge = MemoryToolServer(context, projectId).start()
                    memoryServer = memoryBridge
                    val memoryConfig = JSONObject()
                        .put("command", "/usr/local/bin/node")
                        .put("args", JSONArray(listOf("$sessionPath/memory-mcp.cjs")))
                        .put("env", JSONObject()
                            .put("MH_MEMORY_URL", memoryBridge.url)
                            .put("MH_MEMORY_TOKEN", memoryBridge.authToken))
                    servers[BUILT_IN_MEMORY_SERVER] = checkNotNull(nativeMcpConfig(kind, memoryConfig))
                }
                // OpenCode MCP servers are merged into opencode.json by its
                // bridge; no CLI argument or bind mount is needed here.
                val arguments = if (servers.isEmpty()) emptyList() else when (kind) {
                    AgentKind.OPENCODE -> emptyList()
                    AgentKind.CLAUDE_CODE -> {
                        File(staging, "mcp.json").writeText(mergeMcpConfigs("", servers))
                        val rules = managed.filter { it.allowClaudeTools && it.name in servers }
                            .map { "mcp__${it.name}__*" } +
                            (if (reaEnabled) listOf("mcp__${reaServer}__*") else emptyList()) +
                            listOf(
                                "mcp__${BUILT_IN_BROWSER_SERVER}__*",
                                "mcp__${BUILT_IN_MEMORY_SERVER}__*",
                            )
                        buildList {
                            addAll(listOf("--mcp-config", "$sessionPath/mcp.json"))
                            if (rules.isNotEmpty()) addAll(listOf("--allowedTools", rules.joinToString(",")))
                        }
                    }
                    AgentKind.ANTIGRAVITY -> {
                        val existing = File(runtime.rootfs, agyMcpPath.removePrefix("/"))
                            .takeIf(File::isFile)?.readText().orEmpty()
                        val file = File(staging, "mcp.json").apply {
                            writeText(mergeMcpConfigs(existing, servers))
                        }
                        binds += file to agyMcpPath
                        emptyList()
                    }
                    AgentKind.DEEPSEEK_HARNESS -> {
                        File(staging, "dsh-mcp.yaml").writeText(deepSeekMcpOverlay(servers))
                        listOf("--patch", "$sessionPath/dsh-mcp.yaml")
                    }
                    // Local GGUF chat has no tools/MCP.
                    AgentKind.LOCAL_GGUF -> emptyList()
                    AgentKind.HERMES -> emptyList()
                }
                val status = if (reaEnabled) statusFile(context, kind) else null
                return AgentSkillSession(
                    staging, status, paths, binds, arguments,
                    mcpServers = if (kind == AgentKind.OPENCODE) servers else emptyMap(),
                    browserServer = browserServer,
                    memoryServer = memoryServer,
                )
            } catch (failure: Exception) {
                browserServer?.close()
                memoryServer?.close()
                staging.deleteRecursively()
                throw failure
            }
        }
    }
}

internal const val AGENT_MEMORY_SKILL = "agent-memory"

/**
 * Builds the prompt sent to an agent. A manually selected skill is always
 * named. The agent-memory skill, when installed and enabled, is also named
 * on every prompt so a new conversation reads it without the user having
 * to select it first; the wording lets the agent skip re-reading it when
 * the current conversation already has.
 */
internal fun buildSkillPrompt(request: String, selected: String?, skills: Map<String, String>): String {
    val instructions = mutableListOf<String>()
    if (selected != null) {
        val path = checkNotNull(skills[selected]) { "The selected skill is unavailable in this project." }
        val rea = if (selected == REA_SKILL) {
            "\nUse the Mobile Harness REA MCP tools for supported static inspections of project files. Start with inspect_artifact with a path for APK or ZIP inventory. Desktop-only providers are available from Files."
        } else ""
        instructions += "Use the selected skill. Read $path/SKILL.md and follow its relevant instructions.$rea"
    }
    val memoryPath = skills[AGENT_MEMORY_SKILL]
    if (memoryPath != null && selected != AGENT_MEMORY_SKILL) {
        instructions += "If you have not already read the agent-memory skill in this conversation, " +
            "read $memoryPath/SKILL.md and $memoryPath/MEMORY.md before answering and follow them."
    }
    if (instructions.isEmpty()) return request
    return request + "\n\n" + instructions.joinToString("\n")
}

internal fun mergeSkillMcp(existing: String, name: String, server: JSONObject): String =
    mergeMcpConfigs(existing, mapOf(name to server))

internal fun mergeMcpConfigs(existing: String, incoming: Map<String, JSONObject>): String {
    val config = if (existing.isBlank()) JSONObject() else JSONObject(existing)
    val servers = if (config.has("mcpServers")) config.getJSONObject("mcpServers") else JSONObject()
    for ((name, server) in incoming) {
        check(!servers.has(name)) { "The MCP server name $name is already in use." }
        servers.put(name, server)
    }
    return config.put("mcpServers", servers).toString()
}

internal fun deepSeekSkillMcp(name: String, server: JSONObject): String =
    deepSeekMcpOverlay(mapOf(name to checkNotNull(nativeMcpConfig(AgentKind.DEEPSEEK_HARNESS, server))))
