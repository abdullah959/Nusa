package com.wangzan101.mika.smart.engine

import com.wangzan101.mika.smart.diag.AcpNotification
import com.wangzan101.mika.smart.diag.AcpResultParser
import com.wangzan101.mika.smart.diag.AcpSessionSummary
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

class EngineUnavailable(message: String, internal val freeAlternative: String? = null) : Exception(message)

internal const val PROMPT_TIMEOUT_MS = 600_000L

internal fun canFallback(mode: EngineMode, replied: Boolean, tools: Int) =
    mode == EngineMode.Code && !replied && tools == 0

internal fun temporaryConversationIsPersistent() = false

internal fun engineInstructions(skills: Map<String, ByteArray>): String = buildString {
    appendLine("# Nusa engine instructions")
    appendLine("Reply helpfully in the user's language. Give a clear, polished answer with useful structure and restrained emphasis.")
    appendLine("Use native file read, search, and glob tools before shell. Combine related shell work into one clear command when practical.")
    appendLine("Do not repeat database or environment probes. If token or session usage is absent from engine state, say it is unknown.")
    appendLine("Phone actions are unavailable to this engine. Never claim to have performed them.")
    appendLine("Active skills are synchronized into this config directory. Their contents are the source of skill instructions.")
    appendLine("Active skill files: ${skills.keys.count { it.substringAfter('/') == "SKILL.md" }}")
}

internal fun writeEngineInstructions(home: File, skills: Map<String, ByteArray>) {
    val file = File(home, "AGENTS.md")
    val contents = engineInstructions(skills)
    if (!file.isFile || file.readText() != contents) {
        file.parentFile?.mkdirs()
        file.writeText(contents)
    }
}

/** One consumer owns all callbacks, including the last chunk and updates before an RPC error. */
internal suspend fun <T> streamTurn(
    request: suspend ((AcpNotification) -> Unit) -> T,
    consume: suspend (AcpNotification) -> Unit,
): T = coroutineScope {
    val updates = Channel<AcpNotification>(Channel.UNLIMITED)
    val consumer = launch { for (note in updates) consume(note) }
    try {
        request { updates.trySend(it) }
    } finally {
        updates.close()
        consumer.join()
    }
}

internal fun logEngineTurn(phase: String, model: String, mode: EngineMode, session: String,
    firstMs: Long?, elapsedMs: Long, tools: Int, error: String?) {
    // No RPC payloads, command titles, prompts, stdout, stderr or exception bodies.
    com.wangzan101.mika.diag.MikaLog.w("Engine", "turn phase=$phase model=$model mode=$mode session=$session " +
        "firstMs=$firstMs ms=$elapsedMs tools=$tools error=" + (error ?: "none"))
}

internal fun turnFailure(stop: String?, replied: Boolean): String? = when {
    stop == "cancelled" -> "Engine cancelled the request."
    stop == "refusal" -> "Model declined the request."
    stop == "max_turn_requests" -> "Engine reached the tool request limit."
    stop == "max_tokens" -> "Model reached its output limit."
    stop != "end_turn" -> "Engine did not finish the request."
    !replied -> "Engine finished without a text reply. Check tool steps and model limits."
    else -> null
}

/** Only clear the generated subtree, with the process stopped. Never follow guest links. */
@Synchronized
internal fun syncSkills(home: File, skills: Map<String, ByteArray>) {
    try {
        for (path in skills.keys) {
            val parts = path.split('/')
            require(parts.size >= 2 && parts.first().matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]*")))
            require(parts.none { it.isBlank() || it == "." || it == ".." || '\\' in it })
        }
        home.mkdirs()
        check(Files.isDirectory(home.toPath(), NOFOLLOW_LINKS))
        val root = home.resolve("skills").toPath()
        if (Files.exists(root, NOFOLLOW_LINKS)) {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
        Files.createDirectory(root)
        for ((path, bytes) in skills) {
            val target = root.resolve(path)
            Files.createDirectories(target.parent)
            Files.write(target, bytes, java.nio.file.StandardOpenOption.CREATE_NEW)
        }
    } catch (_: Exception) {
        throw EngineUnavailable("Could not sync skills to OpenCode")
    }
}

/** Clear phone-task requests stay on the native harness until the phone bridge exists. */
object PhoneTaskHint {
    private val action = Regex(
        """^(?:please |can you |could you )?(?:call [ +]?[0-9][0-9 ()-]{2,}$|""" +
            """open (?:facebook|whatsapp|youtube|messenger|telegram|the app)\b|launch (?:the app|whatsapp|facebook)\b|""" +
            """send (?:sms|a message to)\b|take a screenshot\b|(?:show|check|read) (?:my|facebook) feed\b|""" +
            """scroll (?:up|down|left|right)\b|tap (?:on )?[^ ]+|phone e |app kholo|facebook kholo|whatsapp kholo|call dao|sms pathao)""",
    )
    private val coding = Regex("""\b(?:code|kotlin|compose|handler|listener|function|callback|bug|implement|refactor|test|component|css|javascript)\b""")

    fun isPhoneTask(text: String): Boolean {
        val request = text.trim().lowercase()
        return action.containsMatchIn(request) && !coding.containsMatchIn(request)
    }
}

internal class EngineSelectionError(message: String) : Exception(message)

/** Each option change returns the options for the new model, including its own effort levels. */
internal suspend fun AcpSessionSummary.selectOption(
    key: String,
    value: String,
    request: suspend (String, JsonElement) -> JsonElement,
): AcpSessionSummary {
    val option = option(key) ?: return this
    if (option.currentValue == value) return this
    if (option.options.none { it.first == value }) throw EngineSelectionError("Selected $key unavailable")
    val response = request("session/set_config_option", buildJsonObject {
        put("sessionId", requireNotNull(sessionId))
        put("configId", key)
        put("value", value)
    })
    val updated = AcpResultParser.parseSession(response)
    if (updated.option(key)?.currentValue != value) throw EngineSelectionError("Engine did not confirm $key")
    return updated.copy(sessionId = sessionId)
}

internal fun reportedHttpStatus(error: com.wangzan101.mika.smart.diag.AcpRemoteError): Int? {
    val data = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(error.dataJson.orEmpty())
        as? kotlinx.serialization.json.JsonObject }.getOrNull()
    return sequenceOf("httpStatus", "statusCode").mapNotNull { key ->
        (data?.get(key) as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()
    }.firstOrNull { it in 400..599 } ?: Regex("""(?i)\bHTTP(?:/\d(?:\.\d)?)?\s+([45]\d{2})\b""")
        .find(error.rpcMessage)?.groupValues?.get(1)?.toIntOrNull()
}
