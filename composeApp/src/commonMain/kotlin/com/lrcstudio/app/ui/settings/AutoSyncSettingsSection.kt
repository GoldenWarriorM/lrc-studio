package com.lrcstudio.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.lrcstudio.app.data.repository.AppSettings
import com.lrcstudio.app.data.repository.SettingsRepository
import com.lrcstudio.app.domain.autosync.AutoSyncModel
import com.lrcstudio.app.domain.autosync.AutoSyncRunner
import com.lrcstudio.app.domain.autosync.ModelStatus

/**
 * Settings section for auto-sync, built from the same [SettingsSection] card as
 * every other section so the colours, paddings and type match the rest of the
 * screen. Download progress comes from the runner, so a download keeps running
 * (and stays visible here) when the user navigates away.
 */
@Composable
fun AutoSyncSettingsSection(
    runner: AutoSyncRunner,
    settings: AppSettings,
    settingsRepository: SettingsRepository
) {
    val statuses by runner.modelStatus.collectAsState()
    var vocalCacheBytes by remember(runner) { mutableStateOf(runner.vocalCacheBytes()) }

    AutoSyncSectionCard("Auto-sync") {
        AutoSyncModel.alignmentModels.forEach { model ->
            SettingsModelRow(
                model = model,
                status = statuses[model] ?: runner.status(model),
                selected = settings.autoSyncAlignmentModel == model.id,
                onSelect = { settingsRepository.setAutoSyncAlignmentModel(model.id) },
                onDownload = { runner.startDownload(model) },
                onDelete = { runner.delete(model) }
            )
            SettingsDivider()
        }
        SettingsModelRow(
            model = AutoSyncModel.SEPARATION,
            status = statuses[AutoSyncModel.SEPARATION] ?: runner.status(AutoSyncModel.SEPARATION),
            selected = null,
            onSelect = null,
            onDownload = { runner.startDownload(AutoSyncModel.SEPARATION) },
            onDelete = { runner.delete(AutoSyncModel.SEPARATION) }
        )
        SettingsDivider()
        SettingsToggleRow(
            title = "Separate the vocal when syncing",
            subtitle = "Recommended: cleaner word boundaries on a full mix",
            checked = settings.autoSyncSeparateVocals,
            onCheckedChange = { settingsRepository.setAutoSyncSeparateVocals(it) }
        )
        SettingsDivider()
        SettingsVocalCacheRow(
            bytes = vocalCacheBytes,
            onClear = {
                runner.clearVocalCache()
                vocalCacheBytes = runner.vocalCacheBytes()
            }
        )
        SettingsDivider()
        SettingsToggleRow(
            title = "Split words into syllables",
            subtitle = "Spreads each word's timing across its syllables",
            checked = settings.autoSyncSyllables,
            onCheckedChange = { settingsRepository.setAutoSyncSyllables(it) }
        )
    }
}

/**
 * The separated vocals auto-sync keeps so a second run (or the player's A/B
 * toggle) does not have to run the separator again.
 */
@Composable
private fun SettingsVocalCacheRow(
    bytes: Long,
    onClear: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = "Vocal cache", style = MaterialTheme.typography.bodyLarge)
            Text(
                text = if (bytes > 0) {
                    "Separated vocals reused by auto-sync and playable in the editor · ${formatSize(bytes)}"
                } else {
                    "No separated vocals stored yet"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        TextButton(onClick = onClear, enabled = bytes > 0) {
            Text("Clear")
        }
    }
}

/** Same card, heading and spacing as every settings section on that screen. */
@Composable
private fun AutoSyncSectionCard(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(vertical = 8.dp, horizontal = 4.dp)
        )
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            )
        ) {
            Column(modifier = Modifier.padding(4.dp)) {
                content()
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 12.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
    )
}

@Composable
private fun SettingsModelRow(
    model: AutoSyncModel,
    status: ModelStatus,
    selected: Boolean?,
    onSelect: (() -> Unit)?,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = if (selected != null) 4.dp else 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selected != null && onSelect != null) {
                RadioButton(selected = selected, onClick = onSelect)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = model.title,
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    text = model.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (model.languages.isNotEmpty() || model.recommended) {
                    Text(
                        text = modelMeta(model),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
            when (status) {
                is ModelStatus.Ready -> {
                    Icon(
                        Icons.Default.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = formatSize(status.bytes),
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
                    text = "${(status.fraction * 100).toInt()}%",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )

                else -> TextButton(onClick = onDownload) {
                    Text("Download ${formatSize(model.approxBytes)}")
                }
            }
        }
        when (status) {
            is ModelStatus.Downloading -> LinearProgressIndicator(
                progress = { status.fraction.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = if (selected != null) 56.dp else 12.dp, end = 12.dp, bottom = 12.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )

            is ModelStatus.Failed -> Text(
                text = status.message,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = if (selected != null) 56.dp else 12.dp, bottom = 12.dp)
            )

            else -> Unit
        }
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        AccentSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/**
 * "EN · 中文 · 日本語  ·  Recommended" as one text. A badge in the title row would
 * be measured against zero leftover width, wrap per character and stretch the row.
 */
@Composable
private fun modelMeta(model: AutoSyncModel): AnnotatedString {
    val accent = MaterialTheme.colorScheme.primary
    return buildAnnotatedString {
        append(model.languages.joinToString(" · "))
        if (model.recommended) {
            if (model.languages.isNotEmpty()) append("  ·  ")
            withStyle(SpanStyle(color = accent, fontWeight = FontWeight.SemiBold)) {
                append("Recommended")
            }
        }
    }
}

private fun formatSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1000) "${(mb / 1024).toInt()} GB" else "${mb.toInt()} MB"
}
