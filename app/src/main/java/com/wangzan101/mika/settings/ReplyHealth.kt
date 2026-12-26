package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.*
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.diag.MikaLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Never persist exception messages, prompts, request data or credentials. */
data class ReplyHealth(val at: Long, val failure: String?, val replies: Long) {
    fun label() = failure?.let { "Failed: $it" }
        ?: "Connected · replied "+ DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(at))
}

internal fun nativeReplyPrefix(provider: String) = "native:$provider:"
internal fun nativeReplyId(provider: String, model: String) = nativeReplyPrefix(provider) + model

private val httpStatus = Regex("""(?i)\b(?:HTTP(?:/\d(?:\.\d)?)?|status(?: code)?)(?:\s*[:=]\s*|\s+)(401|403|429)\b""")

internal fun replyFailure(e: Throwable): String = when (e) {
    is ModelError.Auth -> "Authentication rejected"
    is ModelError.RateLimited -> "Rate limited"
    is ModelError.QuotaExceeded -> "Quota exhausted"
    is ModelError.ContextTooLong -> "Context too long"
    is java.net.SocketTimeoutException -> "Request timed out"
    else -> when (httpStatus.find(e.message.orEmpty())?.groupValues?.get(1)) {
        "401", "403" -> "Authentication rejected"
        "429" -> "Rate limited"
        else -> if (e.message.orEmpty().contains("timed out", true)) "Request timed out" else "Model request failed"
    }
}

internal class ReplyLedger(private val file: File) {
    val records = MutableStateFlow(runCatching {
        Json.parseToJsonElement(file.readText()).jsonObject.mapValues { (_, item) ->
            val row = item.jsonObject
            ReplyHealth(row.getValue("at").jsonPrimitive.long, row["failure"]?.jsonPrimitive?.contentOrNull,
                row.getValue("replies").jsonPrimitive.long)
        }
    }.getOrDefault(emptyMap()))

    @Synchronized fun record(id: String, failure: String?) {
        if (id.isBlank()) return
        val count = (records.value[id]?.replies ?: 0L) + if (failure == null) 1 else 0
        save(records.value + (id to ReplyHealth(System.currentTimeMillis(), failure, count)))
    }

    @Synchronized fun clear(id: String) {
        val prefix = nativeReplyPrefix(id)
        save(records.value.filterKeys { it != id && !it.startsWith(prefix) })
    }

    private fun save(next: Map<String, ReplyHealth>) {
        records.value = next
        runCatching {
            AtomicFiles.write(file, buildJsonObject {
                for ((id, result) in next) putJsonObject(id) {
                    put("at", result.at)
                    put("replies", result.replies)
                    result.failure?.let { put("failure", it) }
                }
            }.toString(), durable = false)
        }.onFailure { MikaLog.w("ReplyHealth", "Could not persist reply status") }
    }
}

internal fun ChatModel.trackReplies(report: (String?) -> Unit): ChatModel {
    val model = this
    suspend fun track(call: suspend () -> ModelReply): ModelReply {
        val result = try { call() } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = replyFailure(e)
            MikaLog.w("NativeModel", "reply failed reason=$reason")
            report(reason)
            throw e
        }
        report(if (result.parts.any { it is Part.Text && it.text.isNotBlank() || it is Part.ToolCall }) null else "Empty reply")
        return result
    }
    val tracked = object : ChatModel by model {
        override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>) =
            track { model.complete(system, messages, tools) }
    }
    if (model !is StreamingChatModel) return tracked
    return object : StreamingChatModel, ChatModel by tracked {
        override suspend fun completeStreaming(system: String, messages: List<Message>, tools: List<ToolSpec>, onText: (String) -> Unit) =
            track { model.completeStreaming(system, messages, tools, onText) }
    }
}
