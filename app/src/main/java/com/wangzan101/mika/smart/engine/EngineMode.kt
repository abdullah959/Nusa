package com.wangzan101.mika.smart.engine

import android.content.Context

/**
 * OpenCode is Nusa's main engine. There is no Smart on/off mode any more:
 * every chat turn goes to the engine first, and the native harness is only a
 * visible fallback when the engine cannot run. The user-visible choice is
 * [EngineMode.Plan] (read-only) versus [EngineMode.Code] (full tools).
 */
enum class EngineMode(val storageValue: String, val label: String) {
    Plan("plan", "Plan"),
    Code("code", "Build"),
    ;

    companion object {
        val DEFAULT = Code

        fun parse(raw: String?): EngineMode =
            entries.firstOrNull { it.storageValue == raw?.trim()?.lowercase() } ?: DEFAULT
    }
}

object EngineModeStore {
    const val PREFS = "engine_mode"
    const val KEY_MODE = "mode"

    fun get(context: Context): EngineMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return EngineMode.parse(prefs.getString(KEY_MODE, null))
    }

    fun set(context: Context, mode: EngineMode) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_MODE, mode.storageValue).apply()
    }
}

/** What a tool/permission request is trying to do, classified from ACP params. */
enum class EngineAction {
    Read,
    Edit,
    Execute,
    Phone,
    Network,
    Other,
}

enum class EngineDecision {
    /** Run it without asking (read-only work, or Code mode edit/execute the user opted into). */
    Allow,

    /** Refuse it in code; the model is told the mode forbids it. */
    Deny,
}

/**
 * Mode enforcement, in code rather than in the prompt.
 *
 * Plan: read-only. Edits, shell execution and phone actions are denied at the
 * ACP permission layer even if the model asks for them.
 * Code: edits and shell execution are allowed inside the jail; phone actions
 * stay denied until the phone MCP bridge exists (phone tasks fall back to the
 * native harness instead of pretending the engine can tap the screen).
 */
object EngineModePolicy {
    fun decide(mode: EngineMode, action: EngineAction): EngineDecision = when (mode) {
        EngineMode.Plan -> when (action) {
            EngineAction.Read, EngineAction.Network -> EngineDecision.Allow
            EngineAction.Edit, EngineAction.Execute, EngineAction.Phone, EngineAction.Other ->
                EngineDecision.Deny
        }
        EngineMode.Code -> when (action) {
            EngineAction.Phone -> EngineDecision.Deny
            EngineAction.Read, EngineAction.Edit, EngineAction.Execute,
            EngineAction.Network, EngineAction.Other -> EngineDecision.Allow
        }
    }

    /**
     * Classify an ACP `session/request_permission` payload. OpenCode sends a
     * toolCall with a `kind` (read/edit/delete/move/search/execute/think/fetch/
     * other) and a title; phone tools would arrive through the future bridge
     * with a `phone_` name. Unknown kinds are [EngineAction.Other], which Plan
     * denies — fail closed.
     */
    fun classify(kind: String?, title: String?): EngineAction {
        val k = kind?.trim()?.lowercase().orEmpty()
        val t = title?.trim()?.lowercase().orEmpty()
        if (t.startsWith("phone_") || t.startsWith("phone ") || k == "phone") return EngineAction.Phone
        return when (k) {
            "read", "search", "think" -> EngineAction.Read
            "edit", "delete", "move" -> EngineAction.Edit
            "execute" -> EngineAction.Execute
            "fetch" -> EngineAction.Network
            else -> when {
                t.contains("edit") || t.contains("write") || t.contains("patch") -> EngineAction.Edit
                t.contains("bash") || t.contains("shell") || t.contains("command") -> EngineAction.Execute
                t.contains("read") || t.contains("search") || t.contains("grep") -> EngineAction.Read
                t.contains("fetch") || t.contains("web") -> EngineAction.Network
                else -> EngineAction.Other
            }
        }
    }

    fun denyReason(mode: EngineMode, action: EngineAction): String = when {
        action == EngineAction.Phone ->
            "Phone actions are not available to the OpenCode engine yet; this task stays with Nusa's native phone tools."
        mode == EngineMode.Plan ->
            "Plan mode is read-only: edits, shell commands and phone actions are blocked. Switch to Code mode to make changes."
        else -> "This action is blocked in ${mode.label} mode."
    }
}
