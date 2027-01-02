package com.jarves.mh.runtime

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import com.jarves.mh.R
import com.jarves.mh.model.ChangeItem
import com.jarves.mh.model.ChatMessage
import com.jarves.mh.model.DevStack
import com.jarves.mh.model.ProjectKind
import com.jarves.mh.model.ProviderKind
import com.jarves.mh.model.ProviderProfile
import com.jarves.mh.model.RuntimeEvent
import com.jarves.mh.model.ThinkingMode
import com.jarves.mh.model.ToolRequest
import com.jarves.mh.model.normalizedGatewayApi
import com.jarves.mh.model.parseCustomProviderHeaders
import com.jarves.mh.model.providerProtocolForAgent
import com.jarves.mh.model.ProviderProtocol
import com.jarves.mh.ui.AppStrings
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * [RuntimeBridge] driving the official OpenCode CLI (pinned v2.7.0) in
 * headless one-shot mode:
 * `opencode run --standalone --auto --format json --model shellverse/<model> <prompt>`.
 *
 * `--standalone` gives the run a private server started from this process, so
 * the provider key in the environment reaches it instead of a shared
 * background service. `--auto` approves tool permissions that are not
 * explicitly denied (PRoot is already the confinement boundary). Output is
 * newline-delimited JSON (`text`, `reasoning`, `tool_use`, `error`,
 * `step_start`/`step_finish` events).
 *
 * Provider routing is declared in `~/.config/opencode/opencode.json` using the
 * native V2 shape (`providers` + runtime `package` + `settings.baseURL` +
 * `env` credential names). The key itself only travels in the process
 * environment (`MH_OPENCODE_API_KEY`), never into the config file.
 */
class OpenCodeRuntimeBridge(
    private val context: Context,
    private val secretFor: (ProviderProfile) -> String?,
    private val thinkingMode: () -> ThinkingMode = { ThinkingMode.BALANCED },
) : RuntimeBridge {
    private val installer = RuntimeInstaller(context)
    private val checkpoints = WorkspaceCheckpoints(context.filesDir, context)
    private val eventBus = MutableSharedFlow<RuntimeEvent>(extraBufferCapacity = 64)
    override val events: Flow<RuntimeEvent> = eventBus
    private val finishedSessions = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var activeProcess: Process? = null
    @Volatile private var activeSessionId: String? = null
    @Volatile private var userStopRequested: Boolean = false
    @Volatile private var activeProjectSlug: String? = null
    @Volatile private var foregroundResultPosted: Boolean = false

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
        finishedSessions.remove(sessionId)
        activeSessionId = sessionId
        userStopRequested = false
        activeProjectSlug = projectSlug
        foregroundResultPosted = false
        eventBus.emit(RuntimeEvent.SessionStarted(sessionId))
        val secret = secretFor(provider).orEmpty().ifBlank { localServerPlaceholderKey(provider) }
        if (provider.kind == ProviderKind.CLAUDE) {
            emitFailureOnce(
                sessionId,
                "Claude subscription login is not supported by OpenCode. Pick a key-based provider in Settings.",
            )
            return@withContext sessionId
        }
        if (secret.isBlank()) {
            emitFailureOnce(sessionId, "No API key is saved for ${provider.kind.title}.")
            return@withContext sessionId
        }

        var skillSession: AgentSkillSession? = null
        runCatching {
            RuntimeTaskController.stopAction = {
                userStopRequested = true
                val running = activeProcess
                if (running != null) {
                    Thread {
                        running.destroy()
                        Thread.sleep(500)
                        if (running.isAlive) running.destroyForcibly()
                    }.start()
                }
            }
            startForegroundRuntime(projectSlug)
            val installed = installer.installedRuntime()
            check(installer.isAgentInstalled(com.jarves.mh.model.AgentKind.OPENCODE)) {
                "OpenCode is not installed. Open Settings → Coding agent to install it."
            }
            val workspace = checkpoints.ensureWorkspace(projectId)
            checkpoints.createCheckpoint(projectId, workspace)
            val before = checkpoints.snapshot(workspace)
            val guestWorkspacePath = "/workspace/$projectSlug"
            skillSession = AgentSkillSession.prepare(
                context, installed, com.jarves.mh.model.AgentKind.OPENCODE,
                projectId, workspace, guestWorkspacePath, selectedSkill,
            )
            writeOpenCodeConfig(installed.rootfs, provider, skillSession?.mcpServers.orEmpty(), thinkingMode())
            val environment = linkedMapOf(
                KEY_ENV to secret,
                // Keep the run self-contained inside PRoot: no auto-update, no
                // sharing, config only from the file we just wrote.
                "OPENCODE_DISABLE_AUTOUPDATE" to "1",
                "OPENCODE_DISABLE_SHARE" to "1",
                // Startup must not depend on fetching the models.dev
                // catalog or free-model lists from inside PRoot; a stalled
                // fetch there looks exactly like a hung chat.
                "OPENCODE_DISABLE_MODELS_FETCH" to "true",
                "OPENCODE_DISABLE_FREE_MODELS" to "true",
                // Logs land in the captured output (stderr is merged), so a
                // silent run still leaves a diagnosable trail.
                "OPENCODE_PRINT_LOGS" to "1",
                "OPENCODE_LOG_LEVEL" to "DEBUG",
            )
            val request = skillSession?.prompt(prompt, selectedSkill) ?: prompt
            val contextPrompt = buildContextPrompt(request, conversationHistory, guestWorkspacePath, projectKind)
            val model = openCodeModelId(provider.model.ifBlank { provider.kind.defaultModel })
            val command = listOf(
                RuntimeInstaller.OPENCODE_GUEST_PATH, "run",
                "--standalone", "--auto", "--format", "json",
                "--model", "$PROVIDER_ID/$model",
                contextPrompt,
            )
            Log.d("OpenCodeBridge", "Provider: ${provider.kind}, Model: $model")
            val process = installer.process(
                installed.proot,
                installed.rootfs,
                workspace,
                environment,
                command,
                guestWorkspacePath = guestWorkspacePath,
                extraBinds = skillSession?.binds.orEmpty(),
                // OpenCode saves through atomic temp-file renames; PRoot hard-link
                // emulation can leave those as dangling symlinks (same as dsh).
                emulateHardLinks = false,
            )
            activeProcess = process
            // Close stdin: `opencode run` treats a non-TTY stdin as piped
            // prompt input and waits for EOF before doing anything, which
            // hung every chat in "Think" with no event ever arriving (the
            // Claude bridge closes stdin for the same reason).
            runCatching { process.outputStream.close() }
            if (userStopRequested) process.destroy()
            val result = streamEvents(process, sessionId)
            // Keep the raw run log in the project so a silent/hung run can
            // be inspected from the Files tab without ADB.
            runCatching {
                val raw = (process as? NativeSpawnProcess)?.outputFile
                if (raw != null && raw.isFile) {
                    val bytes = raw.readBytes()
                    val tail = if (bytes.size > 512 * 1024) {
                        bytes.copyOfRange(bytes.size - 512 * 1024, bytes.size)
                    } else {
                        bytes
                    }
                    File(workspace, ".shellverse-opencode.log").writeBytes(tail)
                }
            }
            val exit = process.waitFor()
            Log.d("OpenCodeBridge", "Process exited with code $exit")

            val changed = checkpoints.changedFiles(workspace, before)
            if (changed.isNotEmpty()) {
                checkpoints.saveChangedPaths(projectId, changed)
                val details = checkpoints.buildChangeDetails(
                    projectId, workspace, checkpoints.readChangedPaths(projectId),
                )
                eventBus.emit(RuntimeEvent.FilesChanged(sessionId, details))
            } else if (!File(checkpoints.checkpointDir(projectId), "changes.json").isFile) {
                acceptLastChanges(projectId)
            }
            when {
                userStopRequested -> throw OpenCodeSessionException("Stopped by user")
                result.failure.isNotBlank() -> error(result.failure)
                exit != 0 -> error(
                    buildString {
                        append("OpenCode stopped unexpectedly (exit code $exit).")
                        result.diagnostic.takeIf(String::isNotBlank)
                            ?.let { append(" Last output: ").append(it.take(300)) }
                        append(" Your files were kept; send \"continue\" to resume.")
                    },
                )
                !result.sawText && !result.sawToolActivity ->
                    error("OpenCode finished without producing a reply. Check the provider and model in Settings.")
                else -> emitCompletedOnce(sessionId)
            }
        }.onFailure { error ->
            Log.e("OpenCodeBridge", "Session failed", error)
            val message = friendlyError(error)
            emitFailureOnce(sessionId, message)
            if (userStopRequested) cancelForegroundRuntime()
        }
        skillSession?.close()
        activeProcess = null
        activeSessionId = null
        RuntimeTaskController.stopAction = null
        sessionId
    }

    /** Reads the NDJSON event stream from the captured output file as it grows. */
    private suspend fun streamEvents(process: Process, sessionId: String): OpenCodeRunResult {
        val nativeProcess = process as? NativeSpawnProcess
            ?: error("Unsupported Android runtime process")
        var outputOffset = 0L
        val pending = StringBuilder()
        var sawText = false
        var sawToolActivity = false
        var failure = ""
        val diagnosticLines = ArrayDeque<String>()
        var reasoningBlock = 0L
        var lastActivityAt = System.currentTimeMillis()

        suspend fun handle(line: String) {
            val trimmed = line.trim()
            if (trimmed.isBlank()) return
            if (!trimmed.startsWith("{")) {
                diagnosticLines.addLast(trimmed.take(200))
                while (diagnosticLines.size > 4) diagnosticLines.removeFirst()
                return
            }
            when (val event = parseOpenCodeEvent(trimmed)) {
                is OpenCodeEvent.Text -> if (event.text.isNotEmpty()) {
                    sawText = true
                    eventBus.emit(RuntimeEvent.AssistantDelta(sessionId, event.text))
                }
                is OpenCodeEvent.Reasoning -> if (event.text.isNotBlank()) {
                    reasoningBlock++
                    eventBus.emit(
                        RuntimeEvent.ReasoningSummary(
                            sessionId = sessionId,
                            summary = event.text.take(MAX_REASONING_SUMMARY),
                            blockId = reasoningBlock,
                            startsNewBlock = true,
                            isFinal = true,
                        ),
                    )
                }
                is OpenCodeEvent.Tool -> {
                    sawToolActivity = true
                    if (event.completed) {
                        eventBus.emit(RuntimeEvent.ToolCompleted(sessionId, event.name, event.detail))
                    } else {
                        eventBus.emit(RuntimeEvent.ToolStarted(sessionId, event.name, event.detail))
                    }
                }
                is OpenCodeEvent.Failed -> failure = event.message
                is OpenCodeEvent.Retry -> eventBus.emit(
                    RuntimeEvent.RuntimeLog(
                        sessionId = sessionId,
                        title = "Provider retry",
                        detail = event.detail,
                    ),
                )
                OpenCodeEvent.Ignored -> Unit
            }
        }

        while (process.isAlive || nativeProcess.outputFile.length() > outputOffset) {
            val available = nativeProcess.outputFile.length() - outputOffset
            if (available <= 0) {
                // A provider that stops sending events (queued free tiers do
                // this) must fail with a clear message instead of hanging
                // the chat forever. Long tool runs still emit events when
                // they finish, and four silent minutes is beyond any
                // reasonable single step on a phone.
                if (process.isAlive &&
                    System.currentTimeMillis() - lastActivityAt > IDLE_TIMEOUT_MS
                ) {
                    failure = buildString {
                        append("OpenCode produced no output for ")
                        append(IDLE_TIMEOUT_MS / 60_000)
                        append(" minutes, so the task was stopped. ")
                        append("The full log was saved as .shellverse-opencode.log in the project files.")
                        diagnosticLines.lastOrNull()?.let {
                            append(" Last log line: ").append(it.take(300))
                        }
                    }
                    process.destroy()
                    break
                }
                delay(50)
                continue
            }
            lastActivityAt = System.currentTimeMillis()
            val bytes = ByteArray(minOf(available, 64L * 1024).toInt())
            val count = RandomAccessFile(nativeProcess.outputFile, "r").use { file ->
                file.seek(outputOffset)
                file.read(bytes)
            }
            if (count <= 0) continue
            outputOffset += count
            pending.append(bytes.decodeToString(0, count))
            var newline = pending.indexOf("\n")
            while (newline >= 0) {
                val line = pending.substring(0, newline).trimEnd('\r')
                pending.delete(0, newline + 1)
                handle(line)
                newline = pending.indexOf("\n")
            }
            if (pending.length > MAX_EVENT_LINE_CHARS) {
                // A single event larger than the cap cannot be a text delta we
                // can show; drop it instead of growing without bound.
                pending.clear()
            }
        }
        pending.toString().takeIf(String::isNotBlank)?.let { handle(it) }
        return OpenCodeRunResult(
            sawText = sawText,
            sawToolActivity = sawToolActivity,
            failure = failure,
            diagnostic = diagnosticLines.joinToString(" | "),
        )
    }

    private fun writeOpenCodeConfig(
        rootfs: File,
        provider: ProviderProfile,
        mcpServers: Map<String, JSONObject>,
        mode: ThinkingMode,
    ) {
        val dir = File(rootfs, "root/.config/opencode").apply { mkdirs() }
        File(dir, "opencode.json").writeText(buildOpenCodeConfig(provider, mcpServers, mode))
    }

    override suspend fun respondToApproval(request: ToolRequest, approved: Boolean) {
        // --auto runs expose no approval channel; nothing is ever requested.
    }

    override suspend fun stopSession(sessionId: String) = withContext(Dispatchers.IO) {
        if (activeSessionId == sessionId) {
            userStopRequested = true
            activeProcess?.destroy()
            delay(500)
            if (activeProcess?.isAlive == true) activeProcess?.destroyForcibly()
            emitFailureOnce(sessionId, "Stopped by user")
        }
    }

    override suspend fun stopActiveSession() {
        activeSessionId?.let { stopSession(it) }
    }

    fun configureProjectRoot(projectId: String, rootPath: String) {
        checkpoints.configureProjectRoot(projectId, rootPath)
    }

    override suspend fun undoLastChanges(projectId: String): Boolean = withContext(Dispatchers.IO) {
        val checkpoint = checkpoints.checkpointDir(projectId)
        val backup = File(checkpoint, "project")
        if (!backup.isDirectory || !File(checkpoint, "changes.json").isFile) return@withContext false
        val workspace = checkpoints.ensureWorkspace(projectId)
        val paths = checkpoints.readChangedPaths(projectId).filterNot(checkpoints::isInternalRuntimePath)
        if (paths.isEmpty()) return@withContext false
        paths.forEach { path ->
            val target = checkpoints.safeWorkspaceFile(workspace, path)
            val original = checkpoints.safeWorkspaceFile(backup, path)
            if (original.isFile) {
                target.parentFile?.mkdirs()
                original.copyTo(target, overwrite = true)
            } else if (target.isFile) {
                target.delete()
            }
        }
        checkpoint.deleteRecursively()
        true
    }

    override suspend fun acceptLastChanges(projectId: String) {
        withContext(Dispatchers.IO) {
            checkpoints.checkpointDir(projectId).deleteRecursively()
        }
    }

    override suspend fun loadPendingChanges(projectId: String): List<ChangeItem> = withContext(Dispatchers.IO) {
        val workspace = checkpoints.ensureWorkspace(projectId)
        val paths = checkpoints.readChangedPaths(projectId).filterNot(checkpoints::isInternalRuntimePath)
        if (paths.isEmpty()) emptyList() else checkpoints.buildChangeDetails(projectId, workspace, paths)
    }

    override suspend fun undoFileChange(projectId: String, path: String): Boolean = withContext(Dispatchers.IO) {
        if (checkpoints.isInternalRuntimePath(path) || path !in checkpoints.readChangedPaths(projectId)) {
            return@withContext false
        }
        val workspace = checkpoints.ensureWorkspace(projectId)
        val backup = File(checkpoints.checkpointDir(projectId), "project")
        val target = checkpoints.safeWorkspaceFile(workspace, path)
        val original = checkpoints.safeWorkspaceFile(backup, path)
        if (original.isFile) {
            target.parentFile?.mkdirs()
            original.copyTo(target, overwrite = true)
        } else if (target.isFile) {
            target.delete()
        }
        checkpoints.removeChangedPath(projectId, path)
        true
    }

    override suspend fun acceptFileChange(projectId: String, path: String): Boolean = withContext(Dispatchers.IO) {
        if (checkpoints.isInternalRuntimePath(path) || path !in checkpoints.readChangedPaths(projectId)) {
            return@withContext false
        }
        val workspace = checkpoints.ensureWorkspace(projectId)
        val backup = File(checkpoints.checkpointDir(projectId), "project")
        val current = checkpoints.safeWorkspaceFile(workspace, path)
        val baseline = checkpoints.safeWorkspaceFile(backup, path)
        if (current.isFile) {
            baseline.parentFile?.mkdirs()
            current.copyTo(baseline, overwrite = true)
        } else if (baseline.isFile) {
            baseline.delete()
        }
        checkpoints.removeChangedPath(projectId, path)
        true
    }

    private suspend fun emitCompletedOnce(sessionId: String) {
        if (finishedSessions.add(sessionId)) {
            eventBus.emit(RuntimeEvent.SessionCompleted(sessionId))
            finishForegroundRuntime(
                completed = true,
                projectName = activeProjectSlug ?: AppStrings.get(context, R.string.rt_exec_default_project),
                detail = AppStrings.get(context, R.string.rt_bridge_finished, "OpenCode"),
            )
        }
    }

    private suspend fun emitFailureOnce(sessionId: String, reason: String) {
        if (finishedSessions.add(sessionId)) {
            eventBus.emit(RuntimeEvent.SessionFailed(sessionId, reason))
            if (userStopRequested) {
                cancelForegroundRuntime()
            } else {
                finishForegroundRuntime(
                    completed = false,
                    projectName = activeProjectSlug ?: AppStrings.get(context, R.string.rt_exec_default_project),
                    detail = reason,
                )
            }
        }
    }

    private fun friendlyError(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            error is OpenCodeSessionException -> message
            message.contains("authentication", true) ||
                message.contains("invalid api key", true) ||
                message.contains("unauthorized", true) ||
                message.contains("401") || message.contains("403") ->
                "The provider rejected the saved API key."
            message.contains("not installed", true) -> message.take(300)
            message.isBlank() -> "OpenCode could not start."
            else -> message.take(500)
        }
    }

    private fun buildContextPrompt(
        currentPrompt: String,
        history: List<ChatMessage>,
        guestWorkspacePath: String,
        projectKind: ProjectKind,
    ): String {
        val priorMessages = history
            .filter { msg ->
                (msg.fromUser || !msg.text.startsWith("Hi! Tell me")) &&
                    !msg.text.startsWith("Failed to") &&
                    !msg.text.startsWith("Error:") &&
                    !msg.text.contains("API Error")
            }
            .dropLast(1)
            .recentWithinCharacterBudget(MAX_CONVERSATION_HISTORY_CHARACTERS)
        val sb = StringBuilder()
        sb.appendLine("<project_workspace>")
        if (projectKind == ProjectKind.QUICK_PROJECT) {
            sb.appendLine("This is a lightweight project workspace at $guestWorkspacePath.")
            sb.appendLine("Respond conversationally, and use terminal or file tools whenever they are useful for the request.")
            sb.appendLine("Keep every file and command inside this project workspace.")
        } else {
            sb.appendLine("The current working directory $guestWorkspacePath is the project root.")
            sb.appendLine("Create and edit project files directly in this directory. Do not create another outer project folder unless the user explicitly asks for one.")
            sb.appendLine("When giving commands to the user, make them runnable from this project root.")
        }
        if (installer.isStackInstalled(DevStack.ANDROID)) {
            sb.appendLine("If this is an Android project, the phone already provides JDK 17, Android SDK 36, ARM64 Build Tools 35.0.0, Gradle 8.14.3, and an offline Maven repository.")
            sb.appendLine("For newly created Android projects, use AGP 8.11.0, Kotlin 1.9.22, compileSdk 36, and Java 17 so the preinstalled offline toolchain can build immediately.")
            sb.appendLine("Use the installed `gradle` command for Android builds; do not ask the user to install Android Studio, an SDK, Gradle, ADB, or Termux.")
        } else {
            sb.appendLine("The optional Android build toolchain is not installed in this runtime. You may create Android project files, but do not claim that Gradle, the Android SDK, or aapt2 is available. Tell the user to add the Android development stack in Settings before building.")
        }
        sb.appendLine("</project_workspace>")
        sb.appendLine()
        if (priorMessages.isEmpty()) {
            sb.appendLine(currentPrompt)
            return sb.toString()
        }
        sb.appendLine("<conversation_history>")
        sb.appendLine("The following is our prior conversation in this project. Continue naturally from where we left off.")
        sb.appendLine()
        for (msg in priorMessages) {
            val role = if (msg.fromUser) "User" else "Assistant"
            sb.appendLine("$role: ${msg.text}")
            if (msg.attachments.isNotEmpty()) {
                sb.appendLine("Attached files:")
                msg.attachments.forEach { attachment ->
                    sb.appendLine("- ${attachment.displayName}: $guestWorkspacePath/${attachment.relativePath} (${attachment.mimeType})")
                }
            }
            sb.appendLine()
        }
        sb.appendLine("</conversation_history>")
        sb.appendLine()
        sb.appendLine("Now, respond to this new message from the user:")
        sb.appendLine(currentPrompt)
        return sb.toString()
    }

    private fun startForegroundRuntime(projectName: String) {
        ContextCompat.startForegroundService(
            context,
            android.content.Intent(context, RuntimeExecutionService::class.java)
                .setAction(RuntimeExecutionService.ACTION_START)
                .putExtra(RuntimeExecutionService.EXTRA_PROJECT_NAME, projectName),
        )
    }

    private fun finishForegroundRuntime(completed: Boolean, projectName: String, detail: String) {
        if (foregroundResultPosted) return
        foregroundResultPosted = true
        runCatching {
            context.startService(
                android.content.Intent(context, RuntimeExecutionService::class.java)
                    .setAction(
                        if (completed) RuntimeExecutionService.ACTION_COMPLETE
                        else RuntimeExecutionService.ACTION_FAILED,
                    )
                    .putExtra(RuntimeExecutionService.EXTRA_PROJECT_NAME, projectName)
                    .putExtra(RuntimeExecutionService.EXTRA_DETAIL, detail),
            )
        }.onFailure {
            context.stopService(android.content.Intent(context, RuntimeExecutionService::class.java))
        }
    }

    private fun cancelForegroundRuntime() {
        if (foregroundResultPosted) return
        foregroundResultPosted = true
        runCatching {
            context.startService(
                android.content.Intent(context, RuntimeExecutionService::class.java)
                    .setAction(RuntimeExecutionService.ACTION_CANCELLED),
            )
        }.onFailure {
            context.stopService(android.content.Intent(context, RuntimeExecutionService::class.java))
        }
    }

    private class OpenCodeSessionException(message: String) : IllegalStateException(message)

    companion object {
        const val PROVIDER_ID = "shellverse"
        const val KEY_ENV = "MH_OPENCODE_API_KEY"
        private const val MAX_CONVERSATION_HISTORY_CHARACTERS = 160_000
        private const val MAX_EVENT_LINE_CHARS = 1_000_000
        private const val MAX_REASONING_SUMMARY = 2_000
        private const val IDLE_TIMEOUT_MS = 4 * 60_000L
    }
}

internal data class OpenCodeRunResult(
    val sawText: Boolean,
    val sawToolActivity: Boolean,
    val failure: String,
    val diagnostic: String,
)

/** Runtime package + endpoint for one saved provider profile. */
internal data class OpenCodeRoute(val runtimePackage: String, val baseUrl: String)

internal fun openCodeRouteForProfile(profile: ProviderProfile): OpenCodeRoute {
    val base = profile.resolvedBaseUrl.trim().trimEnd('/')
    return when (profile.kind) {
        ProviderKind.ANTHROPIC ->
            OpenCodeRoute("@opencode/ai/providers/anthropic", base.ifBlank { "https://api.anthropic.com" })
        ProviderKind.LLM_ROUTER ->
            // OpenRouter's Anthropic-compatible surface lives under /api; the
            // native OpenRouter package expects the /api/v1 root.
            OpenCodeRoute(
                "@opencode/ai/providers/openrouter",
                when {
                    base.endsWith("/api/v1") -> base
                    base.endsWith("/api") -> "$base/v1"
                    else -> "https://openrouter.ai/api/v1"
                },
            )
        ProviderKind.NVIDIA_NIM, ProviderKind.GEMINI, ProviderKind.INFERWAY, ProviderKind.GROQ, ProviderKind.KILO, ProviderKind.ZAI ->
            OpenCodeRoute("@opencode/ai/providers/openai-compatible", base)
        ProviderKind.OPENCODE_ZEN ->
            OpenCodeRoute("@opencode/ai/providers/openai-compatible/responses", base)
        ProviderKind.CUSTOM, ProviderKind.KIMI -> when (
            normalizedGatewayApi(profile.dshApi)
                ?: when (providerProtocolForAgent(profile, com.jarves.mh.model.AgentKind.OPENCODE)) {
                    ProviderProtocol.OPENAI_CHAT -> "openai-completions"
                    ProviderProtocol.OPENAI_RESPONSES -> "openai-responses"
                    else -> "anthropic-messages"
                }
        ) {
            "openai-completions" -> OpenCodeRoute("@opencode/ai/providers/openai-compatible", base)
            "openai-responses" -> OpenCodeRoute("@opencode/ai/providers/openai-compatible/responses", base)
            else -> OpenCodeRoute("@opencode/ai/providers/anthropic-compatible", base)
        }
        // DeepSeek / OpenCode Go Anthropic-compatible gateways.
        else -> OpenCodeRoute("@opencode/ai/providers/anthropic-compatible", base)
    }
}

/**
 * Model discovery on some endpoints (Gemini's native list) returns IDs with a
 * `models/` prefix, but the OpenAI-compatible surface expects the bare ID.
 */
internal fun openCodeModelId(raw: String): String = raw.trim().removePrefix("models/")

/** Pure opencode.json body (native V2 shape) so the contract is unit-testable. */
internal fun buildOpenCodeConfig(
    profile: ProviderProfile,
    mcpServers: Map<String, JSONObject> = emptyMap(),
    mode: ThinkingMode = ThinkingMode.BALANCED,
): String {
    val route = openCodeRouteForProfile(profile)
    val model = openCodeModelId(profile.model.ifBlank { profile.kind.defaultModel })
    // Reasoning controls ride in the model's settings. OpenAI-style packages
    // read reasoningEffort; Anthropic-style packages read the thinking
    // budget. Models without a reasoning parameter ignore both.
    val modelSettings = JSONObject()
        .put("reasoningEffort", mode.reasoningEffort)
        .put(
            "thinking",
            JSONObject()
                .put("type", "enabled")
                .put("budgetTokens", mode.thinkingBudgetTokens),
        )
    val provider = JSONObject()
        .put("name", profile.kind.title)
        .put("env", JSONArray(listOf(OpenCodeRuntimeBridge.KEY_ENV)))
        .put("package", route.runtimePackage)
        .put("settings", JSONObject().put("baseURL", route.baseUrl))
        .put(
            "models",
            JSONObject().put(
                model,
                JSONObject().put("name", model).put("settings", modelSettings),
            ),
        )
    if (profile.kind == ProviderKind.CUSTOM && profile.customHeaders.isNotBlank()) {
        parseCustomProviderHeaders(profile.customHeaders)?.let { headers ->
            provider.put("headers", JSONObject(headers))
        }
    }
    val root = JSONObject()
        .put("\$schema", "https://opencode.ai/config.json")
        .put("model", "${OpenCodeRuntimeBridge.PROVIDER_ID}/$model")
        .put("small_model", "${OpenCodeRuntimeBridge.PROVIDER_ID}/$model")
        .put("providers", JSONObject().put(OpenCodeRuntimeBridge.PROVIDER_ID, provider))
    if (mcpServers.isNotEmpty()) {
        root.put("mcp", JSONObject().put("servers", JSONObject(mcpServers)))
    }
    return root.toString(2)
}

internal sealed interface OpenCodeEvent {
    data class Text(val text: String) : OpenCodeEvent
    data class Reasoning(val text: String) : OpenCodeEvent
    data class Tool(val name: String, val detail: String, val completed: Boolean) : OpenCodeEvent
    data class Failed(val message: String) : OpenCodeEvent
    data class Retry(val detail: String) : OpenCodeEvent
    data object Ignored : OpenCodeEvent
}

/**
 * Parses one NDJSON line from `opencode run --format json`. Event payloads
 * nest under `part` (text/reasoning/tool) or `error`; both nestings and flat
 * fields are accepted so minor v2 shape drift does not silence the UI.
 */
internal fun parseOpenCodeEvent(line: String): OpenCodeEvent {
    val root = runCatching { JSONObject(line) }.getOrNull() ?: return OpenCodeEvent.Ignored
    val part = root.optJSONObject("part") ?: root
    return when (root.optString("type")) {
        "text" -> OpenCodeEvent.Text(part.optString("text").ifBlank { root.optString("text") })
        "reasoning" -> OpenCodeEvent.Reasoning(part.optString("text").ifBlank { root.optString("text") })
        "tool_use", "tool" -> {
            val state = part.optJSONObject("state")
            val status = state?.optString("status").orEmpty()
            val input = state?.optJSONObject("input")
            val detail = listOf("command", "filePath", "path", "pattern", "description", "url")
                .firstNotNullOfOrNull { key -> input?.optString(key)?.takeIf(String::isNotBlank) }
                .orEmpty()
                .take(200)
            OpenCodeEvent.Tool(
                name = part.optString("tool").ifBlank { part.optString("name").ifBlank { "tool" } },
                detail = detail,
                completed = status in setOf("completed", "error"),
            )
        }
        "retry" -> {
            // Provider request failed and OpenCode is retrying; surface it
            // instead of leaving the chat silently in Think.
            val attempt = part.optInt("attempt", root.optInt("attempt", 0))
            val error = root.optJSONObject("error") ?: part.optJSONObject("error")
            val message = error?.optJSONObject("data")?.optString("message")?.takeIf(String::isNotBlank)
                ?: error?.optString("message")?.takeIf(String::isNotBlank)
                ?: part.optString("message").takeIf(String::isNotBlank)
                ?: root.optString("message").takeIf(String::isNotBlank)
                ?: "The provider request failed and is being retried."
            OpenCodeEvent.Retry(
                if (attempt > 0) "Attempt $attempt: $message" else message,
            )
        }
        "error" -> {
            val error = root.optJSONObject("error") ?: part.optJSONObject("error")
            val message = error?.optJSONObject("data")?.optString("message")?.takeIf(String::isNotBlank)
                ?: error?.optString("message")?.takeIf(String::isNotBlank)
                ?: error?.optString("name")?.takeIf(String::isNotBlank)
                ?: root.optString("message").takeIf(String::isNotBlank)
                ?: "OpenCode reported an error."
            OpenCodeEvent.Failed(message)
        }
        else -> OpenCodeEvent.Ignored
    }
}
