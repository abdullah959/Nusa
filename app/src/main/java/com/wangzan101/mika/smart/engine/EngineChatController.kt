package com.wangzan101.mika.smart.engine

import android.content.Context
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.cap.sandbox.AndroidSandbox
import com.wangzan101.mika.cap.sandbox.RuntimePreparer
import com.wangzan101.mika.cap.sandbox.SandboxState
import com.wangzan101.mika.core.agent.EngineStep
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.frontdesk.DeskBrain
import com.wangzan101.mika.core.frontdesk.ReplyContext
import com.wangzan101.mika.core.workspace.SandboxPaths
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.smart.OpenCodeFreeModels
import com.wangzan101.mika.smart.SmartModelSource
import com.wangzan101.mika.smart.SmartModelStore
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

/** Engine could not run at all; caller may fall back to the native harness before any output. */
class EngineUnavailable(message: String) : Exception(message)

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
        val model: String,
        val workspace: String,
        val transport: OpenCodeProcessTransport,
        val client: AcpDiagnosticClient,
    ) {
        val sessions = HashMap<String, String>()
    }

    @Volatile private var live: Live? = null

    /** True when the pinned runtime is installed and verified; cheap, no process start. */
    fun runtimeInstalled(): Boolean = runCatching { installer.verifyInstalled().ok }.getOrDefault(false)

    suspend fun prompt(
        conversationId: String,
        text: String,
        mode: EngineMode,
        seed: List<Turn>,
        onText: suspend (String) -> Unit,
        onStep: suspend (EngineStep) -> Unit,
    ) {
        lock.withLock {
            val engine = ensureEngine(conversationId)
            val sessionId = ensureSession(engine, conversationId, seed)
            engine.client.permissionDecider = { params -> decidePermission(mode, params) }
            val pending = ArrayDeque<AcpNotification>()
            val gate = Any()
            var failure: Throwable? = null
            engine.client.onNotification = { note ->
                synchronized(gate) { pending.addLast(note) }
            }
            try {
                val params = buildJsonObject {
                    put("sessionId", sessionId)
                    putJsonArray("prompt") {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", promptText(text, mode))
                        })
                    }
                }
                // Drain notifications while the prompt runs so text/tool cards stream live.
                val drainer = Thread {
                    while (!Thread.currentThread().isInterrupted) {
                        val note = synchronized(gate) { if (pending.isEmpty()) null else pending.removeFirst() }
                        if (note == null) {
                            try { Thread.sleep(40) } catch (_: InterruptedException) { break }
                            continue
                        }
                        kotlinx.coroutines.runBlocking { handleUpdate(note, sessionId, onText, onStep) }
                    }
                }.apply { isDaemon = true; start() }
                try {
                    val res = engine.client.request("session/prompt", params, PROMPT_TIMEOUT_MS)
                    val stop = ((res as? JsonObject)?.get("stopReason") as? JsonPrimitive)?.contentOrNull
                    if (stop == "error") throw EngineUnavailable("OpenCode ended the turn with an error.")
                } catch (e: CancellationException) {
                    withContext(NonCancellable) {
                        runCatching {
                            engine.client.notify("session/cancel", buildJsonObject { put("sessionId", sessionId) })
                        }
                    }
                    throw e
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    drainer.interrupt()
                    // Final drain so the last chunks/cards are not lost.
                    while (true) {
                        val note = synchronized(gate) { if (pending.isEmpty()) null else pending.removeFirst() } ?: break
                        handleUpdate(note, sessionId, onText, onStep)
                    }
                }
            } finally {
                engine.client.onNotification = null
                engine.client.permissionDecider = null
            }
            failure?.let {
                if (engine.client.closed) stopLocked()
                throw EngineUnavailable(it.message ?: it.javaClass.simpleName)
            }
        }
    }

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
        onStep(
            EngineStep(
                callId = callId,
                title = title.take(120),
                subtitle = status?.takeIf { it != "completed" && it != "in_progress" && it != "pending" },
                failed = status == "failed",
                atMs = System.currentTimeMillis(),
            ),
        )
    }

    private fun decidePermission(mode: EngineMode, params: JsonElement?): Boolean {
        val toolCall = (params as? JsonObject)?.get("toolCall") as? JsonObject
        val kind = (toolCall?.get("kind") as? JsonPrimitive)?.contentOrNull
        val title = (toolCall?.get("title") as? JsonPrimitive)?.contentOrNull
        val action = EngineModePolicy.classify(kind, title)
        return EngineModePolicy.decide(mode, action) == EngineDecision.Allow
    }

    private fun promptText(text: String, mode: EngineMode): String = when (mode) {
        EngineMode.Plan ->
            "You are Nusa's main engine in Plan mode (read-only). Answer and investigate, but do not edit files, " +
                "run shell commands, or take phone actions; those are blocked in code. Reply in the user's language.\n\n$text"
        EngineMode.Code ->
            "You are Nusa's main engine in Code mode. Use your workspace tools when needed. " +
                "Phone actions are not available to you; if the user asks for one, say it stays with Nusa's native phone tools. " +
                "Reply in the user's language.\n\n$text"
    }

    private suspend fun ensureEngine(conversationId: String): Live {
        val desiredModel = modelFor(runCatching { providerStore.load() }.getOrNull())
        live?.takeIf { !it.client.closed && it.model == desiredModel && it.workspace == conversationId }
            ?.let { return it }
        stopLocked()
        if (!runtimeInstalled()) {
            try {
                installer.install()
            } catch (t: Throwable) {
                throw EngineUnavailable("OpenCode runtime could not be installed: ${t.message ?: t.javaClass.simpleName}")
            }
            if (!runtimeInstalled()) throw EngineUnavailable("OpenCode runtime is not installed.")
        }
        ensureSandbox()
        val custom = runCatching { providerStore.load() }.getOrNull()
        val model = modelFor(custom)
        OpenCodeConfigWriter.write(dirs.configFile, OpenCodeConfig(model, custom?.config))
        val env = if (custom != null) mapOf(OpenCodeConfigWriter.CUSTOM_KEY_ENV to custom.apiKey) else emptyMap()
        val process = try {
            sandbox.openOpenCode(
                workspace = conversationId,
                cwd = null,
                runtimeDir = dirs.runtimeDir(),
                configDir = dirs.config,
                dataDir = dirs.data,
                cacheDir = dirs.cache,
                command = listOf(OpenCodeRuntimeLock.GUEST_BINARY, "acp"),
                environment = env,
                timeoutSec = 0,
            )
        } catch (t: Throwable) {
            throw EngineUnavailable("OpenCode engine could not start: ${t.message ?: t.javaClass.simpleName}")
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
            throw EngineUnavailable("OpenCode engine handshake failed: ${t.message ?: t.javaClass.simpleName}")
        }
        return Live(model, conversationId, transport, client).also { live = it }
    }

    private fun modelFor(custom: OpenCodeCustomProvider?): String {
        if (custom != null) return OpenCodeConfigWriter.customModelRef(custom.config.modelId)
        val smart = runCatching { SmartModelStore.get(app) }.getOrNull()
        return if (smart?.source == SmartModelSource.OpenCodeFree) {
            OpenCodeFreeModels.normalizeId(smart.openCodeModelId)
        } else {
            OpenCodeFreeModels.DEFAULT_ID
        }
    }

    private suspend fun ensureSession(engine: Live, conversationId: String, seed: List<Turn>): String {
        engine.sessions[conversationId]?.let { return it }
        val res = try {
            engine.client.request("session/new", buildJsonObject {
                put("cwd", SandboxPaths.WORKSPACE)
                put("mcpServers", JsonArray(emptyList()))
            }, SESSION_TIMEOUT_MS)
        } catch (t: Throwable) {
            throw EngineUnavailable("OpenCode session could not start: ${t.message ?: t.javaClass.simpleName}")
        }
        val summary = AcpResultParser.parseSession(res)
        val sessionId = summary.sessionId?.takeIf { it.isNotBlank() }
            ?: throw EngineUnavailable("OpenCode session returned no session id.")
        engine.sessions[conversationId] = sessionId
        // Seed a fresh session with recent turns so reopened chats keep context.
        val prior = seed.takeLast(6).filter { it.userText.isNotBlank() || it.outcome.isNotBlank() }
        if (prior.isNotEmpty()) {
            val history = prior.joinToString("\n") { t ->
                "User: ${t.userText.take(500)}\nNusa: ${t.outcome.take(500)}"
            }
            runCatching {
                engine.client.request("session/prompt", buildJsonObject {
                    put("sessionId", sessionId)
                    putJsonArray("prompt") {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", "Earlier conversation for context only. Do not reply to it; just remember it.\n$history")
                        })
                    }
                }, SESSION_TIMEOUT_MS)
            }
        }
        return sessionId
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
        runCatching { old.client.close() }
        withContext(Dispatchers.IO) { runCatching { old.transport.gracefulStop(2_000, 1_500) } }
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 15_000L
        private const val SESSION_TIMEOUT_MS = 20_000L
        private const val PROMPT_TIMEOUT_MS = 600_000L
        private const val SANDBOX_WAIT_MS = 180_000L

        @Volatile private var instance: EngineChatController? = null

        fun get(context: Context): EngineChatController =
            instance ?: synchronized(this) {
                instance ?: EngineChatController(context.applicationContext).also { instance = it }
            }
    }
}

/** Clear phone-task requests stay on the native harness until the phone bridge exists. */
object PhoneTaskHint {
    private val markers = listOf(
        "open facebook", "open whatsapp", "open youtube", "open messenger", "open telegram",
        "open the app", "launch ", "call ", "send sms", "send a message to", "take a screenshot",
        "facebook feed", "my feed", "scroll ", "tap ", "phone e", "app kholo", "facebook kholo",
        "whatsapp kholo", "call dao", "sms pathao",
    )

    fun isPhoneTask(text: String): Boolean {
        val t = text.lowercase()
        return markers.any { it in t }
    }
}

/**
 * Per-turn desk brain adapter: OpenCode main engine first, native harness as
 * hidden fallback when the engine fails before producing output, and for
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
        if (PhoneTaskHint.isPhoneTask(userText)) {
            nativeBrain()?.reply(userText, ctx)
                ?: throw EngineUnavailable("Phone tasks need a native model configured in Settings.")
            return
        }
        var produced = false
        try {
            EngineChatController.get(app).prompt(
                conversationId = conversationId,
                text = userText,
                mode = EngineModeStore.get(app),
                seed = seed,
                onText = { delta -> produced = true; ctx.say(delta) },
                onStep = { step -> produced = true; ctx.toolStep(step) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (produced) throw t
            val native = nativeBrain() ?: throw t
            native.seed(seed)
            native.reply(userText, ctx)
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
