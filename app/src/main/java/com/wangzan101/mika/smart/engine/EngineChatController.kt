package com.wangzan101.mika.smart.engine

import android.content.Context
import java.nio.file.Files
import java.io.File
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.cap.sandbox.AndroidSandbox
import com.wangzan101.mika.cap.sandbox.RuntimePreparer
import com.wangzan101.mika.cap.sandbox.SandboxState
import com.wangzan101.mika.core.agent.EngineStep
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.frontdesk.DeskBrain
import com.wangzan101.mika.core.frontdesk.DeskTools
import com.wangzan101.mika.core.frontdesk.ReplyContext
import com.wangzan101.mika.core.workspace.SandboxPaths
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.chat.AnswerLengthStore
import com.wangzan101.mika.diag.MikaLog
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.settings.replyFailure
import com.wangzan101.mika.smart.diag.AcpSessionSummary
import com.wangzan101.mika.smart.diag.AcpRemoteError
import com.wangzan101.mika.smart.diag.freeModelRotationOrder
import com.wangzan101.mika.smart.diag.AcpProcessClosedException
import com.wangzan101.mika.smart.diag.AcpTimeoutException
import com.wangzan101.mika.smart.diag.AcpDiagnosticClient
import com.wangzan101.mika.smart.diag.AcpNotification
import com.wangzan101.mika.smart.diag.AcpResultParser
import com.wangzan101.mika.smart.diag.OpenCodeProcessTransport
import com.wangzan101.mika.smart.runtime.OpenCodeConfig
import com.wangzan101.mika.smart.runtime.OpenCodeConfigWriter
import com.wangzan101.mika.smart.runtime.OpenCodeCustomProvider
import com.wangzan101.mika.smart.runtime.OpenCodeCustomProviderStore
import com.wangzan101.mika.smart.runtime.OpenCodeDirs
import com.wangzan101.mika.smart.runtime.OpenCodeRuntimeInstaller
import com.wangzan101.mika.smart.runtime.OpenCodeRuntimeLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Long-lived OpenCode engine for chat: one ACP process, one session per
 * conversation, Plan/Code mode enforced at the ACP permission layer.
 *
 * Trial scope: chat + workspace tools through OpenCode. Phone actions are
 * denied here (no phone MCP bridge yet); phone tasks stay on the native
 * harness. The jail is the existing prototype jail (rootfs + workspace +
 * config/data/cache; full host /proc is prototype-only and must be replaced
 * with a minimal synthetic /proc before release/merge to main).
 */
class EngineChatController private constructor(private val app: Context) {
    private val dirs = OpenCodeDirs(app)
    private val installer = OpenCodeRuntimeInstaller.create(app, dirs)
    private val providerStore = OpenCodeCustomProviderStore.create(app, dirs)
    private val sandbox: AndroidSandbox by lazy { AndroidSandbox(app, SandboxState.get(app)) }
    private val lock = Mutex()

    private class Live(
        var model: String,
        val workspace: String,
        val transport: OpenCodeProcessTransport,
        val client: AcpDiagnosticClient,
    ) {
        var session: AcpSessionSummary? = null
        var skills = emptyMap<String, ByteArray>()
        var instructions: String = ""
        var custom: OpenCodeCustomProvider? = null
    }

    @Volatile private var live: Live? = null

    suspend fun prompt(
        conversationId: String,
        text: String,
        mode: EngineMode,
        seed: List<Turn>,
        onText: suspend (String) -> Unit,
        onStep: suspend (EngineStep) -> Unit,
        temporaryHome: File? = null,
        modelOverride: String? = null,
    ) {
        withContext(Dispatchers.IO) {
            lock.withLock {
                val start = System.nanoTime()
                fun elapsed() = (System.nanoTime() - start) / 1_000_000
                var model = "unknown"
                var session = "none"
                var offeredModels = emptyList<String>()
                var prompted = false
                var phase = "startup"
                var safeModel = "unknown"
                var replied = false
                var reason: String? = null
                var first: Long? = null
                val calls = mutableMapOf<String, EngineStep>()
                var work = EngineWork(conversationId, model, mode)
                try {
                    model = modelOverride ?: EngineState.selected(app)
                    safeModel = if (model.startsWith("nusa-custom/")) "nusa-custom" else "opencode"
                    work = work.copy(model = model)
                    if (temporaryHome == null) EngineState.publish(work)
                    val engine = ensureEngine(conversationId, model, temporaryHome)
                    safeModel = engine.transport.stderrBuffer.redactor.redact(model)
                        .takeIf { it.matches(Regex("[a-zA-Z0-9._:/-]{1,220}")) && !it.contains("sk-") } ?: "redacted"
                    phase = "session"
                    val fresh = engine.session == null
                    val summary = ensureSession(engine)
                    offeredModels = summary.option("model")?.options.orEmpty().map { it.first }
                    val id = requireNotNull(summary.sessionId)
                    session = id.hashCode().toUInt().toString(16)
                    phase = "configure"
                    configure(engine, summary, mode, temporaryHome == null)
                    val prior = if (fresh) seed.takeLast(6) else emptyList()
                    val skillCount = engine.skills.keys.count { it.substringAfter('/') == "SKILL.md" }
                    work = work.copy(history = prior.size, skills = skillCount)
                    if (temporaryHome == null) EngineState.publish(work)
                    val history = prior.joinToString("\n") { "User: " + it.userText.take(500) + "\nNusa: " + it.outcome.take(500) }
                    val context = if (history.isEmpty()) "" else "Earlier turns for reference only. Do not repeat actions.\n$history\n\nCurrent request:\n"
                    val directive = if (temporaryHome == null) AnswerLengthStore.get(app, conversationId).directive() else "Answer in the user’s language. No tools are available in this temporary chat."
                    val params = buildJsonObject {
                        put("sessionId", id)
                        putJsonArray("prompt") {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", promptText("$directive\n\n$context$text", mode))
                            })
                        }
                    }
                    val client = engine.client
                    client.permissionDecider = { params -> temporaryHome == null && decidePermission(mode, params, session) }
                    phase = "prompt"
                    prompted = true
                    val result = streamTurn({ emit ->
                        client.onNotification = emit
                        client.request("session/prompt", params, PROMPT_TIMEOUT_MS)
                    }) { note ->
                        val p = note.params as? JsonObject
                        if (note.method == "session/update" && (p?.get("sessionId") as? JsonPrimitive)?.contentOrNull == id) {
                            val update = p?.get("update") as? JsonObject
                            if (update != null && AcpResultParser.updateType(p) == "usage_update") {
                                work = work.usage(update)
                                if (temporaryHome == null) EngineState.publish(work)
                            }
                        }
                        handleUpdate(note, id, { chunk ->
                            if (chunk.isNotBlank()) replied = true
                            if (first == null) first = elapsed()
                            onText(chunk)
                        }, { step ->
                            val merged = mergeEngineStep(calls[step.callId], step)
                            calls[step.callId] = merged
                            work = work.copy(tools = calls.size)
                            if (temporaryHome == null) EngineState.publish(work)
                            if (temporaryHome == null) MikaLog.w("Engine", "tool session=$session call=" + step.callId.hashCode() + " status=" + (merged.subtitle ?: "started") + " ms=" + elapsed())
                            onStep(merged)
                        })
                    } as? JsonObject
                    (result?.get("usage") as? JsonObject)?.let { work = work.usage(it) }
                    reason = turnFailure((result?.get("stopReason") as? JsonPrimitive)?.contentOrNull, replied)
                    reason?.let { throw IllegalStateException(it) }
                } catch (e: CancellationException) {
                    reason = "Cancelled"
                    prompted = false
                    withContext(NonCancellable) { stopLocked() }
                    throw e
                } catch (e: Exception) {
                    val message = reason ?: when (e) {
                        is EngineSelectionError -> e.message ?: "Engine selection failed"
                        is EngineUnavailable -> e.message ?: "Engine unavailable"
                        is AcpTimeoutException -> "Engine request timed out"
                        is AcpProcessClosedException -> "Engine process closed"
                        else -> replyFailure(e)
                    }
                    reason = message
                    if (e is AcpRemoteError && temporaryHome == null) {
                        reportedHttpStatus(e)?.let { MikaLog.w("Engine", "HTTP status=$it phase=$phase") }
                    }
                    stopLocked()
                    if (canFallback(mode, replied, calls.size)) {
                        throw EngineUnavailable(message, freeModelRotationOrder(offeredModels).firstOrNull { it != model && EngineState.modelAvailable(it) })
                    }
                    throw IllegalStateException(message)
                } finally {
                    live?.client?.onNotification = null
                    live?.client?.permissionDecider = null
                    if (temporaryHome != null) withContext(NonCancellable) { stopLocked() }
                    if (temporaryHome == null) {
                    EngineState.publish(work.copy(elapsed = elapsed(), failure = reason))
                    logEngineTurn(phase, safeModel, mode, session, first, elapsed(), calls.size, reason)
                    if (work.input != null || work.output != null || work.used != null || work.cached != null) {
                        MikaLog.w("Engine", "usage session=$session input=${work.input} output=${work.output} used=${work.used} cached=${work.cached}")
                    }
                    if (prompted) ProviderStore.get(app).replies.record(model, reason)
                    }
                }
            }
        }
    }

    private var loggedToolShape = false

    private suspend fun handleUpdate(
        note: AcpNotification,
        sessionId: String,
        onText: suspend (String) -> Unit,
        onStep: suspend (EngineStep) -> Unit,
    ) {
        if (note.method != "session/update") return
        val params = note.params as? JsonObject ?: return
        val sid = (params["sessionId"] as? JsonPrimitive)?.contentOrNull
        if (sid != null && sid != sessionId) return
        val chunk = AcpResultParser.updateText(params)
        if (chunk.isNotEmpty()) onText(chunk)
        val update = params["update"] as? JsonObject ?: return
        val kind = (update["sessionUpdate"] as? JsonPrimitive)?.contentOrNull ?: return
        if (kind != "tool_call" && kind != "tool_call_update") return
        val callId = (update["toolCallId"] as? JsonPrimitive)?.contentOrNull ?: return
        val title = (update["title"] as? JsonPrimitive)?.contentOrNull
            ?: (update["kind"] as? JsonPrimitive)?.contentOrNull
            ?: "Tool"
        val status = (update["status"] as? JsonPrimitive)?.contentOrNull
        val toolKind = (update["kind"] as? JsonPrimitive)?.contentOrNull
        val toolName = (update["toolName"] as? JsonPrimitive)?.contentOrNull ?: toolKind
        val rawInput = update["rawInput"] ?: update["input"]
        val locations = (update["locations"] as? JsonArray)?.mapNotNull { item ->
            val location = item as? JsonObject ?: return@mapNotNull null
            val path = (location["path"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val line = (location["line"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            path + (line?.let { ":$it" } ?: "")
        }.orEmpty()
        val input = rawInput as? JsonObject
        fun field(vararg keys: String) = keys.firstNotNullOfOrNull { key ->
            (input?.get(key) as? JsonPrimitive)?.contentOrNull
        }
        val detailRaw = field("command", "filePath", "path", "pattern", "query", "url", "description")
            ?: locations.takeIf { it.isNotEmpty() }?.joinToString(", ")
            ?: (rawInput as? JsonPrimitive)?.contentOrNull
        val redactor = live?.transport?.stderrBuffer?.redactor
        val safeDetail = detailRaw?.let { redactor?.redact(it) ?: it }?.take(1200)
        val outputRaw = (update["content"] as? JsonArray)?.joinToString(" ") { it.toString() }
        val safeOutput = outputRaw?.let { redactor?.redact(it) ?: it }?.take(1200)
        val now = System.currentTimeMillis()
        if (!loggedToolShape) {
            loggedToolShape = true
            MikaLog.w("Engine", "ACP tool update type=$kind hasKind=${toolKind != null} hasInput=${rawInput != null} locations=${locations.size} hasContent=${outputRaw != null}")
        }
        onStep(
            EngineStep(
                callId = callId,
                title = redactor?.redact(title)?.take(120) ?: title.take(120),
                subtitle = status?.takeIf { it in setOf("completed", "failed", "pending", "in_progress") },
                failed = status == "failed",
                atMs = now, kind = toolKind, toolName = toolName?.let { redactor?.redact(it) ?: it }?.take(120), detail = safeDetail,
                startedAtMs = if (status == "in_progress" || status == "pending") now else null,
                endedAtMs = if (status == "completed" || status == "failed") now else null,
                outputPreview = safeOutput,
            ),
        )
    }

    private fun decidePermission(mode: EngineMode, params: JsonElement?, session: String): Boolean {
        val toolCall = (params as? JsonObject)?.get("toolCall") as? JsonObject
        val kind = (toolCall?.get("kind") as? JsonPrimitive)?.contentOrNull
        val title = (toolCall?.get("title") as? JsonPrimitive)?.contentOrNull
        val action = EngineModePolicy.classify(kind, title)
        val decision = EngineModePolicy.decide(mode, action)
        MikaLog.w("Engine", "permission session=$session mode=$mode action=$action decision=$decision")
        return decision == EngineDecision.Allow
    }

    private fun promptText(text: String, mode: EngineMode): String = when (mode) {
        EngineMode.Plan ->
            "You are Nusa's main engine in Plan mode (read-only). Answer and investigate, but do not edit files, " +
                "run shell commands, or take phone actions; those are blocked in code. Reply in the user's language.\n\n$text"
        EngineMode.Code ->
            "You are Nusa's main engine in Code mode. Use your workspace tools when needed. " +
                "Phone actions are not available to you; if the user asks for one, say it stays with Nusa's native phone tools. " +
                "Use native file reading, search and glob tools first. For related shell steps, use one clear command when practical. " +
                "Use the working directory assigned to this session. Reply in the user's language with useful detail, clear structure, and restrained bold.\n\n$text"
    }

    private suspend fun ensureEngine(conversationId: String, model: String, temporaryHome: File?): Live {
        val sessionDirs = temporaryHome?.let { OpenCodeDirs(it) } ?: dirs
        val custom = if (model.startsWith("nusa-custom/")) {
            providerStore.load()?.takeIf { OpenCodeConfigWriter.customModelRef(it.config.modelId) == model }
                ?: throw EngineUnavailable("Saved provider could not be opened")
        } else null
        val skills = if (temporaryHome == null) EngineState.skills(app) else emptyMap()
        val instructions = engineInstructions(skills)
        live?.takeIf { !it.client.closed && it.workspace == conversationId && it.custom == custom &&
            it.skills == skills && it.instructions == instructions }?.let { running ->
            if (running.model == model) return running
            if (running.session?.option("model")?.options?.any { it.first == model } == true) {
                running.model = model
                return running
            }
        }
        stopLocked()
        if (!installer.verifyInstalled().ok) {
            try {
                if (!installer.install().verification.ok) throw EngineUnavailable("Runtime verification failed")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                throw EngineUnavailable("OpenCode runtime could not be installed")
            }
        }
        ensureSandbox()
        syncSkills(sessionDirs.config, skills)
        writeEngineInstructions(sessionDirs.config, skills)
        OpenCodeConfigWriter.write(sessionDirs.configFile, OpenCodeConfig(model, custom?.config))
        val env = if (custom != null) mapOf(OpenCodeConfigWriter.CUSTOM_KEY_ENV to custom.apiKey) else emptyMap()
        val process = try {
            sandbox.openOpenCode(
                workspace = conversationId,
                cwd = null,
                runtimeDir = dirs.runtimeDir(),
                configDir = sessionDirs.config,
                dataDir = sessionDirs.data,
                cacheDir = sessionDirs.cache,
                isolatedWorkspace = temporaryHome?.resolve("workspace"),
                command = listOf(OpenCodeRuntimeLock.GUEST_BINARY, "acp"),
                environment = env,
                timeoutSec = 0,
            )
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            throw EngineUnavailable("OpenCode engine could not start")
        }
        val transport = OpenCodeProcessTransport(process, listOfNotNull(custom?.apiKey))
        val client = AcpDiagnosticClient(transport.input, transport.output, { transport.exitCode() }, { transport.stderrTail() }, retainNotifications = false)
        try {
            client.request("initialize", buildJsonObject {
                put("protocolVersion", 1)
                putJsonObject("clientCapabilities") {
                    putJsonObject("fs") { put("readTextFile", false); put("writeTextFile", false) }
                    put("terminal", false)
                }
                putJsonObject("clientInfo") { put("name", "nusa"); put("version", BuildConfig.VERSION_NAME) }
            }, HANDSHAKE_TIMEOUT_MS)
        } catch (t: Throwable) {
            runCatching { client.close() }
            runCatching { transport.gracefulStop(1_500, 1_500) }
            if (t is CancellationException) throw t
            throw EngineUnavailable("OpenCode engine handshake failed")
        }
        return Live(model, conversationId, transport, client).also {
            it.custom = custom
            it.skills = skills
            it.instructions = instructions
            live = it
        }
    }

    private suspend fun ensureSession(engine: Live): AcpSessionSummary {
        engine.session?.let { return it }
        val res = engine.client.request("session/new", buildJsonObject {
            put("cwd", SandboxPaths.WORKSPACE)
            put("mcpServers", JsonArray(emptyList()))
        }, SESSION_TIMEOUT_MS)
        val summary = AcpResultParser.parseSession(res)
        if (summary.sessionId.isNullOrBlank()) throw EngineUnavailable("Engine returned no session ID")
        engine.session = summary
        return summary
    }

    private suspend fun configure(engine: Live, initial: AcpSessionSummary, mode: EngineMode, saveOptions: Boolean) {
        val deadline = System.nanoTime() + SESSION_TIMEOUT_MS * 1_000_000
        var summary = initial
        suspend fun select(key: String, value: String) {
            summary = summary.selectOption(key, value) { method, params ->
                val remaining = (deadline - System.nanoTime()) / 1_000_000
                if (remaining <= 0) throw AcpTimeoutException(method, SESSION_TIMEOUT_MS)
                engine.client.request(method, params, remaining)
            }
            engine.session = summary
        }
        val modes = initial.option("mode")?.options.orEmpty().map { it.first }
        if (mode == EngineMode.Plan && "plan" in modes) select("mode", "plan")
        if (mode == EngineMode.Code) modes.firstOrNull { it == "build" || it == "code" }?.let { select("mode", it) }
        try {
            select("model", engine.model)
        } catch (e: EngineSelectionError) {
            if (saveOptions) EngineState.rejectModel(engine.model)
            throw e
        } catch (e: AcpRemoteError) {
            if (saveOptions && e.code == -32602) EngineState.rejectModel(engine.model)
            throw e
        }
        if (!saveOptions) return
        val effort = summary.option("effort") ?: summary.option("variant") ?: summary.option("thinking")
        EngineState.discover(app, engine.model, effort)?.let { select(requireNotNull(effort).id, it) }
    }

    private suspend fun ensureSandbox() {
        val state = SandboxState.get(app)
        if (state.status.value is SandboxStatus.Ready) return
        val job = RuntimePreparer.ensure(app, retryFailed = true)
        if (job != null) withTimeoutOrNull(SANDBOX_WAIT_MS) { job.join() }
        if (state.status.value !is SandboxStatus.Ready) {
            throw EngineUnavailable("Alpine sandbox is not ready yet.")
        }
    }

    private suspend fun stopLocked() {
        val old = live ?: return
        live = null
        old.client.permissionDecider = null
        old.client.onNotification = null
        runCatching { old.client.close() }
        withContext(Dispatchers.IO) { runCatching { old.transport.gracefulStop(500, 1_500) } }
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 15_000L
        private const val SESSION_TIMEOUT_MS = 20_000L
        private const val SANDBOX_WAIT_MS = 180_000L

        @Volatile private var instance: EngineChatController? = null

        internal suspend fun temporaryReply(context: Context, text: String, history: List<Turn>, onText: suspend (String) -> Unit) {
            val controller = EngineChatController(context.applicationContext)
            withContext(Dispatchers.IO) {
                val home = Files.createTempDirectory(controller.app.cacheDir.toPath(), "nusa-temporary-chat-")
                try {
                    controller.prompt("temporary", text, EngineMode.Plan, history, onText, {}, temporaryHome = home.toFile())
                } finally {
                    withContext(NonCancellable) {
                        runCatching {
                            Files.walk(home).use { paths ->
                                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                            }
                        }.onFailure { MikaLog.w("Engine", "Temporary chat storage could not be cleared") }
                    }
                }
            }
        }

        fun get(context: Context): EngineChatController =
            instance ?: synchronized(this) {
                instance ?: EngineChatController(context.applicationContext).also { instance = it }
            }
    }
}

/**
 * Per-turn desk brain adapter: OpenCode main engine first, native harness as
 * visible fallback when the engine fails before producing output, and for
 * clear phone tasks. Notice/late-result reports stay native.
 */
class OpenCodeDeskBrain(
    private val app: Context,
    private val conversationId: String,
    private val nativeBrain: () -> DeskBrain?,
) : DeskBrain {
    private var seed: List<Turn> = emptyList()

    override fun seed(prior: List<Turn>) {
        seed = prior
    }

    override suspend fun reply(userText: String, ctx: ReplyContext) {
        suspend fun native(reason: String) {
            val brain = nativeBrain()
            MikaLog.w("Engine", "fallback reason=$reason available=" + (brain != null))
            ctx.toolStep(EngineStep("native-route", if (brain == null) "Native model unavailable" else "Using native model",
                reason, failed = brain == null, atMs = System.currentTimeMillis()))
            if (brain == null) throw EngineUnavailable("$reason. No native model is configured.")
            brain.seed(seed)
            val replyOnly = object : ReplyContext {
                override suspend fun say(delta: String) = ctx.say(delta)
                override suspend fun callTool(name: String, arguments: JsonObject): JsonObject? =
                    if (name in setOf(DeskTools.DISPATCH, DeskTools.ADD, DeskTools.ANSWER)) null
                    else ctx.callTool(name, arguments)
                override suspend fun nextRound() = ctx.nextRound()
                override suspend fun toolStep(step: EngineStep) = ctx.toolStep(step)
            }
            try {
                brain.reply(userText, replyOnly)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MikaLog.w("Engine", "fallback failed reason=" + replyFailure(e))
                throw IllegalStateException(replyFailure(e))
            }
        }
        val mode = EngineModeStore.get(app)
        if (mode == EngineMode.Code && PhoneTaskHint.isPhoneTask(userText)) return native("Phone actions require native tools")
        try {
            EngineChatController.get(app).prompt(conversationId, userText, mode, seed, ctx::say, ctx::toolStep)
        } catch (e: EngineUnavailable) {
            // Native tools do not enforce the engine's read-only policy.
            if (mode == EngineMode.Plan) throw e
            val alternate = e.freeAlternative
            if (alternate != null) {
                ctx.toolStep(EngineStep("free-fallback", "Trying " + EngineState.label(alternate), e.message,
                    atMs = System.currentTimeMillis(), kind = "notice"))
                try {
                    EngineChatController.get(app).prompt(conversationId, userText, mode, seed, ctx::say, ctx::toolStep,
                        modelOverride = alternate)
                    return
                } catch (retry: EngineUnavailable) {
                    native(retry.message ?: "Free model unavailable")
                    return
                }
            }
            native(e.message ?: "Engine unavailable")
        }
    }

    override suspend fun lateResult(name: String, result: kotlinx.serialization.json.JsonObject, ctx: ReplyContext) {
        nativeBrain()?.also { it.seed(seed) }?.lateResult(name, result, ctx)
    }

    override suspend fun notice(text: String, ctx: ReplyContext) {
        nativeBrain()?.also { it.seed(seed) }?.notice(text, ctx)
    }

    override fun remember(assistantText: String) {
        nativeBrain()?.remember(assistantText)
    }

    override fun heard(userText: String) {
        nativeBrain()?.heard(userText)
    }
}
