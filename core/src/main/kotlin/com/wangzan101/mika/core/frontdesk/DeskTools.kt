package com.wangzan101.mika.core.frontdesk

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * 前台用哪一套工具:和用户本人说话时派单、补充、转达回答、取消、读一件任务的完整结果;在电话里替用户说话时只能请示主人。
 * 前台没有查询类工具:任务状态和相关记忆由代码每轮放进上下文(见 [DeskBackground]),要查资料、上网的派给后台。
 */
enum class DeskToolSet { User, Phone }

/** 前台的工具定义(名字、说明、参数的 JSON Schema),形状和实时语音协议的工具一致,[LlmBrain.toolSpec] 能直接转换。 */
object DeskTools {
    const val DISPATCH = "dispatch_task"
    const val ADD = "add_to_task"
    const val ANSWER = "answer_task"
    const val CANCEL = "cancel_task"
    const val READ_RESULT = "read_task_result"
    const val ASK_OWNER = "ask_owner"
    const val WEB_SEARCH = "web_search"
    const val WEB_FETCH = "web_fetch"
    const val MEMORY_SEARCH = "memory_search"
    const val PHONE_LIST_APPS = "phone_list_apps"
    const val MIKA_STATUS = "mika_status"
    const val SYSTEM_INFO = "system_info"

    /** 用户定的原文,逐字使用。 */
    private const val WORDS_DESCRIPTION = "用户说过的原话，逐字照抄，不要改写"

    /** 把一件已办完的任务的结果和它交给用户的文件一并交过去的参数(见 [DeskToolExecutor])。 */
    const val RESULT_OF = "result_of"
    private const val RESULT_OF_DESCRIPTION = "Optional. The task id of a finished task whose result this work needs " +
        "(to continue from it or act on it). Its result goes along as is, and the files it handed to the user (documents and " +
        "the like) are put into the new work's files; never paste them into words or note."

    /**
     * 派出去的任务实际能做的事。前台手上只有这几个工具,不写明的话模型会以为整个环境没有执行能力(#1131)。
     * 后台任务的工具随设置变,这里写的是每件任务都有的那些;提示词 `roles/front_desk.md` 里有同样的一段。
     */
    private const val WORK_CAN = "The work you start runs with far more tools than you have here: it operates apps " +
        "and the user's accounts on the phone, browses the web (search, read pages, download files), runs commands in " +
        "a Linux environment (shell, curl, Python, Node), reads, converts and writes files, and writes, runs and tests code."

    fun specs(set: DeskToolSet): List<JsonObject> = when (set) {
        DeskToolSet.User -> listOf(dispatch(), add(), answer(), cancel(), readResult(), webSearch(), webFetch(), memorySearch(), phoneListApps(), mikaStatus(), systemInfo())
        DeskToolSet.Phone -> listOf(askOwner())
    }

    private fun dispatch() = tool(
        DISPATCH,
        "Start doing something for the user. Use it for every request that needs anything done, never only talked about. " +
            "$WORK_CAN Not having a tool for it here never means it cannot be done: start it. " +
            "One message is one call, even when it asks for several things: the work gets the user's whole message " +
            "and does all of it. Never claim it is done until it reports finished.",
        required = listOf("words", "title"),
    ) {
        string("words", WORDS_DESCRIPTION)
        string("note", "Your own context for the task (what you understood, details agreed earlier). Kept apart from the user's words.")
        string("title", "A short label for the task, a few words, in the user's language: at most 24 characters if it has Chinese, Japanese or Korean, otherwise 60. Just the label, never a sentence or a reply.")
        string(RESULT_OF, RESULT_OF_DESCRIPTION)
    }

    private fun add() = tool(
        ADD,
        "Pass something more the user said to a task that is still running (an extra requirement or a correction).",
        required = listOf("task_id", "words"),
    ) {
        string("task_id", "The task id returned when the task was started.")
        string("words", WORDS_DESCRIPTION)
        string(RESULT_OF, RESULT_OF_DESCRIPTION)
    }

    private fun answer() = tool(
        ANSWER,
        "Answer the question a task is waiting on, with the user's reply. While a task is waiting on the user, " +
            "their next message is that reply, even when it reads like a new request; use this, not dispatch_task.",
        required = listOf("task_id", "words"),
    ) {
        string("task_id", "The task id of the task that asked.")
        string("words", WORDS_DESCRIPTION)
    }

    private fun cancel() = tool(
        CANCEL,
        "Stop a task, only when the user asks to stop it in what they just said.",
        required = listOf("task_id", "words"),
    ) {
        string("task_id", "The task id of the task to stop.")
        string("words", WORDS_DESCRIPTION)
    }

    private fun readResult() = tool(
        READ_RESULT,
        "Read a finished task's whole result together with the files it handed to the user: text documents come in full, " +
            "other files by name. Use it when the user asks about details that are not in what you see.",
        required = listOf("task_id"),
    ) {
        string("task_id", "The task id of the finished task.")
    }

    private fun webSearch() = tool(
        WEB_SEARCH,
        "Search the web directly, here in this conversation, and get results back at once. Read-only. " +
            "Use it for a quick lookup you can answer from the results; dispatch_task is for work that " +
            "changes something, operates the phone, or needs many steps. When several independent " +
            "lookups are needed and none depends on another's result, call them together in one reply " +
            "instead of one after another; how many to batch is your call.",
        required = listOf("query"),
    ) {
        string("query", "Words to search for.")
        string("count", "Optional result count as a number, 1-10 (default 5).")
    }

    private fun webFetch() = tool(
        WEB_FETCH,
        "Read one web page as text directly, here in this conversation, without opening a browser. " +
            "Read-only. Use it when the user gives a link or a search result needs reading; several " +
            "independent pages can be read together in one reply. Long pages come back in parts: " +
            "call again with the nextOffset given.",
        required = listOf("url"),
    ) {
        string("url", "The page address, starting with http:// or https://.")
        string("offset", "Optional character offset to read on from, as a number (default 0).")
    }

    private fun memorySearch() = tool(
        MEMORY_SEARCH,
        "Search what is saved about the user directly, here in this conversation. Read-only. " +
            "Use it when the answer may be in saved memory and it is not already in front of you.",
        required = listOf("query"),
    ) {
        string("query", "Words to search saved memory for.")
    }

    private fun phoneListApps() = tool(
        PHONE_LIST_APPS,
        "List the apps installed on the user's phone directly, here in this conversation. Read-only. " +
            "Use it for a quick check of what is installed; the result starts with count, the exact number matched — use that number, never count the list yourself. Opening or operating an app is dispatch_task work. " +
            "Several independent reads can be called together in one reply; how many is your call.",
        required = emptyList(),
    ) {
        string("query", "Optional words to filter app names/packages by; empty lists all.")
        string("count_only", "Optional: \"true\" when only how many apps there are is needed; returns count with no list.")
    }

    private fun mikaStatus() = tool(
        MIKA_STATUS,
        "Read your own status directly, here in this conversation (version, model, accessibility, " +
            "sandbox, running work). Read-only. Use it when the user asks how you are set up or whether " +
            "something is on, instead of dispatching a task just to look.",
        required = emptyList(),
    ) {}

    private fun systemInfo() = tool(
        SYSTEM_INFO,
        "Read the phone's live system state directly, here in this conversation: battery level and " +
            "charging, power saving, screen on or off, network type (wifi, cellular, ethernet, vpn), " +
            "whether the connection is metered, uptime, and total/available RAM and storage. Read-only, " +
            "no personal data. Use it for quick questions about the phone itself instead of dispatching a task.",
        required = emptyList(),
    ) {}

    private fun askOwner() = tool(
        ASK_OWNER,
        "Ask the phone's owner a question when you are not sure what to say on their behalf; wait for the answer before committing to anything.",
        required = listOf("question"),
    ) {
        string("question", "The question for the owner, short and self-contained.")
    }

    private fun tool(name: String, description: String, required: List<String>, properties: JsonObjectBuilder.() -> Unit) =
        buildJsonObject {
            put("type", "function")
            put("name", name)
            put("description", description)
            putJsonObject("parameters") {
                put("type", "object")
                putJsonObject("properties", properties)
                put("required", JsonArray(required.map { JsonPrimitive(it) }))
                put("additionalProperties", false)
            }
        }

    private fun JsonObjectBuilder.string(name: String, description: String) {
        putJsonObject(name) {
            put("type", "string")
            put("description", description)
        }
    }
}
