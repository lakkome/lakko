// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

package me.lakko.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.lakko.app.R
import me.lakko.app.chat.AttachmentBridge
import me.lakko.app.export.DataExportController
import me.lakko.app.export.DataExportSizes
import me.lakko.app.export.ExportModel.Part
import me.lakko.app.export.ExportPhase
import me.lakko.app.export.ExportStep
import me.lakko.app.l10n.t
import me.lakko.app.ui.components.LakkoDialog
import me.lakko.app.ui.components.LakkoDialogAction
import me.lakko.app.ui.components.LakkoDialogTone
import me.lakko.app.ui.components.LkIcon

/**
 * Settings > Privacy > Your data > Export my data (`docs/ux/settings.md`
 * section 9): choose the parts, pick where to save in the system's
 * "create document" dialog (the one system dialog of the flow), then the
 * progress, done and error states.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
public fun DataExportScreen(
    controller: DataExportController,
    onBack: () -> Unit,
) {
    val phase by controller.phase.collectAsStateWithLifecycle()
    val chosen by controller.chosen.collectAsStateWithLifecycle()
    val sizes by controller.sizes.collectAsStateWithLifecycle()
    var confirmingLeave by remember { mutableStateOf(false) }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) controller.start(uri)
    }
    val running = phase is ExportPhase.Running
    val leave = { if (running) confirmingLeave = true else onBack() }
    BackHandler(enabled = running) { confirmingLeave = true }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(t("export.title")) },
                navigationIcon = {
                    // `docs/ux/settings.md` section 9: the back control names
                    // Privacy; in a wide window it is the "‹ Privacy" text
                    // button above this page, so no icon here.
                    if (!me.lakko.app.ui.shell.LocalScreenBackReplaced.current) {
                        IconButton(onClick = leave) {
                            LkIcon(
                                R.drawable.ic_lk_chevron_back,
                                contentDescription = t(
                                    "settings.back_to_section",
                                    mapOf("section" to t("settings.section.privacy")),
                                ),
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            when (val p = phase) {
                ExportPhase.Choosing -> Choosing(
                    chosen = chosen,
                    sizes = sizes,
                    onToggle = controller::toggle,
                    onExport = { saver.launch(controller.suggestedName()) },
                )
                is ExportPhase.Running -> Running(p, onCancel = controller::stop)
                is ExportPhase.Done -> {
                    Text(t("export.done.title"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        t("export.done.file", mapOf("name" to p.name, "size" to AttachmentBridge.formatSize(p.size.toULong()))),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text(t("common.done")) }
                }
                ExportPhase.Failed -> {
                    Text(t("export.error.title"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        t("export.error.body"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = controller::retry, modifier = Modifier.fillMaxWidth()) { Text(t("common.try_again")) }
                }
            }
        }
    }

    if (confirmingLeave) {
        LakkoDialog(
            onDismissRequest = { confirmingLeave = false },
            title = t("export.leave.title"),
            confirm = LakkoDialogAction(t("export.leave.stop"), LakkoDialogTone.Danger) {
                confirmingLeave = false
                controller.stop()
                onBack()
            },
            cancel = LakkoDialogAction(t("export.leave.keep"), LakkoDialogTone.Ghost) { confirmingLeave = false },
        )
    }
}

@Composable
private fun Choosing(
    chosen: Set<Part>,
    sizes: DataExportSizes?,
    onToggle: (Part) -> Unit,
    onExport: () -> Unit,
) {
    Text(
        t("export.lede"),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Part.entries.forEachIndexed { i, part ->
            if (i > 0) HorizontalDivider()
            PartRow(part, part in chosen, sizes?.bytes?.get(part), sizes == null) { onToggle(part) }
        }
    }
    Text(
        t("export.always_server"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    val label = if (sizes == null) {
        t("export.button")
    } else {
        t("export.button_total", mapOf("size" to AttachmentBridge.formatSize(sizes.total(chosen).toULong())))
    }
    Button(
        onClick = onExport,
        enabled = chosen.isNotEmpty(),
        modifier = Modifier.fillMaxWidth(),
    ) { Text(label) }
}

@Composable
private fun PartRow(part: Part, on: Boolean, size: Long?, computing: Boolean, onToggle: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = on, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(horizontal = 8.dp, vertical = 8.dp),
    ) {
        Checkbox(checked = on, onCheckedChange = null)
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(t(part.titleKey), style = MaterialTheme.typography.bodyLarge)
            Text(
                t(part.subKey),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        if (computing) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
        } else if (size != null) {
            Text(
                t("export.size_about", mapOf("size" to AttachmentBridge.formatSize(size.toULong()))),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Running(phase: ExportPhase.Running, onCancel: () -> Unit) {
    LinearProgressIndicator(progress = { phase.fraction }, modifier = Modifier.fillMaxWidth())
    Text(stepLabel(phase.step), style = MaterialTheme.typography.bodyMedium)
    OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) { Text(t("common.cancel")) }
}

@Composable
private fun stepLabel(step: ExportStep): String = when (step) {
    ExportStep.Preparing -> t("export.progress.preparing")
    is ExportStep.PartFile -> t(step.part.titleKey)
    is ExportStep.Chats -> t("export.progress.chats", mapOf("done" to step.done.toString(), "total" to step.total.toString()))
    is ExportStep.Files -> t("export.progress.files", mapOf("done" to step.done.toString(), "total" to step.total.toString()))
}
