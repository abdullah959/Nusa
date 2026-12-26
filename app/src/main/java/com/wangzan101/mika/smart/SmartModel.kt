package com.wangzan101.mika.smart

import android.content.Context

/** Where Smart mode gets the model it hands to OpenCode. */
enum class SmartModelSource(val storageValue: String) {
    /** OpenCode's own built-in provider; the free models need no API key. */
    OpenCodeFree("opencode_free"),

    /** Use the same Nusa main model (global or this chat's override) and its provider key. */
    ChatMain("chat_main"),
    ;

    companion object {
        val DEFAULT = OpenCodeFree

        /** Parses a stored value; anything unknown (including null) falls back to [DEFAULT]. */
        fun parse(raw: String?): SmartModelSource =
            entries.firstOrNull { it.storageValue == raw?.trim()?.lowercase() } ?: DEFAULT
    }
}

/** One OpenCode Zen free model available without any provider setup. */
data class OpenCodeFreeModel(val id: String, val label: String)

/**
 * Chat models in OpenCode's built-in `opencode` provider that its docs list as free.
 * OpenCode accepts them as `opencode/<model-id>` in `opencode.json` / its model picker.
 * The catalog can grow when OpenCode's free list changes; unknown stored ids are kept as-is.
 */
object OpenCodeFreeModels {
    const val DEFAULT_ID = "opencode/big-pickle"

    val all: List<OpenCodeFreeModel> = listOf(
        // `opencode/tidepool-alpha-free` used to be in this list; from 2026-12-19 OpenCode's
        // session/new no longer serves it. It was removed so the diagnostics report stops
        // claiming a missing catalog ID and the Smart picker stops offering it. Live
        // `session/new` remains the only source of truth (see freeModelRotationOrder).
        OpenCodeFreeModel("opencode/big-pickle", "Big Pickle"),
        OpenCodeFreeModel("opencode/muse-ember-1.1-free", "Muse Ember 1.1 Free"),
        OpenCodeFreeModel("opencode/iceman-free", "Iceman Free"),
        OpenCodeFreeModel("opencode/deepseek-v4.1-flash-free", "DeepSeek V4.1 Flash Free"),
        OpenCodeFreeModel("opencode/flint-v1.1-free", "Flint 1.1 Free"),
        OpenCodeFreeModel("opencode/hy4-flash-free", "Hy4 Flash Free"),
        OpenCodeFreeModel("opencode/mimo-v2.6-flash-free", "MiMo-V2.6-Flash Free"),
        OpenCodeFreeModel("opencode/nemotron-3.5-lightning-free", "Nemotron 3.5 Lightning Free"),
        OpenCodeFreeModel("opencode/nemotron-3.5-super-vl-free", "Nemotron 3.5 Super VL Free"),
        OpenCodeFreeModel("opencode/subq-savant-1.4-free", "SubQ Savant 1.4 Free"),
    )

    fun find(id: String?): OpenCodeFreeModel? = all.firstOrNull { it.id == id }

    /**
     * Only catalog entries the live `session/new` model list actually offers, in live order.
     * A catalog entry OpenCode stopped serving is never offered by the Smart picker; a live
     * `opencode/` free-suffix id the catalog does not know is still offered (live wins).
     */
    fun offeredBy(liveModelValues: List<String>): List<OpenCodeFreeModel> {
        val live = liveModelValues.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return live.filter { it.startsWith("opencode/") && it.endsWith("-free") }
            .map { id -> find(id) ?: OpenCodeFreeModel(id, id.removePrefix("opencode/")) }
    }

    /** Friendly name when known, otherwise the stored id (never blank for a valid config). */
    fun label(id: String?): String =
        find(id)?.label ?: id?.trim()?.takeIf { it.isNotEmpty() } ?: "Big Pickle"

    fun normalizeId(raw: String?): String = raw?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_ID
}

/** Persisted Smart mode model choice; applied to OpenCode when the Smart engine starts. */
data class SmartModelConfig(
    val source: SmartModelSource = SmartModelSource.DEFAULT,
    /** Full OpenCode model id (`opencode/<model-id>`) used when [source] is [SmartModelSource.OpenCodeFree]. */
    val openCodeModelId: String = OpenCodeFreeModels.DEFAULT_ID,
) {
    // Before useCustom existed, an explicit free selection must win over a saved provider.
    internal fun legacyCustom(hasProvider: Boolean) = source == SmartModelSource.ChatMain && hasProvider

    /** The model id OpenCode should run; [chatMainModelId] is the Nusa main model's OpenCode id, when known. */
    fun openCodeModel(chatMainModelId: String?): String? = when (source) {
        SmartModelSource.OpenCodeFree -> OpenCodeFreeModels.normalizeId(openCodeModelId)
        SmartModelSource.ChatMain -> chatMainModelId?.trim()?.takeIf { it.isNotEmpty() }
    }
}

object SmartModelStore {
    const val PREFS = "smart_mode"
    const val KEY_SOURCE = "model_source"
    const val KEY_OPENCODE_MODEL = "opencode_model_id"

    fun get(context: Context): SmartModelConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return SmartModelConfig(
            source = SmartModelSource.parse(prefs.getString(KEY_SOURCE, null)),
            openCodeModelId = OpenCodeFreeModels.normalizeId(prefs.getString(KEY_OPENCODE_MODEL, null)),
        )
    }

    fun setOpenCodeFree(context: Context, modelId: String) {
        prefs(context).edit()
            .putBoolean("useCustom", false)
            .putString(KEY_SOURCE, SmartModelSource.OpenCodeFree.storageValue)
            .putString(KEY_OPENCODE_MODEL, OpenCodeFreeModels.normalizeId(modelId))
            .apply()
        com.wangzan101.mika.smart.engine.EngineState.revision.value++
    }

    fun setChatMain(context: Context) {
        prefs(context).edit()
            .putString(KEY_SOURCE, SmartModelSource.ChatMain.storageValue)
            .apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
