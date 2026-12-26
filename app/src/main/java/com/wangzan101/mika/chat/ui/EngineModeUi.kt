package com.wangzan101.mika.chat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.smart.OpenCodeFreeModels
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.smart.engine.EngineState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material3.Switch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.wangzan101.mika.smart.engine.EngineMode
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaSheet
import com.wangzan101.mika.ui.components.RadioRow
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType

internal fun engineThinkingLabel(levels: List<String>, effort: String?): String? = when {
    levels.isEmpty() -> null
    effort == null || effort !in levels -> "Thinking"
    else -> "Thinking · $effort"
}

/** Plan/Code pill below the composer. Tap switches mode; there is no on/off engine toggle. */
@Composable
internal fun EngineModePill(
    mode: EngineMode,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = MikaTheme.colors
    val code = mode == EngineMode.Code
    Row(
        modifier
            .clip(CircleShape)
            .background(if (code) c.accent else c.neutralSoft)
            .clickable(onClickLabel = stringResource(R.string.engine_mode_button_description), onClick = onToggle)
            .padding(horizontal = 11.dp, vertical = 6.dp)
            .testTag("engine-mode-pill"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(MikaIcons.Spark, null, Modifier.size(13.dp), tint = if (code) c.onAccent else c.ink2)
        Text(
            stringResource(if (code) R.string.engine_mode_code else R.string.engine_mode_plan),
            style = MikaType.Caption,
            color = if (code) c.onAccent else c.ink2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Engine sheet: Plan/Code choice and the OpenCode model row. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EngineModeSheet(
    mode: EngineMode,
    modelSummary: String,
    onMode: (EngineMode) -> Unit,
    onModel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = MikaTheme.colors
    MikaSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 8.dp).testTag("engine-mode-sheet"),
        ) {
            Text(
                stringResource(R.string.engine_mode_title),
                Modifier.padding(horizontal = 16.dp),
                style = MikaType.BodyStrong,
                color = c.ink,
            )
            Text(
                stringResource(R.string.engine_mode_note),
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MikaType.Caption,
                color = c.ink3,
            )
            RadioRow(
                title = stringResource(R.string.engine_mode_plan),
                subtitle = stringResource(R.string.engine_mode_plan_note),
                selected = mode == EngineMode.Plan,
                onClick = { onMode(EngineMode.Plan) },
                modifier = Modifier.testTag("engine-mode-plan"),
            )
            RadioRow(
                title = stringResource(R.string.engine_mode_code),
                subtitle = stringResource(R.string.engine_mode_code_note),
                selected = mode == EngineMode.Code,
                onClick = { onMode(EngineMode.Code) },
                modifier = Modifier.testTag("engine-mode-code"),
            )
            ListRow(
                MikaIcons.Spark,
                stringResource(R.string.engine_model_title),
                subtitle = modelSummary,
                note = stringResource(R.string.engine_model_note),
                onClick = onModel,
                modifier = Modifier.testTag("engine-mode-model"),
            )
        }
    }
}

/** OpenCode model picker: free models first, plus the saved custom provider. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EngineModelSheet(
    selected: String,
    custom: String?,
    onPickFree: (String) -> Unit,
    onPickCustom: (String) -> Unit,
    onManageProviders: () -> Unit,
    onDismiss: () -> Unit,
) {
    val c = MikaTheme.colors
    MikaSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 8.dp).testTag("engine-model-sheet"),
        ) {
            Text(
                stringResource(R.string.engine_model_sheet_title),
                Modifier.padding(horizontal = 16.dp),
                style = MikaType.BodyStrong,
                color = c.ink,
            )
            Text(
                stringResource(R.string.engine_model_sheet_note),
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                style = MikaType.Caption,
                color = c.ink3,
            )
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                item(key = "free-heading") {
                    Text(
                        stringResource(R.string.engine_model_free_heading),
                        Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        style = MikaType.Caption,
                        color = c.ink3,
                    )
                }
                items(OpenCodeFreeModels.all, key = { it.id }) { model ->
                    RadioRow(
                        title = model.label,
                        subtitle = model.id,
                        selected = selected == model.id,
                        onClick = { onPickFree(model.id); onDismiss() },
                        modifier = Modifier.testTag("engine-model-free-${model.id}"),
                    )
                }
                if (custom != null) item(key = "custom") {
                    RadioRow(title = custom, subtitle = "Custom provider", selected = selected == "nusa-custom/$custom",
                        onClick = { onPickCustom(custom); onDismiss() })
                }
                item(key = "manage") {
                    ListRow(
                        MikaIcons.Gear,
                        stringResource(R.string.engine_model_manage_providers),
                        subtitle = "Manage models and OpenCode diagnostics",
                        onClick = onManageProviders,
                        modifier = Modifier.testTag("engine-model-manage-providers"),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EngineEffortSheet(model: String, levels: List<String>, current: String?, pick: (String) -> Unit, dismiss: () -> Unit) {
    val c = MikaTheme.colors
    MikaSheet(onDismissRequest = dismiss) {
        Text("Thinking · $model", Modifier.padding(16.dp), style = MikaType.BodyStrong, color = c.ink)
        LazyColumn(Modifier.navigationBarsPadding()) {
            items(levels) { level ->
                RadioRow(title = level, subtitle = "", selected = current == level, onClick = { pick(level) })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EngineWorkSheet(chat: String?, model: String, mode: EngineMode, dismiss: () -> Unit) {
    val c = MikaTheme.colors
    val app = LocalContext.current.applicationContext as? MikaApp
    val scope = rememberCoroutineScope()
    val latest by EngineState.work.collectAsState()
    val work = chat?.let { latest[it] }
    val store = app?.mcpServers
    val serverFlow = remember(store) { store?.servers ?: kotlinx.coroutines.flow.MutableStateFlow(null) }
    val servers by serverFlow.collectAsState()
    val context = if (work?.used != null && work.size != null && work.size > 0) {
        "%.1f%% · %d / %d tokens".format(100.0 * work.used / work.size, work.used, work.size)
    } else "Unknown"
    MikaSheet(onDismissRequest = dismiss) {
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text("Work status", style = MikaType.Title, color = c.ink)
                Text(model + " · " + mode.label, style = MikaType.Body, color = c.ink2)
                if (work != null) Text("Latest turn · " + EngineState.label(work.model) + " · " + work.mode.label,
                    style = MikaType.Caption, color = c.ink3)
                work?.failure?.let { Text(it, style = MikaType.Caption, color = c.warn) }
            }
            item {
                Column(Modifier.fillMaxWidth().background(c.neutralSoft, androidx.compose.foundation.shape.RoundedCornerShape(18.dp))
                    .padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Context · $context", style = MikaType.BodyStrong, color = c.ink)
                    Text("Prompt cache · " + (work?.cached?.let { "$it tokens read" } ?: "Unknown"), style = MikaType.Body, color = c.ink2)
                    Text("Context sources", style = MikaType.BodyStrong, color = c.ink)
                    Text(if (work == null) "No session data" else "Instructions and request · " + work.history +
                        " prior turns added · " + work.skills + " available skills. Token breakdown unknown.", style = MikaType.Caption, color = c.ink2)
                }
            }
            item {
                Text("Turn stats", style = MikaType.BodyStrong, color = c.ink)
                Text(if (work == null) "No recent engine turn" else "Input " + (work.input ?: "—") + " · Output " +
                    (work.output ?: "—") + " · Tools " + work.tools + " · " + (work.elapsed?.let { "$it ms" } ?: "Running"),
                    style = MikaType.Body, color = c.ink2)
            }
            item { Text("Subagents · Unknown", style = MikaType.Body, color = c.ink2) }
            item {
                Text("MCP servers · " + (servers?.let { list -> list.count { it.enabled }.toString() + " of " + list.size + " on" } ?: "Unknown"),
                    style = MikaType.BodyStrong, color = c.ink)
                Text("Native tools only. OpenCode has no MCP bridge yet.", style = MikaType.Caption, color = c.ink3)
            }
            if (store != null) items(servers.orEmpty(), key = { it.id }) { server ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(server.name, Modifier.weight(1f), style = MikaType.Body, color = c.ink)
                    Switch(checked = server.enabled, onCheckedChange = { enabled ->
                        scope.launch(Dispatchers.IO) { store.setEnabled(server.id, enabled) }
                    })
                }
            }
        }
    }
}
