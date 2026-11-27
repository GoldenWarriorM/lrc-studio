package com.lrcstudio.app.ui.editor

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lrcstudio.app.domain.autosync.AutoSyncModel
import com.lrcstudio.app.domain.autosync.AutoSyncOutcome
import com.lrcstudio.app.domain.autosync.AutoSyncStage
import com.lrcstudio.app.domain.autosync.ModelStatus

/** Everything the auto-sync sheet draws; owned by the editor view model. */
@Immutable
data class AutoSyncUiState(
    val open: Boolean = false,
    val busy: Boolean = false,
    val stage: AutoSyncStage? = null,
    val models: Map<AutoSyncModel, ModelStatus> = emptyMap(),
    /** The checkpoint the run will use; picked in the sheet or in settings. */
    val alignmentModel: AutoSyncModel = AutoSyncModel.defaultAlignment,
    val separateVocals: Boolean = true,
    val splitSyllables: Boolean = true,
    val result: AutoSyncOutcome? = null,
    val error: String? = null
) {
    fun status(model: AutoSyncModel): ModelStatus = models[model] ?: ModelStatus.Missing
}

/**
 * The auto-sync flow in one sheet: models, options, live progress with its three
 * stages, and the result with a single undo. The default workflow separates the
 * vocal first, which is what makes the timings usable on a full mix.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AutoSyncSheet(
    state: AutoSyncUiState,
    hasAudio: Boolean,
    onDismiss: () -> Unit,
    onDownload: (AutoSyncModel) -> Unit,
    onDelete: (AutoSyncModel) -> Unit,
    onSelectModel: (AutoSyncModel) -> Unit,
    onSeparateChange: (Boolean) -> Unit,
    onSyllablesChange: (Boolean) -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onRevert: () -> Unit,
    onDismissResult: () -> Unit,
    onDismissError: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        dragHandle = { AutoSyncDragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 20.dp, bottom = 28.dp)
                .animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Header(onDismiss)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            val result = state.result
            when {
                result != null -> ResultContent(result, onRevert, onDismissResult)
                state.busy -> ProgressContent(state.stage, onCancel)
                else -> SetupContent(
                    state = state,
                    hasAudio = hasAudio,
                    onDownload = onDownload,
                    onDelete = onDelete,
                    onSelectModel = onSelectModel,
                    onSeparateChange = onSeparateChange,
                    onSyllablesChange = onSyllablesChange,
                    onStart = onStart,
                    onDismissError = onDismissError
                )
            }
        }
    }
}

@Composable
private fun AutoSyncDragHandle() {
    Box(
        modifier = Modifier
            .padding(top = 10.dp, bottom = 6.dp)
            .size(width = 36.dp, height = 4.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
    )
}

@Composable
private fun Header(onDismiss: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Default.AutoAwesome,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Auto-sync",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Separate the vocal, then place every word on the line timings",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        IconButton(onClick = onDismiss) {
            Icon(Icons.Default.Close, contentDescription = "Close")
        }
    }
}

@Composable
private fun SetupContent(
    state: AutoSyncUiState,
    hasAudio: Boolean,
    onDownload: (AutoSyncModel) -> Unit,
    onDelete: (AutoSyncModel) -> Unit,
    onSelectModel: (AutoSyncModel) -> Unit,
    onSeparateChange: (Boolean) -> Unit,
    onSyllablesChange: (Boolean) -> Unit,
    onStart: () -> Unit,
    onDismissError: () -> Unit
) {
    val alignmentReady = state.status(state.alignmentModel) is ModelStatus.Ready
    val separatorReady = state.status(AutoSyncModel.SEPARATION) is ModelStatus.Ready
    SectionLabel("ALIGNMENT MODEL")
    AutoSyncModel.alignmentModels.forEach { model ->
        AlignmentModelCard(
            model = model,
            selected = state.alignmentModel == model,
            status = state.status(model),
            onSelect = { onSelectModel(model) },
            onDownload = { onDownload(model) },
            onDelete = { onDelete(model) }
        )
    }
    SectionLabel("VOCAL SEPARATION")
    ModelCard(
        model = AutoSyncModel.SEPARATION,
        status = state.status(AutoSyncModel.SEPARATION),
        icon = Icons.Default.RecordVoiceOver,
        onDownload = { onDownload(AutoSyncModel.SEPARATION) },
        onDelete = { onDelete(AutoSyncModel.SEPARATION) }
    )
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    SectionLabel("OPTIONS")
    OptionRow(
        title = "Separate the vocal",
        subtitle = if (separatorReady) {
            "Recommended: the mix makes the model drift on sparse lines"
        } else {
            "Download the separation model above to enable it"
        },
        checked = state.separateVocals && separatorReady,
        enabled = separatorReady,
        onCheckedChange = onSeparateChange
    )
    OptionRow(
        title = "Split words into syllables",
        subtitle = "Spreads each word's timing over its syllables",
        checked = state.splitSyllables,
        enabled = true,
        onCheckedChange = onSyllablesChange
    )
    if (state.error != null) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = state.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onDismissError) { Text("OK") }
            }
        }
    }
    if (!hasAudio) {
        Text(
            text = "This song has no audio yet — add a track to sync against.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
    }
    Button(
        onClick = onStart,
        enabled = alignmentReady && hasAudio,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp)
    ) {
        Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Text("Start auto-sync", style = MaterialTheme.typography.titleSmall)
    }
    Text(
        text = if (alignmentReady) {
            "One undo step: the whole run can be reverted from the sheet or the toolbar."
        } else {
            "The alignment model is a one-time ~390 MB download."
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun ModelCard(
    model: AutoSyncModel,
    status: ModelStatus,
    icon: ImageVector,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    val ready = status is ModelStatus.Ready
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (ready) {
            MaterialTheme.colorScheme.surfaceContainerHighest
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(model.title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        model.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                when (status) {
                    is ModelStatus.Ready -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Check,
                                contentDescription = "Downloaded",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                formatSize(status.bytes),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(onClick = onDelete) {
                            Icon(
                                Icons.Default.DeleteOutline,
                                contentDescription = "Delete ${model.title}",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    is ModelStatus.Downloading -> Text(
                        "${(status.fraction * 100).toInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )

                    else -> FilledTonalButton(
                        onClick = onDownload,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(formatSize(model.approxBytes))
                    }
                }
            }
            when (status) {
                is ModelStatus.Downloading -> LinearProgressIndicator(
                    progress = { status.fraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )

                is ModelStatus.Failed -> Text(
                    status.message,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )

                else -> Unit
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AlignmentModelCard(
    model: AutoSyncModel,
    selected: Boolean,
    status: ModelStatus,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        border = if (selected) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
        } else {
            null
        },
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onSelect)
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(
                    selected = selected,
                    onClick = onSelect
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(model.title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        model.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    // Chips wrap instead of squashing the title row: an inline
                    // badge next to a long title is measured against zero width.
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(top = 4.dp)
                    ) {
                        model.languages.forEach { LanguageChip(it) }
                        if (model.recommended) Badge("Recommended")
                    }
                }
                when (status) {
                    is ModelStatus.Ready -> {
                        Text(
                            formatSize(status.bytes),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        IconButton(onClick = onDelete) {
                            Icon(
                                Icons.Default.DeleteOutline,
                                contentDescription = "Delete ${model.title}",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    is ModelStatus.Downloading -> Text(
                        "${(status.fraction * 100).toInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )

                    else -> FilledTonalButton(onClick = onDownload, shape = RoundedCornerShape(12.dp)) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(formatSize(model.approxBytes))
                    }
                }
            }
            when (status) {
                is ModelStatus.Downloading -> LinearProgressIndicator(
                    progress = { status.fraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )

                is ModelStatus.Failed -> Text(
                    status.message,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )

                else -> Unit
            }
        }
    }
}

@Composable
private fun Badge(text: String) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun LanguageChip(code: String) {
    Surface(
        shape = RoundedCornerShape(5.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
    ) {
        Text(
            code,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
        )
    }
}

@Composable
private fun OptionRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked && enabled, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
private fun ProgressContent(stage: AutoSyncStage?, onCancel: () -> Unit) {
    val separating = stage is AutoSyncStage.Separating
    val fraction = when (stage) {
        is AutoSyncStage.Decoding -> stage.fraction
        is AutoSyncStage.Separating -> stage.fraction
        is AutoSyncStage.Aligning -> if (stage.total > 0) stage.done.toFloat() / stage.total else 0f
        else -> null
    }
    val title = when (stage) {
        is AutoSyncStage.Decoding -> "Reading the audio"
        is AutoSyncStage.Separating -> "Separating the vocal"
        is AutoSyncStage.Aligning -> "Aligning the lines"
        else -> "Getting ready"
    }
    val detail = when (stage) {
        is AutoSyncStage.Aligning -> "Line ${stage.done.coerceAtMost(stage.total)} of ${stage.total}"
        is AutoSyncStage.Separating -> "The vocal model runs once per track; this is the slow part"
        else -> "This can take a minute"
    }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (fraction != null) {
            LinearProgressIndicator(
                progress = { fraction.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = MaterialTheme.colorScheme.primary
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(4.dp))
            )
        }
        StageRow("Audio decoded", done = stage is AutoSyncStage.Separating || stage is AutoSyncStage.Aligning)
        StageRow(
            "Vocal separated",
            done = stage is AutoSyncStage.Aligning && separating.not(),
            skipped = stage is AutoSyncStage.Aligning && separating.not()
        )
        StageRow("Words aligned", done = false, active = stage is AutoSyncStage.Aligning)
        OutlinedButton(
            onClick = onCancel,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Cancel") }
    }
}

@Composable
private fun StageRow(text: String, done: Boolean, active: Boolean = false, skipped: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(
                    when {
                        done -> MaterialTheme.colorScheme.primary
                        active -> MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            when {
                done -> Icon(
                    Icons.Default.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(14.dp)
                )

                active -> CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 2.dp
                )

                else -> Unit
            }
        }
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = if (skipped) "$text (skipped)" else text,
            style = MaterialTheme.typography.bodyMedium,
            color = if (done || active) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

@Composable
private fun ResultContent(result: AutoSyncOutcome, onRevert: () -> Unit, onDone: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text("Words placed", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "${result.alignedLines} lines · ${result.seconds.toInt()} s",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StatRow(Icons.Default.MusicNote, "Aligned lines", "${result.alignedLines}")
                if (result.skippedLines > 0) {
                    StatRow(Icons.Default.GraphicEq, "Skipped lines", "${result.skippedLines}")
                }
                if (result.missingWords > 0) {
                    StatRow(Icons.Default.Close, "Words not in the dictionary", "${result.missingWords}")
                }
                StatRow(
                    Icons.Default.RecordVoiceOver,
                    "Vocal",
                    if (result.separatedVocals) "separated" else "not separated"
                )
            }
        }
        if (result.skippedLines > 0) {
            Text(
                "Skipped lines keep their line timestamp but get no word timings — usually a line with no words the model knows.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = onRevert,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f)
            ) { Text("Undo run") }
            Button(
                onClick = onDone,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors()
            ) { Text("Keep") }
        }
    }
}

@Composable
private fun StatRow(icon: ImageVector, label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(
            value,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold
    )
}

private fun formatSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1000) {
        "${(mb / 1024).toInt()} GB"
    } else {
        "${mb.toInt()} MB"
    }
}
