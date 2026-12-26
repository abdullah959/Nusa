package com.wangzan101.mika.smart.diag

import android.content.Context
import com.wangzan101.mika.settings.ProviderStore
import com.wangzan101.mika.smart.engine.EngineState
import com.wangzan101.mika.smart.engine.syncSkills
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.cap.sandbox.AndroidSandbox
import com.wangzan101.mika.device.DeviceProfiles
import com.wangzan101.mika.cap.sandbox.RuntimePreparer
import com.wangzan101.mika.cap.sandbox.SandboxState
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.workspace.SandboxError
import com.wangzan101.mika.core.workspace.SandboxPaths
import com.wangzan101.mika.smart.OpenCodeFreeModels
import com.wangzan101.mika.smart.SmartModelSource
import com.wangzan101.mika.smart.SmartModelStore
import com.wangzan101.mika.smart.runtime.OpenCodeConfig
import com.wangzan101.mika.smart.runtime.OpenCodeConfigWriter
import com.wangzan101.mika.smart.runtime.OpenCodeCustomProvider
import com.wangzan101.mika.smart.runtime.OpenCodeCustomProviderConfig
import com.wangzan101.mika.smart.runtime.OpenCodeCustomProviderStore
import com.wangzan101.mika.smart.runtime.OpenCodeDirs
import com.wangzan101.mika.smart.runtime.OpenCodeInstallProgress
import com.wangzan101.mika.smart.runtime.OpenCodeRemoval
import com.wangzan101.mika.smart.runtime.OpenCodeRuntimeInstaller
import com.wangzan101.mika.smart.runtime.OpenCodeRuntimeLock
import com.wangzan101.mika.smart.runtime.OpenCodeVerifyResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private const val DIAG_WORKSPACE_WIRE = "opencode-diagnostics"
private const val HANDSHAKE_TIMEOUT_MS = 15_000L
private const val SESSION_TIMEOUT_MS = 20_000L
private const val PROMPT_TIMEOUT_MS = 120_000L
private const val VERSION_TIMEOUT_MS = 20_000L
private const val SANDBOX_PREPARE_WAIT_MS = 180_000L
private const val PROMPT_TEXT = "Reply with exactly: NUSA_OPENCODE_OK"

private class DiagFailure(message: String, val retry: DiagRetry? = null) : Exception(message)

private data class EngineConfig(
    val model: String,
    val custom: OpenCodeCustomProvider? = null,
)

private class LiveEngine(
    val config: EngineConfig,
    val transport: OpenCodeProcessTransport,
    val client: AcpDiagnosticClient,
) {
    var session: AcpSessionDiag? = null
    var skills = emptyMap<String, ByteArray>()
}

private class BoundedBytes(private val cap: Int) {
    private val out = ByteArrayOutputStream()

    @Synchronized
    fun append(buf: ByteArray, off: Int, len: Int) {
        val room = cap - out.size()
        if (room > 0) out.write(buf, off, minOf(room, len))
    }

    @Synchronized
    fun text(): String = out.toString(Charsets.UTF_8.name())
}

/**
 * Drives the WP2 OpenCode diagnostic screen on device: explicit runtime install/verify, pinned
 * version check, ACP initialize/session/prompt over NDJSON, idle RAM probe, clean stop + orphan
 * scan, custom-provider secure entry, and a redacted plain-text gate report.
 *
 * Everything expensive runs on [Dispatchers.IO] inside this controller's scope. The engine is
 * stopped when the screen is disposed; no OpenCode process is ever started automatically.
 */
class OpenCodeDiagController private constructor(private val app: Context) {
    private val dirs = OpenCodeDirs(app)
    private val installer = OpenCodeRuntimeInstaller.create(app, dirs)
    private val providerStore = OpenCodeCustomProviderStore.create(app, dirs)
    private val sandbox: AndroidSandbox by lazy { AndroidSandbox(app, SandboxState.get(app)) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(OpenCodeDiagState())
    val state: StateFlow<OpenCodeDiagState> = _state.asStateFlow()

    private val opLock = Any()
    private var activeJob: Job? = null
    private var currentToken = 0L
    private val tokenCounter = AtomicLong(0)

    @Volatile private var engine: LiveEngine? = null
    @Volatile private var disposed = false
    private val knownSecrets = mutableSetOf<String>()
    private val redactor = SecretRedactor()

    init {
        scope.launch { refreshInternal() }
    }

    // ---------- state / runtime ----------

    private fun readVerify(): OpenCodeVerifyResult =
        runCatching { installer.verifyInstalled() }.getOrElse {
            OpenCodeVerifyResult(
                ok = false,
                reason = "verification failed: ${it.message ?: it.javaClass.simpleName}",
            )
        }

    private fun refreshInternal() {
        if (disposed) return
        val sizes = dirs.sizes()
        val v = readVerify()
        val rs = runCatching { installer.state() }.getOrNull()
        val loaded = loadProviderSafely()
        _state.update { st ->
            st.copy(
                runtimeChecked = true,
                runtime = v,
                runtimeState = rs,
                sizes = sizes,
                sizesBaseline = st.sizesBaseline ?: sizes,
                provider = loaded?.config ?: st.provider,
                providerNotice = st.providerNotice ?: if (loaded == null && dirs.customProviderFile.isFile) {
                    "A saved custom provider file exists but could not be read. Re-enter the API key and tap Save provider."
                } else null,
            )
        }
    }

    private fun refreshRuntimeFields() {
        val sizes = dirs.sizes()
        val v = readVerify()
        val rs = runCatching { installer.state() }.getOrNull()
        _state.update { it.copy(runtimeChecked = true, runtime = v, runtimeState = rs, sizes = sizes) }
    }

    private fun registerSecret(secret: String?) {
        if (secret.isNullOrBlank()) return
        synchronized(knownSecrets) {
            knownSecrets += secret
            redactor.setSecrets(knownSecrets.toList())
        }
    }

    private fun redact(text: String): String = redactor.redact(text)

    private fun loadProviderSafely(): OpenCodeCustomProvider? {
        val p = runCatching { providerStore.load() }.getOrNull() ?: return null
        registerSecret(p.apiKey)
        return p
    }

    private fun requireRuntime(): OpenCodeVerifyResult {
        val v = readVerify()
        if (!v.ok) {
            val sizes = dirs.sizes()
            val rs = runCatching { installer.state() }.getOrNull()
            _state.update { it.copy(runtimeChecked = true, runtime = v, runtimeState = rs, sizes = sizes) }
            throw DiagFailure(
                "OpenCode runtime is not installed or failed verification: ${v.reason ?: "unknown reason"}. Tap Install / verify runtime first.",
                DiagRetry.INSTALL,
            )
        }
        return v
    }

    private suspend fun ensureSandboxReady(retry: DiagRetry) {
        val sandboxState = SandboxState.get(app)
        if (sandboxState.status.value is SandboxStatus.Ready) return
        val job = RuntimePreparer.ensure(app, retryFailed = true)
        if (job != null) withTimeoutOrNull(SANDBOX_PREPARE_WAIT_MS) { job.join() }
        val status = sandboxState.status.value
        if (status !is SandboxStatus.Ready) {
            val why = when (status) {
                is SandboxStatus.Broken -> status.reason
                is SandboxStatus.Unsupported -> status.reason
                is SandboxStatus.Installing -> "still preparing: ${status.step} (${status.percent}%)"
                SandboxStatus.NotInstalled -> "sandbox rootfs is not installed yet"
                is SandboxStatus.Ready -> ""
            }
            throw DiagFailure("Alpine sandbox is not ready: $why. Tap Retry, or open the Linux sandbox setup once and try again.", retry)
        }
    }

    // ---------- action serialization ----------

    private fun launchOp(
        cancelActive: Boolean = false,
        label: String,
        retry: DiagRetry?,
        block: suspend () -> Unit,
    ) {
        if (disposed) return
        val created: Job
        val token: Long
        var previous: Job? = null
        synchronized(opLock) {
            val current = activeJob
            if (current?.isActive == true) {
                if (!cancelActive) return
                previous = current
                current.cancel()
            }
            token = tokenCounter.incrementAndGet()
            currentToken = token
            _state.update { it.copy(busy = true, busyLabel = label, error = null, idleProgressSec = null) }
            created = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    previous?.let { prev -> withTimeoutOrNull(1_500L) { prev.join() } }
                    if (!disposed) block()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    if (!disposed) onFailure(label, retry, t)
                } finally {
                    synchronized(opLock) {
                        if (currentToken == token) {
                            activeJob = null
                            _state.update { it.copy(busy = false, busyLabel = null, idleProgressSec = null) }
                        }
                    }
                }
            }
            activeJob = created
        }
        created.start()
    }

    private fun onFailure(title: String, retry: DiagRetry?, t: Throwable) {
        val raw = when (t) {
            is DiagFailure -> t.message
            is SandboxError -> "${t.code}: ${t.message}"
            is AcpRemoteError -> t.message
            is AcpTimeoutException -> t.message
            is AcpProcessClosedException -> t.message
            else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        }
        val msg = redact(raw ?: "Unknown error").take(3500)
        val retryWith = (t as? DiagFailure)?.retry ?: retry
        _state.update { it.copy(error = DiagError(title, msg, retryWith)) }
    }

    // ---------- explicit actions ----------

    fun installRuntime() = launchOp(label = "Installing / verifying OpenCode runtime…", retry = DiagRetry.INSTALL) {
        if (engine != null) stopEngineInternal()
        val before = dirs.sizes()
        _state.update {
            it.copy(installing = true, installProgress = OpenCodeInstallProgress(OpenCodeInstallProgress.Phase.CHECKING))
        }
        try {
            val outcome = installer.install { progress -> _state.update { it.copy(installProgress = progress) } }
            val after = dirs.sizes()
            _state.update { st ->
                st.copy(
                    installing = false,
                    installProgress = null,
                    lastInstall = outcome,
                    runtimeChecked = true,
                    runtime = outcome.verification,
                    runtimeState = outcome.state,
                    sizes = after,
                    sizesBaseline = st.sizesBaseline ?: before,
                    sizesAfterInstall = after,
                    sizesAfterAcpStart = null,
                )
            }
        } catch (e: CancellationException) {
            _state.update { it.copy(installing = false, installProgress = null) }
            throw e
        } catch (e: Throwable) {
            _state.update { it.copy(installing = false, installProgress = null) }
            refreshRuntimeFields()
            throw e
        }
    }

    fun runVersionCheck() = launchOp(label = "Running opencode --version…", retry = DiagRetry.VERSION) {
        requireRuntime()
        ensureSandboxReady(DiagRetry.VERSION)
        val result = runOneShot(listOf(OpenCodeRuntimeLock.GUEST_BINARY, "--version"))
        _state.update { it.copy(versionResult = result) }
        // Prototype Gate evidence: what /proc looks like from inside the same jail. Full host /proc
        // is bound for this prototype only; the report records this exposure and its release TODO.
        _state.update { it.copy(busyLabel = "Recording jail /proc visibility…") }
        val proc = runProcListing()
        _state.update { it.copy(procListing = proc) }
    }

    fun initializeAcp() = launchOp(label = "Starting OpenCode ACP and running initialize…", retry = DiagRetry.INITIALIZE) {
        stopEngineInternal()
        startEngine(currentSmartConfig(), DiagRetry.INITIALIZE)
    }

    fun newSession() = launchOp(label = "Requesting session/new and reading config options…", retry = DiagRetry.SESSION) {
        val live = ensureEngine(currentSmartConfig(), DiagRetry.SESSION)
        val session = try {
            requestNewSession(live, DiagRetry.SESSION)
        } catch (t: Throwable) {
            if (t is AcpProcessClosedException || t is AcpTimeoutException) stopEngineInternal()
            throw t
        }
        live.session = session
        _state.update { it.copy(session = session, engineAlive = !live.client.closed, engineModel = live.config.model) }
    }

    fun runFreePrompt() = launchOp(label = "Running free-model rotation test (Gate B1)…", retry = DiagRetry.PROMPT_FREE) {
        runPromptInternal(useCustom = false)
    }

    fun runOwnPrompt() = launchOp(label = "Running custom-provider test prompt…", retry = DiagRetry.PROMPT_OWN) {
        runPromptInternal(useCustom = true)
    }

    fun measureIdle60() = launchOp(label = "Measuring idle RAM for 60 s…", retry = DiagRetry.IDLE) {
        val live = engine
        if (live == null || live.client.closed) {
            throw DiagFailure("Start ACP initialize first, then measure 60 s idle RAM.", DiagRetry.INITIALIZE)
        }
        val started = System.nanoTime()
        var samples = 0
        var probeAvailable = false
        var maxRss: Long? = null
        var lastRss: Long? = null
        var lastProbe = "not sampled"
        while (true) {
            if (engine !== live || live.client.closed) {
                throw DiagFailure("OpenCode process exited during the idle measurement.", DiagRetry.IDLE)
            }
            val snap = OpenCodeProcessProbe.snapshot()
            samples++
            lastProbe = snap.describe()
            if (snap.available) {
                probeAvailable = true
                val rss = snap.openCodeRssKb ?: snap.treeRssKb
                if (rss != null) {
                    lastRss = rss
                    if (maxRss == null || rss > maxRss) maxRss = rss
                }
            }
            val elapsed = (System.nanoTime() - started) / 1_000_000L
            val sec = (elapsed / 1000L).toInt()
            if (sec != _state.value.idleProgressSec) {
                _state.update {
                    it.copy(
                        idleProgressSec = sec,
                        busyLabel = "Measuring idle RAM… ${minOf(sec, 60)}s / 60s",
                    )
                }
            }
            if (elapsed >= IdleDiag.REQUIRED_MS) break
            delay(minOf(1_000L, IdleDiag.REQUIRED_MS - elapsed).coerceAtLeast(1L))
        }
        val elapsed = (System.nanoTime() - started) / 1_000_000L
        val diag = IdleDiag(
            elapsedMs = elapsed,
            samples = samples,
            probeAvailable = probeAvailable,
            rssAfterKb = lastRss,
            rssMaxKb = maxRss,
            probeText = lastProbe,
        )
        _state.update { it.copy(idle = diag, idleProgressSec = null) }
    }

    fun stopAndVerify() = launchOp(
        cancelActive = true,
        label = "Stopping OpenCode and checking for leftover processes…",
        retry = DiagRetry.STOP,
    ) {
        val wasAlive = engine != null
        val outcome = stopEngineInternal()
        delay(400)
        val probe = OpenCodeProcessProbe.snapshot()
        val leftovers = if (probe.available) probe.entries.size else null
        val clean = if (probe.available) probe.entries.isEmpty() else null
        val diag = StopDiag(
            hadProcess = wasAlive,
            exitCode = outcome?.exitCode,
            graceful = outcome?.graceful ?: true,
            forced = outcome?.forced ?: false,
            stopElapsedMs = outcome?.elapsedMs ?: 0L,
            probeAvailable = probe.available,
            leftoverCount = leftovers,
            clean = clean,
            probeText = probe.describe(),
        )
        _state.update { it.copy(stop = diag, engineAlive = false, engineModel = null) }
    }

    fun removeRuntime(deleteData: Boolean) = launchOp(
        label = if (deleteData) "Removing OpenCode runtime, cache and data…" else "Removing OpenCode runtime and cache…",
        retry = null,
    ) {
        stopEngineInternal()
        val removal: OpenCodeRemoval = installer.remove(deleteData)
        if (deleteData) {
            runCatching { providerStore.clear() }
            SmartModelStore.setOpenCodeFree(app, SmartModelStore.get(app).openCodeModelId)
        }
        val v = readVerify()
        val rs = runCatching { installer.state() }.getOrNull()
        val loaded = if (deleteData) null else loadProviderSafely()
        _state.update {
            it.copy(
                lastRemoval = removal,
                runtimeChecked = true,
                runtime = v,
                runtimeState = rs,
                sizes = removal.after,
                sizesAfterInstall = null,
                sizesAfterAcpStart = null,
                lastInstall = null,
                handshake = null,
                rssAfterStartKb = null,
                rssAfterStartProbe = null,
                session = null,
                idle = null,
                freePrompt = null,
                ownPrompt = null,
                stop = null,
                versionResult = null,
                procListing = null,
                engineAlive = false,
                engineModel = null,
                provider = if (deleteData) null else (loaded?.config ?: it.provider),
                providerNotice = if (deleteData) "Custom provider entry was removed with data." else it.providerNotice,
                report = null,
            )
        }
    }

    fun retry(action: DiagRetry) {
        when (action) {
            DiagRetry.INSTALL -> installRuntime()
            DiagRetry.VERSION -> runVersionCheck()
            DiagRetry.INITIALIZE -> initializeAcp()
            DiagRetry.SESSION -> newSession()
            DiagRetry.PROMPT_FREE -> runFreePrompt()
            DiagRetry.PROMPT_OWN -> runOwnPrompt()
            DiagRetry.STOP -> stopAndVerify()
            DiagRetry.IDLE -> measureIdle60()
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    /** Stop a download or test currently running on this screen. */
    fun cancelCurrentOperation() {
        synchronized(opLock) { activeJob }?.cancel()
    }

    // ---------- custom provider (secure entry) ----------

    /** Validates and saves the custom provider encrypted. Returns a user-facing error, or null on success. */
    fun saveProvider(baseUrl: String, modelId: String, apiKey: String, contextTokens: Int, outputTokens: Int): String? {
        return try {
            val config = OpenCodeCustomProviderConfig(
                OpenCodeConfigWriter.validateBaseUrl(baseUrl),
                OpenCodeConfigWriter.validateModelId(modelId),
                OpenCodeConfigWriter.validateContextTokens(contextTokens),
                OpenCodeConfigWriter.validateOutputTokens(outputTokens),
            )
            val key = OpenCodeConfigWriter.validateApiKey(apiKey)
            providerStore.save(OpenCodeCustomProvider(config, key))
            ProviderStore.get(app).replies.clear(OpenCodeConfigWriter.customModelRef(config.modelId))
            EngineState.selectCustom(app, config.modelId)
            registerSecret(key)
            val smallContext = OpenCodeConfigWriter.contextWarning(contextTokens)
            _state.update {
                it.copy(
                    provider = config,
                    providerNotice = listOfNotNull(
                        "Saved encrypted. The key is sent only through {env:NUSA_OC_CUSTOM_API_KEY}; reports never show it.",
                        smallContext,
                    ).joinToString(" · "),
                )
            }
            null
        } catch (e: Exception) {
            val msg = redact(e.message ?: e.javaClass.simpleName)
            _state.update { it.copy(providerNotice = "Could not save provider: $msg") }
            msg
        }
    }

    fun clearProvider() {
        runCatching { providerStore.clear() }
        SmartModelStore.setOpenCodeFree(app, SmartModelStore.get(app).openCodeModelId)
        _state.update {
            it.copy(
                provider = null,
                providerNotice = "Saved custom provider removed from this phone.",
            )
        }
    }

    // ---------- engine ----------

    private fun currentSmartConfig(): EngineConfig {
        val smart = runCatching { SmartModelStore.get(app) }.getOrNull()
        val model = if (smart?.source == SmartModelSource.OpenCodeFree) {
            OpenCodeFreeModels.normalizeId(smart.openCodeModelId)
        } else {
            OpenCodeFreeModels.DEFAULT_ID
        }
        return EngineConfig(model)
    }

    private suspend fun ensureEngine(config: EngineConfig, retry: DiagRetry): LiveEngine {
        var live = engine
        if (live != null && (live.client.closed || live.config != config || live.skills != EngineState.skills(app))) {
            stopEngineInternal()
            live = null
        }
        if (live == null) live = startEngine(config, retry)
        return live
    }

    private suspend fun ensureSessionFor(config: EngineConfig, retry: DiagRetry): LiveEngine {
        val live = ensureEngine(config, retry)
        if (live.session == null) {
            val session = try {
                requestNewSession(live, retry)
            } catch (t: Throwable) {
                if (t is AcpProcessClosedException || t is AcpTimeoutException) stopEngineInternal()
                throw t
            }
            live.session = session
            _state.update { it.copy(session = session, engineAlive = !live.client.closed, engineModel = live.config.model) }
        }
        return live
    }

    private suspend fun startEngine(config: EngineConfig, retry: DiagRetry): LiveEngine {
        requireRuntime()
        ensureSandboxReady(retry)
        val custom = config.custom
        registerSecret(custom?.apiKey)
        val secrets = listOfNotNull(custom?.apiKey)
        val skills = EngineState.skills(app)
        try {
            syncSkills(dirs.config, skills)
            OpenCodeConfigWriter.write(dirs.configFile, OpenCodeConfig(config.model, custom?.config))
        } catch (e: Exception) {
            throw DiagFailure("Could not write OpenCode config: ${e.message ?: e.javaClass.simpleName}", retry)
        }
        val env = if (custom != null) mapOf(OpenCodeConfigWriter.CUSTOM_KEY_ENV to custom.apiKey) else emptyMap()
        val process = try {
            sandbox.openOpenCode(
                workspace = DIAG_WORKSPACE_WIRE,
                cwd = null,
                runtimeDir = dirs.runtimeDir(),
                configDir = dirs.config,
                dataDir = dirs.data,
                cacheDir = dirs.cache,
                command = listOf(OpenCodeRuntimeLock.GUEST_BINARY, "acp"),
                environment = env,
                timeoutSec = 0,
            )
        } catch (e: SandboxError) {
            throw DiagFailure("Could not start OpenCode in the sandbox: ${e.code}: ${e.message}", retry)
        }
        val transport = OpenCodeProcessTransport(process, secrets)
        val client = AcpDiagnosticClient(
            transport.input,
            transport.output,
            exitCode = { transport.exitCode() },
            stderrTail = { transport.stderrTail() },
        )
        val begin = System.nanoTime()
        val result = try {
            client.request("initialize", initializeParams(), HANDSHAKE_TIMEOUT_MS)
        } catch (t: Throwable) {
            runCatching { client.close() }
            runCatching { transport.gracefulStop(1_500, 1_500) }
            throw t
        }
        val elapsedMs = ((System.nanoTime() - begin) / 1_000_000L).coerceAtLeast(0L)
        val snapshot = OpenCodeProcessProbe.snapshot()
        val rss = snapshot.openCodeRssKb ?: snapshot.treeRssKb
        val handshake = try {
            parseHandshake(result, elapsedMs, client, transport, rss, snapshot.describe())
        } catch (t: Throwable) {
            runCatching { client.close() }
            runCatching { transport.gracefulStop(1_500, 1_500) }
            throw DiagFailure("Invalid ACP initialize response: ${t.message ?: t.javaClass.simpleName}", retry)
        }
        val live = LiveEngine(config, transport, client).also { it.skills = skills }
        engine = live
        val sizesNow = dirs.sizes()
        _state.update {
            it.copy(
                handshake = handshake,
                session = null,
                rssAfterStartKb = rss,
                rssAfterStartProbe = snapshot.describe(),
                idle = null,
                engineAlive = true,
                engineModel = config.model,
                sizes = sizesNow,
                sizesAfterAcpStart = sizesNow,
            )
        }
        return live
    }

    private fun initializeParams(): JsonObject = buildJsonObject {
        put("protocolVersion", 1)
        putJsonObject("clientCapabilities") {
            putJsonObject("fs") {
                put("readTextFile", false)
                put("writeTextFile", false)
            }
            put("terminal", false)
        }
        putJsonObject("clientInfo") {
            put("name", "nusa")
            put("version", BuildConfig.VERSION_NAME)
        }
    }

    private fun parseHandshake(
        result: kotlinx.serialization.json.JsonElement,
        elapsedMs: Long,
        client: AcpDiagnosticClient,
        transport: OpenCodeProcessTransport,
        rssKb: Long?,
        probeText: String,
    ): AcpHandshakeResult {
        val o = result as? JsonObject
            ?: throw IllegalArgumentException("initialize result is not a JSON object: ${result.toString().take(500)}")
        val protocolVersion = (o["protocolVersion"] as? JsonPrimitive)?.intOrNull
            ?: throw IllegalArgumentException("initialize result has no protocolVersion: ${result.toString().take(600)}")
        val agent = o["agentInfo"] as? JsonObject
        val authArr = o["authMethods"] as? JsonArray
        val methods = authArr.orEmpty().mapNotNull { el ->
            val ao = el as? JsonObject ?: return@mapNotNull null
            val id = (ao["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            AcpAuthMethod(
                id = id,
                name = (ao["name"] as? JsonPrimitive)?.contentOrNull ?: id,
                description = (ao["description"] as? JsonPrimitive)?.contentOrNull,
            )
        }
        val caps = o["agentCapabilities"] ?: o["capabilities"] ?: JsonObject(emptyMap())
        return AcpHandshakeResult(
            protocolVersion = protocolVersion,
            agentName = (agent?.get("name") as? JsonPrimitive)?.contentOrNull,
            agentVersion = (agent?.get("version") as? JsonPrimitive)?.contentOrNull,
            capabilitiesJson = caps.toString().take(6000),
            authMethods = methods,
            rawResult = result.toString().take(8000),
            elapsedMs = elapsedMs,
            malformedLines = client.malformedLines,
            stderrTail = redact(transport.stderrTail()),
            rssKb = rssKb,
            probeText = probeText,
        )
    }

    private suspend fun requestNewSession(live: LiveEngine, retry: DiagRetry): AcpSessionDiag {
        val begin = System.nanoTime()
        val params = buildJsonObject {
            put("cwd", SandboxPaths.WORKSPACE)
            put("mcpServers", JsonArray(emptyList()))
        }
        val res = live.client.request("session/new", params, SESSION_TIMEOUT_MS)
        val elapsedMs = ((System.nanoTime() - begin) / 1_000_000L).coerceAtLeast(0L)
        val summary = AcpResultParser.parseSession(res)
        val modes = AcpResultParser.parseModes(res)
        val modelOpt = summary.option("model")
        val modeOpt = summary.option("mode")
        val modelValues = (modelOpt?.options?.map { it.first }.orEmpty() + listOfNotNull(modelOpt?.currentValue))
            .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val catalogIds = OpenCodeFreeModels.all.map { it.id }
        val present = catalogIds.filter { it in modelValues }
        val absent = catalogIds.filter { it !in modelValues }
        if (summary.sessionId.isNullOrBlank()) {
            throw DiagFailure("session/new returned no sessionId: ${res.toString().take(1000)}", retry)
        }
        return AcpSessionDiag(
            sessionId = summary.sessionId,
            elapsedMs = elapsedMs,
            configOptions = summary.options,
            modelOptionValues = modelValues,
            catalogPresent = present,
            catalogAbsent = absent,
            modesCurrent = modes?.first ?: modeOpt?.currentValue,
            modesAvailable = modes?.second ?: modeOpt?.options.orEmpty(),
            rawResult = res.toString().take(8000),
            malformedLines = live.client.malformedLines,
        )
    }

    /**
     * Gate B entry. B2 (custom provider) is a single prompt. B1 rotates through the live
     * free models from `session/new` configOptions until one returns real text; a 429 /
     * free-limit / auth failure on one model is not a B1 verdict. Each candidate runs on a
     * fresh engine whose config names that model (the proven B2 config path), so the model
     * OpenCode actually uses is never guessed from a stale catalog.
     */
    private suspend fun runPromptInternal(useCustom: Boolean) {
        if (useCustom) {
            val result = runSinglePrompt(useCustom = true)
            publishPromptResult(useCustom = true, result = result)
            return
        }
        // Discover the live model list first (session/new configOptions), starting from the
        // current/default engine config. Candidates come from that list only.
        val saved = loadProviderSafely()
        // A fresh discovery engine is started on purpose. Reusing whatever engine/session is
        // already live listed tidepool in the 1.0.12 report while that same report said
        // session/new did not serve it — the cached list was stale. Stopping first makes the
        // list come from an engine started for this run.
        stopEngineInternal()
        val discovery = ensureSessionFor(EngineConfig(OpenCodeFreeModels.DEFAULT_ID, saved), DiagRetry.PROMPT_FREE)
        val liveValues = discovery.session?.modelOptionValues.orEmpty()
        val candidates = freeModelRotationOrder(liveValues)
        if (candidates.isEmpty()) {
            throw DiagFailure(
                "session/new listed no opencode/*-free models to rotate through (live models: ${liveValues.joinToString(", ").ifEmpty { "none" }}).",
                DiagRetry.PROMPT_FREE,
            )
        }
        val attempts = mutableListOf<PromptAttemptDiag>()
        val skipped = mutableListOf<String>()
        var last: PromptDiagResult? = null
        for (candidate in candidates) {
            // Guard: every attempt must still be in the live list. The 1.0.12 report showed
            // tidepool tried while session/new did not serve it, so this check keeps one offline
            // id from ever burning a rotation slot.
            _state.update { it.copy(busyLabel = "Gate B1: trying $candidate (${attempts.size + 1}/${candidates.size})…") }
            val result = runSinglePrompt(useCustom = false, modelOverride = candidate)
            if (result.sessionId == null || !result.liveModels.contains(candidate)) {
                // The engine answered a different list than the one we rotated on. Never blame the
                // provider for that; record it and move on.
                skipped += candidate
                continue
            }
            attempts += PromptAttemptDiag(
                model = result.model,
                ok = result.ok,
                elapsedMs = result.elapsedMs,
                text = result.text,
                errorText = result.errorText,
                failureKind = result.failureKind,
            )
            last = result
            if (promptAttemptPassed(result.ok, result.text)) break
            if (!shouldRotateFreeModel(result)) break
        }
        val final = (last ?: throw DiagFailure(
            if (skipped.isNotEmpty()) {
                "Gate B1 rotation found no model in the live session/new list (skipped: ${skipped.joinToString(", ")})."
            } else {
                "Gate B1 rotation ran no model."
            },
            DiagRetry.PROMPT_FREE,
        )).copy(attempts = attempts.toList(), skippedModels = skipped.toList())
        publishPromptResult(useCustom = false, result = final)
    }

    private suspend fun publishPromptResult(useCustom: Boolean, result: PromptDiagResult) {
        val sizesNow = dirs.sizes()
        val processFailed = result.processFailed
        _state.update { st ->
            st.copy(
                freePrompt = if (useCustom) st.freePrompt else result,
                ownPrompt = if (useCustom) result else st.ownPrompt,
                sizes = sizesNow,
                error = if (processFailed) {
                    DiagError(
                        "Test prompt failed",
                        (result.errorText ?: "OpenCode process failed") + " · engine stopped; see Copy gate report for stderr tail.",
                        if (useCustom) DiagRetry.PROMPT_OWN else DiagRetry.PROMPT_FREE,
                    )
                } else st.error,
            )
        }
    }

    private suspend fun runSinglePrompt(useCustom: Boolean, modelOverride: String? = null): PromptDiagResult {
        val retry = if (useCustom) DiagRetry.PROMPT_OWN else DiagRetry.PROMPT_FREE
        val saved = loadProviderSafely()
        val custom = if (useCustom) {
            saved ?: throw DiagFailure(
                "No custom provider saved. Enter Base URL, Model ID and API key above, tap Save provider, then try again.",
                DiagRetry.PROMPT_OWN,
            )
        } else {
            saved
        }
        val model = if (useCustom) OpenCodeConfigWriter.customModelRef(custom!!.config.modelId)
            else modelOverride ?: OpenCodeFreeModels.DEFAULT_ID
        val config = EngineConfig(model, custom)
        val live = ensureSessionFor(config, retry)
        val sessionId = live.session?.sessionId
            ?: throw DiagFailure("No ACP session id. Run New session + list config options first.", retry)
        val client = live.client
        val beforeNotifications = client.notifications.size
        val beforePermission = client.permissionRequests
        val beforeMalformed = client.malformedLines
        val params = buildJsonObject {
            put("sessionId", sessionId)
            putJsonArray("prompt") {
                add(buildJsonObject {
                    put("type", "text")
                    put("text", PROMPT_TEXT)
                })
            }
        }
        val beginNs = System.nanoTime()
        var stopReason: String? = null
        var errorText: String? = null
        var failureKind = PromptFailureKind.NONE
        var processFailure: Throwable? = null
        val probeAvailable = AtomicBoolean(false)
        val rssMax = AtomicReference<Long?>(null)
        val rssLast = AtomicReference<Long?>(null)

        coroutineScope {
            val sampler = launch(Dispatchers.IO) {
                while (isActive && !client.closed) {
                    val snap = OpenCodeProcessProbe.snapshot()
                    if (snap.available) {
                        probeAvailable.set(true)
                        val rss = snap.openCodeRssKb ?: snap.treeRssKb
                        if (rss != null) {
                            rssLast.set(rss)
                            val prev = rssMax.get()
                            if (prev == null || rss > prev) rssMax.set(rss)
                        }
                    }
                    delay(250)
                }
            }
            try {
                val res = client.request("session/prompt", params, PROMPT_TIMEOUT_MS)
                stopReason = ((res as? JsonObject)?.get("stopReason") as? JsonPrimitive)?.contentOrNull
                if (stopReason.isNullOrBlank()) {
                    errorText = "session/prompt returned no stopReason: ${res.toString().take(1200)}"
                    failureKind = PromptFailureKind.ENGINE
                } else if (stopReason == "cancelled" || stopReason == "error") {
                    errorText = "session/prompt ended with stopReason=$stopReason"
                    failureKind = PromptFailureKind.ENGINE
                }
            } catch (e: AcpRemoteError) {
                errorText = e.message
                failureKind = classifyPromptFailure(e.message, e.dataJson)
            } catch (e: AcpTimeoutException) {
                errorText = e.message ?: "session/prompt timed out after ${PROMPT_TIMEOUT_MS} ms"
                failureKind = PromptFailureKind.ENGINE
                processFailure = e
            } catch (e: AcpProcessClosedException) {
                errorText = e.message ?: "OpenCode process closed its stdout"
                failureKind = PromptFailureKind.ENGINE
                processFailure = e
            } catch (e: CancellationException) {
                runCatching {
                    client.notify(
                        "session/cancel",
                        buildJsonObject {
                            put("sessionId", sessionId)
                        },
                    )
                }
                throw e
            } catch (e: Exception) {
                errorText = "${e.javaClass.simpleName}: ${e.message}"
                failureKind = PromptFailureKind.ENGINE
                processFailure = e
            } finally {
                sampler.cancel()
            }
        }
        val elapsedMs = ((System.nanoTime() - beginNs) / 1_000_000L).coerceAtLeast(0L)
        val updates = client.notifications.drop(beforeNotifications)
            .filter { n ->
                if (n.method != "session/update") return@filter false
                val sid = ((n.params as? JsonObject)?.get("sessionId") as? JsonPrimitive)?.contentOrNull
                sid == null || sid == sessionId
            }
        val text = buildString {
            for (u in updates) {
                val chunk = AcpResultParser.updateText(u.params)
                if (chunk.isNotEmpty()) append(chunk)
            }
        }.take(4000)
        val firstUpdateMs = updates.firstOrNull()?.let { ((it.atNs - beginNs) / 1_000_000L).coerceAtLeast(0L) }
        val ok = processFailure == null && stopReason != null && failureKind == PromptFailureKind.NONE
        val result = PromptDiagResult(
            gate = if (useCustom) "B2" else "B1",
            title = if (useCustom) "Custom provider" else "Free model",
            model = model,
            liveModels = live.session?.modelOptionValues.orEmpty(),
            ok = ok,
            stopReason = stopReason,
            elapsedMs = elapsedMs,
            firstUpdateMs = firstUpdateMs,
            updateCount = updates.size,
            text = redact(text),
            errorText = errorText?.let(::redact)?.take(3000),
            failureKind = failureKind,
            permissionRequestsCancelled = (client.permissionRequests - beforePermission).coerceAtLeast(0),
            malformedLines = (client.malformedLines - beforeMalformed).coerceAtLeast(0),
            sessionId = sessionId,
            rssProbeAvailable = probeAvailable.get(),
            rssMaxKb = rssMax.get(),
            rssLastKb = rssLast.get(),
            processFailed = processFailure != null,
        )
        ProviderStore.get(app).replies.record(model, when {
            !ok -> "Provider test failed"
            text.isBlank() -> "Empty reply"
            else -> null
        })
        if (processFailure != null) stopEngineInternal()
        return result
    }

    private suspend fun stopEngineInternal(): StopOutcome? {
        val live = engine ?: return null
        engine = null
        runCatching { live.client.close() }
        val outcome = withContext(Dispatchers.IO) {
            runCatching { live.transport.gracefulStop(graceMs = 4_000, killWaitMs = 2_500) }.getOrNull()
        }
        _state.update { it.copy(engineAlive = false, engineModel = null) }
        return outcome
    }

    // ---------- version one-shot ----------

    private suspend fun runOneShot(command: List<String>): VersionTestResult {
        val process = sandbox.openOpenCode(
            workspace = DIAG_WORKSPACE_WIRE,
            cwd = null,
            runtimeDir = dirs.runtimeDir(),
            configDir = dirs.config,
            dataDir = dirs.data,
            cacheDir = dirs.cache,
            command = command,
            environment = emptyMap(),
            timeoutSec = 20,
        )
        val transport = OpenCodeProcessTransport(process)
        val out = BoundedBytes(256 * 1024)
        val reader = thread(isDaemon = true, name = "mika-oc-version-stdout") {
            runCatching { pump(transport.input, out) }
        }
        val begin = System.nanoTime()
        val exit = transport.awaitExit(VERSION_TIMEOUT_MS + 5_000L)
        val timedOut = exit == null
        if (timedOut) transport.forceClose()
        runCatching { reader.join(1_500L) }
        if (reader.isAlive) runCatching { transport.input.close() }
        val elapsed = ((System.nanoTime() - begin) / 1_000_000L)
        val stderr = transport.stderrTail()
        transport.forceClose()
        return VersionTestResult(
            command = command.joinToString(" "),
            exitCode = exit,
            elapsedMs = elapsed,
            stdout = redact(out.text().trim()).take(8_000),
            stderrTail = redact(stderr).take(4_000),
            timedOut = timedOut,
        )
    }

    private fun pump(input: InputStream, sink: BoundedBytes) {
        val buf = ByteArray(4096)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) sink.append(buf, 0, n)
        }
    }

    /**
     * `/proc` listing in the same OpenCode jail, bounded and redacted like every other measurement.
     * Android denies a few `/proc` entries, which makes a bare `ls` exit 1 even though it printed the
     * visible names; the shell pipeline keeps those names and reports exit 0 when the listing ran.
     */
    private suspend fun runProcListing(): JailProcDiag {
        val command = listOf("/bin/sh", "-c", "/bin/ls -1 /proc 2>/dev/null || true")
        val result = runOneShot(command)
        val text = result.stdout.trim()
        return JailProcDiag(
            command = result.command,
            exitCode = result.exitCode,
            elapsedMs = result.elapsedMs,
            output = if (text.length > 6_000) text.take(6_000) + "\n... [truncated]" else text,
            stderrTail = result.stderrTail,
            timedOut = result.timedOut,
        )
    }

    // ---------- report ----------

    fun generateReport(): String {
        val st = _state.value
        val data = OpenCodeGateReportData(
            generatedAtMs = System.currentTimeMillis(),
            appVersion = BuildConfig.VERSION_NAME,
            gitHash = BuildConfig.GIT_HASH,
            device = DeviceProfiles.identity.let { id ->
                DeviceDiagInfo(
                    manufacturer = id.manufacturer,
                    model = id.model,
                    release = id.androidRelease,
                    sdk = id.sdk,
                    abi = id.abis.firstOrNull() ?: "unknown",
                )
            },
            runtimeChecked = st.runtimeChecked,
            verify = st.runtime,
            runtimeState = st.runtimeState,
            sizesBaseline = st.sizesBaseline,
            sizesAfterInstall = st.sizesAfterInstall,
            sizesAfterAcpStart = st.sizesAfterAcpStart,
            sizesCurrent = st.sizes,
            lastInstall = st.lastInstall,
            lastRemoval = st.lastRemoval,
            version = st.versionResult,
            handshake = st.handshake,
            rssAfterStartKb = st.rssAfterStartKb,
            rssAfterStartProbe = st.rssAfterStartProbe,
            session = st.session,
            idle = st.idle,
            freePrompt = st.freePrompt,
            ownPrompt = st.ownPrompt,
            stop = st.stop,
            providerConfigured = st.provider != null,
            providerBaseUrl = st.provider?.baseUrl,
            providerModelId = st.provider?.modelId,
            providerContextTokens = st.provider?.contextTokens,
            providerOutputTokens = st.provider?.outputTokens,
            procListing = st.procListing,
        )
        val report = OpenCodeGateReport.render(data, ::redact)
        _state.update { it.copy(report = report) }
        return report
    }

    /** Called when the diagnostic screen leaves composition: cancels work and stops any live OpenCode process. */
    fun dispose() {
        if (disposed) return
        disposed = true
        val live = engine
        engine = null
        scope.cancel()
        if (live != null) {
            thread(isDaemon = true, name = "mika-opencode-diag-dispose") {
                runCatching { live.client.close() }
                runCatching { live.transport.gracefulStop(graceMs = 3_000, killWaitMs = 2_000) }
            }
        }
    }

    companion object {
        fun create(context: Context): OpenCodeDiagController =
            OpenCodeDiagController(context.applicationContext)
    }
}
