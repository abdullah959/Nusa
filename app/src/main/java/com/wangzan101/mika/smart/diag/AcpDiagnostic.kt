package com.wangzan101.mika.smart.diag

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class AcpProcessClosedException(message: String, cause: Throwable? = null) : Exception(message, cause)
class AcpTimeoutException(val method: String, val timeoutMs: Long) : Exception("ACP $method timed out after $timeoutMs ms")
class AcpRemoteError(
    val method: String?,
    val code: Int,
    val rpcMessage: String,
    val dataJson: String?,
) : Exception(buildString {
    append(method ?: "request")
    append(" failed (JSON-RPC ")
    append(code)
    append("): ")
    append(rpcMessage)
    if (!dataJson.isNullOrBlank() && dataJson != "null") {
        append(" · data=")
        append(dataJson)
    }
})

data class AcpNotification(val method: String, val params: JsonElement?, val atNs: Long = System.nanoTime())

/**
 * Newline-delimited JSON line decoder. Handles chunks split at arbitrary byte boundaries, ignores
 * empty lines, strips CRLF, and reports lines larger than [maxLineBytes] instead of buffering forever.
 */
class NdjsonLineDecoder(
    private val maxLineBytes: Int = 4 * 1024 * 1024,
    private val onLine: (String) -> Unit,
    private val onOversize: (Int) -> Unit = {},
) {
    private val buf = ByteArrayOutputStream()
    private var discarding = false
    private var discardedBytes = 0

    fun feed(bytes: ByteArray, off: Int = 0, len: Int = bytes.size) {
        var i = off
        val end = off + len
        while (i < end) {
            val b = bytes[i++].toInt() and 0xff
            if (b == '\n'.code) {
                if (discarding) {
                    val dropped = discardedBytes + 1
                    discarding = false
                    discardedBytes = 0
                    onOversize(dropped)
                } else {
                    emit()
                }
            } else if (discarding) {
                discardedBytes++
            } else if (buf.size() >= maxLineBytes) {
                discardedBytes = buf.size() + 1
                buf.reset()
                discarding = true
            } else {
                buf.write(b)
            }
        }
    }

    fun finish() {
        if (discarding) {
            val dropped = discardedBytes
            discarding = false
            discardedBytes = 0
            onOversize(dropped)
        } else if (buf.size() > 0) {
            emit()
        }
    }

    private fun emit() {
        var line = buf.toString(Charsets.UTF_8.name())
        buf.reset()
        if (line.endsWith("\r")) line = line.dropLast(1)
        if (line.isNotEmpty()) onLine(line)
    }
}

/**
 * Minimal ACP (Agent Client Protocol) NDJSON client used only by the WP2 diagnostic screen.
 * It is not the full WP3 client: just JSON-RPC request/response, session/update notifications
 * collection, initialize/session/new/session/prompt/resume calls, cancel notification, and
 * cancelling any unexpected permission request.
 */
class AcpDiagnosticClient(
    private val input: InputStream,
    private val output: OutputStream,
    private val exitCode: () -> Int? = { null },
    private val stderrTail: () -> String = { "" },
    private val maxLineBytes: Int = 4 * 1024 * 1024,
    /** Live session/update listener for the engine chat path; diagnostics leave it null. */
    @Volatile var onNotification: ((AcpNotification) -> Unit)? = null,
    /**
     * Permission decider for the engine chat path: given ACP params, return true to allow once,
     * false to reject. Null keeps the diagnostic behaviour (cancel every request).
     */
    @Volatile var permissionDecider: ((JsonElement?) -> Boolean)? = null,
    /** Chat engine streams via [onNotification] and does not retain every update. */
    private val retainNotifications: Boolean = true,
) : Closeable {
    private val writeLock = Any()
    private val pendingLock = Any()
    private val nextId = AtomicLong(1)
    private val pending = HashMap<Long, CompletableDeferred<JsonElement>>()
    private val pendingMethods = HashMap<Long, String>()
    private val notificationsList = CopyOnWriteArrayList<AcpNotification>()

    @Volatile var closed: Boolean = false
        private set
    @Volatile var malformedLines: Int = 0
        private set
    @Volatile var lastMalformedLine: String? = null
        private set
    @Volatile var permissionRequests: Int = 0
        private set
    @Volatile var unsupportedRequests: Int = 0
        private set

    private val decoder = NdjsonLineDecoder(maxLineBytes, ::onLine, { dropped ->
        malformedLines++
        if (lastMalformedLine == null) lastMalformedLine = "oversized stdout line ($dropped bytes)"
    })

    private val reader = thread(isDaemon = true, name = "mika-acp-stdout") { readLoop() }

    val notifications: List<AcpNotification> get() = notificationsList.toList()

    private fun readLoop() {
        try {
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 0) decoder.feed(buf, 0, n)
            }
        } catch (_: IOException) {
        } finally {
            runCatching { decoder.finish() }
            closed = true
            val e = AcpProcessClosedException(closedMessage())
            synchronized(pendingLock) {
                pending.values.forEach { it.completeExceptionally(e) }
                pending.clear()
                pendingMethods.clear()
            }
            runCatching { input.close() }
        }
    }

    private fun closedMessage(): String {
        val code = exitCode()
        val tail = stderrTail().trim()
        return buildString {
            append("ACP process closed its stdout")
            if (code != null) append(" (exit code $code)")
            if (tail.isNotEmpty()) {
                append(" · stderr tail: ")
                append(tail.takeLast(2000))
            }
        }
    }

    private fun markMalformed(line: String) {
        malformedLines++
        if (lastMalformedLine == null) lastMalformedLine = line.take(200)
    }

    private fun onLine(line: String) {
        val element = try {
            Json.parseToJsonElement(line)
        } catch (_: Exception) {
            markMalformed(line)
            return
        }
        val obj = element as? JsonObject ?: run { markMalformed(line); return }
        val method = obj["method"]?.safeString()
        val idEl = obj["id"]
        when {
            method != null && idEl != null && idEl !is JsonNull -> handleAgentRequest(idEl, method, obj["params"])
            method != null -> {
                val note = AcpNotification(method, obj["params"])
                if (retainNotifications) notificationsList += note
                runCatching { onNotification?.invoke(note) }
            }
            idEl != null && idEl !is JsonNull -> handleResponse(idEl, obj)
            else -> markMalformed(line)
        }
    }

    private fun handleResponse(idEl: JsonElement, obj: JsonObject) {
        val id = idEl.jsonPrimitive.longOrNull ?: run { markMalformed(idEl.toString()); return }
        val deferred = synchronized(pendingLock) { pending.remove(id) }
        val method = synchronized(pendingLock) { pendingMethods.remove(id) }
        if (deferred == null) return
        val err = obj["error"]
        if (err != null && err !is JsonNull) {
            val eo = err as? JsonObject
            val code = eo?.get("code")?.jsonPrimitive?.intOrNull ?: -1
            val msg = eo?.get("message")?.safeString() ?: err.toString()
            val data = eo?.get("data")?.takeIf { it !is JsonNull }?.toString()
            deferred.completeExceptionally(AcpRemoteError(method, code, msg, data))
        } else {
            deferred.complete(obj["result"] ?: JsonNull)
        }
    }

    private fun handleAgentRequest(id: JsonElement, method: String, params: JsonElement?) {
        if (method == "session/request_permission") {
            permissionRequests++
            val decider = permissionDecider
            if (decider == null) {
                // Diagnostic prompts are text-only and do not implement interactive approvals yet.
                sendRaw(buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    putJsonObject("result") {
                        putJsonObject("outcome") { put("outcome", "cancelled") }
                    }
                }.toString())
                return
            }
            val allow = runCatching { decider(params) }.getOrDefault(false)
            val options = (params as? JsonObject)?.get("options") as? JsonArray
            val wanted = if (allow) "allow_once" else "reject_once"
            val optionId = options?.firstNotNullOfOrNull { el ->
                val o = el as? JsonObject ?: return@firstNotNullOfOrNull null
                val kind = (o["kind"] as? JsonPrimitive)?.contentOrNull
                if (kind == wanted) (o["optionId"] as? JsonPrimitive)?.contentOrNull else null
            }
            sendRaw(buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                putJsonObject("result") {
                    putJsonObject("outcome") {
                        if (optionId != null) {
                            put("outcome", "selected")
                            put("optionId", optionId)
                        } else {
                            put("outcome", "cancelled")
                        }
                    }
                }
            }.toString())
        } else {
            unsupportedRequests++
            sendRaw(buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                putJsonObject("error") {
                    put("code", -32601)
                    put("message", "Nusa diagnostic client does not implement $method")
                }
            }.toString())
        }
    }

    private fun sendRaw(line: String) {
        synchronized(writeLock) {
            if (closed) throw AcpProcessClosedException(closedMessage())
            try {
                output.write(line.toByteArray(Charsets.UTF_8))
                output.write('\n'.code)
                output.flush()
            } catch (e: IOException) {
                throw AcpProcessClosedException("Could not write to ACP process: ${e.message}", e)
            }
        }
    }

    suspend fun request(method: String, params: JsonElement?, timeoutMs: Long): JsonElement {
        if (closed) throw AcpProcessClosedException(closedMessage())
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement>()
        synchronized(pendingLock) {
            pending[id] = deferred
            pendingMethods[id] = method
        }
        try {
            sendRaw(buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                if (params != null) put("params", params)
            }.toString())
            return try {
                withTimeout(timeoutMs) { deferred.await() }
            } catch (_: TimeoutCancellationException) {
                throw AcpTimeoutException(method, timeoutMs)
            }
        } finally {
            synchronized(pendingLock) {
                pending.remove(id)
                pendingMethods.remove(id)
            }
        }
    }

    fun notify(method: String, params: JsonElement?) {
        sendRaw(buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            if (params != null) put("params", params)
        }.toString())
    }

    override fun close() {
        runCatching { output.close() }
        closed = true
    }
}

private fun JsonElement.safeString(): String? = runCatching { jsonPrimitive.contentOrNull }.getOrNull()

/** Parsed ACP session config option (model, mode, effort, ...). */
data class AcpConfigOption(
    val id: String,
    val name: String,
    val currentValue: String?,
    val options: List<Pair<String, String>>, // value to display name
)

data class AcpSessionSummary(
    val sessionId: String?,
    val options: List<AcpConfigOption>,
    val raw: String,
) {
    fun option(id: String): AcpConfigOption? = options.firstOrNull { it.id == id }
}

object AcpResultParser {
    fun parseSession(result: JsonElement): AcpSessionSummary {
        val obj = result as? JsonObject
        val sessionId = (obj?.get("sessionId") as? JsonPrimitive)?.contentOrNull
        val options = mutableListOf<AcpConfigOption>()
        val arr = obj?.get("configOptions") as? JsonArray
        if (arr != null) {
            for (el in arr) {
                val o = el as? JsonObject ?: continue
                val id = (o["id"] as? JsonPrimitive)?.contentOrNull ?: continue
                val name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: id
                val current = (o["currentValue"] as? JsonPrimitive)?.contentOrNull
                val opts = mutableListOf<Pair<String, String>>()
                val optionArr = o["options"] as? JsonArray
                fun readOptions(entries: JsonArray) {
                    for (entry in entries) {
                        val opt = entry as? JsonObject ?: continue
                        val group = opt["options"] as? JsonArray
                        if (group != null) {
                            readOptions(group)
                            continue
                        }
                        val value = (opt["value"] as? JsonPrimitive)?.contentOrNull ?: continue
                        opts += value to ((opt["name"] as? JsonPrimitive)?.contentOrNull ?: value)
                    }
                }
                optionArr?.let(::readOptions)
                // modes may appear as a legacy `modes` object, not configOptions; parsed separately by controller if needed.
                options += AcpConfigOption(id, name, current, opts)
            }
        }
        return AcpSessionSummary(sessionId, options, result.toString())
    }

    /** Reads legacy `modes` (`currentModeId`, `availableModes`) when present next to configOptions. */
    fun parseModes(result: JsonElement): Pair<String?, List<Pair<String, String>>>? {
        val modes = (result as? JsonObject)?.get("modes") as? JsonObject ?: return null
        val current = (modes["currentModeId"] as? JsonPrimitive)?.contentOrNull
        val list = mutableListOf<Pair<String, String>>()
        val available = modes["availableModes"] as? JsonArray
        if (available != null) {
            for (el in available) {
                val o = el as? JsonObject ?: continue
                val id = (o["id"] as? JsonPrimitive)?.contentOrNull ?: continue
                val name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: id
                list += id to name
            }
        }
        return current to list
    }

    fun updateType(params: JsonElement?): String? {
        val update = (params as? JsonObject)?.get("update") as? JsonObject ?: return null
        return (update["sessionUpdate"] as? JsonPrimitive)?.contentOrNull
    }

    fun updateText(params: JsonElement?): String {
        val update = (params as? JsonObject)?.get("update") as? JsonObject ?: return ""
        // ACP session/update kinds: only agent_message_chunk is the model's reply text.
        // user_message_chunk echoes our prompt and agent_thought_chunk is reasoning; counting
        // either would fake a real reply (Gate B passes on real text only).
        val kind = (update["sessionUpdate"] as? JsonPrimitive)?.contentOrNull
        if (kind != "agent_message_chunk") return ""
        val content = update["content"] as? JsonObject ?: return ""
        val type = (content["type"] as? JsonPrimitive)?.contentOrNull
        if (type != null && type != "text") return ""
        return (content["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    }
}
