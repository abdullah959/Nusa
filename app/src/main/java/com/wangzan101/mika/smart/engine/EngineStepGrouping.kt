package com.wangzan101.mika.smart.engine

import com.wangzan101.mika.core.agent.EngineStep

internal enum class EngineWorkPhase { Edit, Run, Explore, Other, Standalone }
internal data class EngineWorkGroup(val phase: EngineWorkPhase, val steps: List<EngineStep>)

internal object EngineStepGrouping {
    private fun name(step: EngineStep) = (step.toolName ?: step.kind ?: step.title).lowercase()
        .replace('_', ' ').replace('-', ' ')

    private fun isWeb(step: EngineStep) = name(step).startsWith("web") || name(step) == "fetch"
    private fun isAgent(step: EngineStep) = name(step).let { it == "task" || it == "agent task" || it == "subagent" }

    fun phase(step: EngineStep): EngineWorkPhase {
        val name = name(step)
        return when {
            name.startsWith("mcp") || name.startsWith("background") || name in setOf("question", "notice", "native route") -> EngineWorkPhase.Standalone
            name.substringBefore(' ') in setOf("edit", "write", "patch", "create", "delete", "apply", "str") -> EngineWorkPhase.Edit
            name.substringBefore(' ') in setOf("shell", "bash", "terminal", "command", "execute", "run") -> EngineWorkPhase.Run
            isWeb(step) || name.substringBefore(' ') in setOf("read", "grep", "glob", "search", "find", "skill") -> EngineWorkPhase.Explore
            else -> EngineWorkPhase.Other
        }
    }

    fun groups(steps: List<EngineStep>): List<EngineWorkGroup> {
        val phases = steps.map(::phase).toMutableList()
        fun neighbor(index: Int) = phases.getOrNull(index)?.takeIf { it == EngineWorkPhase.Edit || it == EngineWorkPhase.Run }
        var i = 0
        while (i < steps.size) {
            val phase = phases[i]
            var end = i + 1
            while (end < steps.size && phases[end] == phase) end++
            if (phase == EngineWorkPhase.Other || (phase == EngineWorkPhase.Explore && end - i <= 5)) {
                val target = neighbor(i - 1) ?: neighbor(end)
                if (target != null) for (j in i until end) phases[j] = target
            }
            i = end
        }
        val groups = mutableListOf<EngineWorkGroup>()
        var start = 0
        while (start < steps.size) {
            val phase = phases[start]
            var end = start + 1
            while (phase != EngineWorkPhase.Standalone && end < steps.size && phases[end] == phase) end++
            groups += EngineWorkGroup(phase, steps.subList(start, end))
            start = end
        }
        return groups
    }

    fun summary(steps: List<EngineStep>, live: Boolean): String {
        if (live) return "Working…"
        if (steps.isEmpty()) return "Thinking"
        val edits = steps.filter { phase(it) == EngineWorkPhase.Edit }
        val labels = buildList {
            if (edits.isNotEmpty()) {
                val paths = edits.mapNotNull { it.detail?.trim()?.takeIf(String::isNotEmpty) }.distinct()
                val count = paths.size + edits.count { it.detail.isNullOrBlank() }
                val delta = if (edits.all { it.addedFiles != null && it.removedFiles != null }) {
                    " +${edits.sumOf { it.addedFiles ?: 0 }} −${edits.sumOf { it.removedFiles ?: 0 }}"
                } else ""
                add("Changed $count file${if (count == 1) "" else "s"}$delta")
            }
            val runs = steps.count { phase(it) == EngineWorkPhase.Run }
            if (runs > 0) add("Ran $runs command${if (runs == 1) "" else "s"}")
            val agents = steps.count(::isAgent)
            if (agents > 0) add("Used $agents subagent${if (agents == 1) "" else "s"}")
            if (steps.any { phase(it) == EngineWorkPhase.Explore && !isWeb(it) }) add("Explored codebase")
            if (steps.any(::isWeb)) add("Researched")
            if (isEmpty()) add("${steps.size} step${if (steps.size == 1) "" else "s"}")
            if (steps.size > 6) add("${steps.size - 6} folded")
        }
        return "Worked · " + labels.joinToString(" · ")
    }

    fun displayName(step: EngineStep): String = when {
        isAgent(step) -> "Agent Task"
        isWeb(step) -> "Web Search"
        phase(step) == EngineWorkPhase.Run -> "Shell"
        phase(step) == EngineWorkPhase.Edit -> "Edit File"
        name(step).substringBefore(' ') in setOf("glob", "find") -> "Find Files"
        name(step).substringBefore(' ') in setOf("grep", "search") -> "Search Files"
        name(step).startsWith("read") -> "Read File"
        else -> step.title
    }
}

internal fun mergeEngineStep(previous: EngineStep?, update: EngineStep): EngineStep {
    if (previous == null) return update
    return update.copy(
        title = update.title.takeUnless { it == "Tool" } ?: previous.title,
        subtitle = update.subtitle ?: previous.subtitle,
        failed = if (update.subtitle == null) previous.failed else update.failed,
        kind = update.kind ?: previous.kind,
        toolName = update.toolName ?: previous.toolName,
        detail = update.detail ?: previous.detail,
        startedAtMs = previous.startedAtMs ?: update.startedAtMs,
        endedAtMs = update.endedAtMs ?: previous.endedAtMs,
        outputPreview = update.outputPreview?.takeIf { it.isNotBlank() } ?: previous.outputPreview,
        addedFiles = update.addedFiles ?: previous.addedFiles,
        removedFiles = update.removedFiles ?: previous.removedFiles,
    )
}
