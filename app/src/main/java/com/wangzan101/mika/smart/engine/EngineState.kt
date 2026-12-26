package com.wangzan101.mika.smart.engine

import android.content.Context
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.smart.OpenCodeFreeModels
import com.wangzan101.mika.smart.SmartModelStore
import com.wangzan101.mika.smart.diag.AcpConfigOption
import com.wangzan101.mika.smart.runtime.OpenCodeConfigWriter
import com.wangzan101.mika.smart.runtime.OpenCodeCustomProviderStore
import com.wangzan101.mika.smart.runtime.OpenCodeDirs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*

internal data class EngineWork(
    val chat: String, val model: String, val mode: EngineMode,
    val used: Long? = null, val size: Long? = null, val input: Long? = null,
    val output: Long? = null, val cached: Long? = null, val tools: Int = 0,
    val elapsed: Long? = null, val history: Int = 0, val skills: Int = 0,
    val failure: String? = null,
) {
    fun usage(json: JsonObject): EngineWork {
        fun number(key: String) = (json[key] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
        return copy(used = number("used") ?: used, size = number("size") ?: size,
            input = number("inputTokens") ?: input, output = number("outputTokens") ?: output,
            cached = number("cachedReadTokens") ?: number("cachedInputTokens") ?: cached)
    }
}

internal object EngineState {
    fun skills(app: Context) = try {
        (app.applicationContext as MikaApp).memory.skills().engineFiles()
    } catch (_: Exception) {
        throw EngineUnavailable("Could not read active skills")
    }

    val work = MutableStateFlow<Map<String, EngineWork>>(emptyMap())
    fun publish(value: EngineWork) {
        val next = (work.value - value.chat) + (value.chat to value)
        work.value = if (next.size > 32) next - next.keys.first() else next
    }
    private val rejectedModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    fun modelAvailable(id: String) = id !in rejectedModels
    fun rejectModel(id: String) {
        if (rejectedModels.add(id)) revision.value++
    }
    val revision = MutableStateFlow(0L)
    private fun prefs(app: Context) = app.getSharedPreferences(SmartModelStore.PREFS, Context.MODE_PRIVATE)
    fun customId(app: Context): String? {
        val dirs = OpenCodeDirs(app)
        if (!dirs.customProviderFile.isFile) return null
        return prefs(app).getString("customId", null) ?: OpenCodeCustomProviderStore.create(app, dirs).load()?.config?.modelId
            ?.also { prefs(app).edit().putString("customId", it).apply() }
    }
    fun selected(app: Context): String {
        val stored = SmartModelStore.get(app)
        val legacyCustom = stored.legacyCustom(OpenCodeDirs(app).customProviderFile.exists())
        if (!prefs(app).getBoolean("useCustom", legacyCustom)) return stored.openCodeModelId
        val id = customId(app) ?: throw EngineUnavailable("Saved custom provider is missing or unreadable")
        return OpenCodeConfigWriter.customModelRef(id)
    }
    fun label(id: String) = if (id.startsWith("nusa-custom/")) id.substringAfter('/') else OpenCodeFreeModels.label(id)
    fun selectCustom(app: Context, id: String) {
        prefs(app).edit().putBoolean("useCustom", true).putString("customId", id).apply()
        revision.value++
    }
    fun options(app: Context, model: String): List<String> = prefs(app).getString("levels:$model", null)
        ?.split(',')?.filter { it.isNotBlank() }.orEmpty()
    fun effort(app: Context, model: String): String? = prefs(app).getString("effort:$model", null)
        ?: prefs(app).getString("default:$model", null)
    fun choose(app: Context, model: String, effort: String) {
        prefs(app).edit().putString("effort:$model", effort).apply()
        revision.value++
    }
    fun discover(app: Context, model: String, option: AcpConfigOption?): String? {
        val levels = option?.options.orEmpty().map { it.first }.filter { it.matches(Regex("[a-zA-Z0-9_-]{1,32}")) }
        val prefs = prefs(app)
        val previous = prefs.getString("effort:$model", null)
        val saved = previous?.takeIf { it in levels }
        val current = option?.currentValue?.takeIf { it in levels }
        val encoded = levels.joinToString(",")
        if (previous == saved && prefs.getString("levels:$model", "") == encoded &&
            prefs.getString("default:$model", null) == current) return saved
        prefs.edit().putString("levels:$model", encoded).putString("default:$model", current)
            .putString("effort:$model", saved).apply()
        revision.value++
        return saved
    }
}
