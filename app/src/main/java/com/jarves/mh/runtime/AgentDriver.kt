package com.jarves.mh.runtime

import com.jarves.mh.model.AgentKind
import com.jarves.mh.model.SELECTABLE_AGENT_KINDS

/** Features exposed by an agent without teaching shared UI about a concrete CLI. */
enum class AgentCapability {
    API_KEY,
    ACCOUNT_LOGIN,
    PROVIDER_PICKER,
    MODEL_PICKER,
    REASONING_EFFORT,
    RESUME,
    INTERACTIVE_APPROVALS,
    /** On-device GGUF model import/settings instead of provider + API key. */
    LOCAL_MODEL,
    /** Remote Hermes server URL + API key settings instead of a provider profile. */
    REMOTE_SERVER,
}

interface AgentDriver {
    val kind: AgentKind
    val runtime: RuntimeBridge
    val capabilities: Set<AgentCapability>
    fun isInstalled(installer: RuntimeInstaller): Boolean = installer.isAgentInstalled(kind)
    suspend fun install(installer: RuntimeInstaller, onProgress: suspend (RuntimeInstallProgress) -> Unit) =
        installer.ensureAgentInstalled(kind, onProgress)
}

private class BuiltInAgentDriver(
    override val kind: AgentKind,
    override val runtime: RuntimeBridge,
    override val capabilities: Set<AgentCapability>,
) : AgentDriver

/**
 * Local GGUF driver. There is no Linux agent bundle to download: "installed"
 * means a model has been imported (native inference ships with the app), and
 * install() is a no-op so setup flows never trigger a runtime download.
 */
/**
 * Remote Hermes driver. The agent runs on the user's own server, so there is
 * no bundle to download: "installed" means a server URL has been saved, and
 * install() is a no-op so setup flows never trigger a runtime download.
 */
private class HermesAgentDriver(
    override val runtime: RuntimeBridge,
    private val hasServerConfig: () -> Boolean,
) : AgentDriver {
    override val kind: AgentKind = AgentKind.HERMES
    override val capabilities: Set<AgentCapability> = setOf(AgentCapability.REMOTE_SERVER)
    override fun isInstalled(installer: RuntimeInstaller): Boolean = hasServerConfig()
    override suspend fun install(
        installer: RuntimeInstaller,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        onProgress(RuntimeInstallProgress("Hermes", 1f, event = RuntimeInstallEvent.COMPLETED))
    }
}

private class LocalGgufAgentDriver(
    override val runtime: RuntimeBridge,
    private val hasImportedModel: () -> Boolean,
) : AgentDriver {
    override val kind: AgentKind = AgentKind.LOCAL_GGUF
    override val capabilities: Set<AgentCapability> = setOf(AgentCapability.LOCAL_MODEL)
    override fun isInstalled(installer: RuntimeInstaller): Boolean = hasImportedModel()
    override suspend fun install(
        installer: RuntimeInstaller,
        onProgress: suspend (RuntimeInstallProgress) -> Unit,
    ) {
        onProgress(RuntimeInstallProgress("Import GGUF", 1f, event = RuntimeInstallEvent.COMPLETED))
    }
}

/** Single selection point for agent runtimes. Adding an agent does not change existing bridges. */
class AgentRegistry(drivers: List<AgentDriver>) {
    private val byId = drivers.associateBy { it.kind.stableId }

    init {
        require(byId.size == drivers.size) { "Duplicate agent id" }
        require(SELECTABLE_AGENT_KINDS.all { it.stableId in byId }) { "Every built-in agent must be registered" }
    }

    fun require(kind: AgentKind): AgentDriver =
        byId[kind.stableId] ?: error("Agent '${kind.stableId}' is not registered")

    companion object {
        fun builtIns(
            opencode: RuntimeBridge,
            claude: RuntimeBridge,
            deepSeek: RuntimeBridge,
            antigravity: RuntimeBridge,
            local: RuntimeBridge,
            hermes: RuntimeBridge,
            localModelAvailable: () -> Boolean = { true },
            hermesConfigured: () -> Boolean = { false },
        ) = AgentRegistry(
            listOf(
                BuiltInAgentDriver(
                    AgentKind.OPENCODE,
                    opencode,
                    setOf(
                        AgentCapability.API_KEY,
                        AgentCapability.PROVIDER_PICKER,
                        AgentCapability.MODEL_PICKER,
                    ),
                ),
                // Retired: registered only so legacy state resolves, never selectable.
                BuiltInAgentDriver(
                    AgentKind.CLAUDE_CODE,
                    claude,
                    setOf(
                        AgentCapability.API_KEY,
                        AgentCapability.ACCOUNT_LOGIN,
                        AgentCapability.PROVIDER_PICKER,
                        AgentCapability.MODEL_PICKER,
                        AgentCapability.RESUME,
                        AgentCapability.INTERACTIVE_APPROVALS,
                    ),
                ),
                BuiltInAgentDriver(
                    AgentKind.DEEPSEEK_HARNESS,
                    deepSeek,
                    setOf(
                        AgentCapability.API_KEY,
                        AgentCapability.PROVIDER_PICKER,
                        AgentCapability.MODEL_PICKER,
                        AgentCapability.RESUME,
                        AgentCapability.INTERACTIVE_APPROVALS,
                    ),
                ),
                BuiltInAgentDriver(
                    AgentKind.ANTIGRAVITY,
                    antigravity,
                    setOf(
                        AgentCapability.ACCOUNT_LOGIN,
                        AgentCapability.MODEL_PICKER,
                        AgentCapability.REASONING_EFFORT,
                        AgentCapability.RESUME,
                    ),
                ),
                LocalGgufAgentDriver(local, localModelAvailable),
                HermesAgentDriver(hermes, hermesConfigured),
            ),
        )
    }
}
