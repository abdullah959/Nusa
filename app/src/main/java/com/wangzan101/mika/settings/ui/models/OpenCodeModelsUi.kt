package com.wangzan101.mika.settings.ui.models

import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.wangzan101.mika.R
import com.wangzan101.mika.smart.OpenCodeFreeModels
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.NoticeBanner
import com.wangzan101.mika.ui.components.TileTone
import com.wangzan101.mika.ui.components.PageIntro
import com.wangzan101.mika.ui.components.RadioRow
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.theme.MikaIcons

/**
 * Settings › Model: an extra picker for OpenCode's own free models.
 * The choice is saved in [com.wangzan101.mika.smart.SmartModelStore] so Smart mode's Model row shows it too.
 */
@Composable
internal fun OpenCodeModelsSection(
    selectedId: String,
    onOpen: (() -> Unit)?,
) {
    if (onOpen == null) return
    GroupLabel(stringResource(R.string.opencode_models_section))
    GroupCard {
        ListRow(
            MikaIcons.Spark,
            stringResource(R.string.opencode_models_title),
            subtitle = selectedId,
            first = true,
            onClick = onOpen,
            modifier = Modifier.testTag("models-opencode"),
        ) {
            RowChevron()
        }
    }
}

/**
 * Full-page picker opened from Settings › Model › OpenCode models.
 * Lists OpenCode's free models (no API key needed) and returns the chosen id to the caller.
 */
@Composable
internal fun OpenCodeModelsPickerScreen(
    selectedId: String,
    onPick: (String) -> Unit,
    onBack: () -> Unit,
    onOpenDiagnostics: (() -> Unit)? = null,
) {
    Page(stringResource(R.string.opencode_models_title), onBack) {
        PageIntro(stringResource(R.string.opencode_models_hint))
        NoticeBanner(
            stringResource(R.string.opencode_diag_preview_label),
            Modifier.padding(bottom = 12.dp).testTag("opencode-models-preview"),
            tone = TileTone.Warn,
        )
        val context = androidx.compose.ui.platform.LocalContext.current
        val custom = com.wangzan101.mika.smart.engine.EngineState.customId(context)
        if (custom != null) GroupCard {
            RadioRow(title = custom, subtitle = "Custom provider", first = true,
                selected = selectedId == "nusa-custom/$custom", onClick = {
                    com.wangzan101.mika.smart.engine.EngineState.selectCustom(context, custom)
                    onBack()
                })
        }
        GroupCard(Modifier.testTag("opencode-models-list")) {
            OpenCodeFreeModels.all.forEachIndexed { i, model ->
                RadioRow(
                    title = model.label,
                    subtitle = model.id,
                    selected = model.id == selectedId,
                    onClick = { onPick(model.id) },
                    first = i == 0,
                    modifier = Modifier.testTag("opencode-model-${model.id}"),
                )
            }
        }
        if (onOpenDiagnostics != null) {
            GroupLabel(stringResource(R.string.opencode_diag_section_engine))
            GroupCard {
                ListRow(
                    MikaIcons.Terminal,
                    stringResource(R.string.opencode_diag_entry_title),
                    subtitle = stringResource(R.string.opencode_diag_entry_subtitle),
                    first = true,
                    onClick = onOpenDiagnostics,
                    modifier = Modifier.testTag("opencode-diagnostics-entry"),
                ) { RowChevron() }
            }
        }
        FooterNote(stringResource(R.string.opencode_models_footer))
    }
}
