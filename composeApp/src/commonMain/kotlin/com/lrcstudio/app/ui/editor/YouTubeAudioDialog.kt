package com.lrcstudio.app.ui.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.lrcstudio.app.domain.youtube.YouTubeAudioState

/**
 * Paste-a-link dialog: downloads the video's audio once and keeps it in the
 * app's cache, so playback and auto-sync work from a local file afterwards.
 */
@Composable
fun YouTubeAudioDialog(
    state: YouTubeAudioState,
    onDismiss: () -> Unit,
    onDownload: (String) -> Unit,
    onCancelDownload: () -> Unit
) {
    var link by rememberSaveable { mutableStateOf("") }
    val busy = state is YouTubeAudioState.Resolving || state is YouTubeAudioState.Downloading

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        shape = RoundedCornerShape(24.dp),
        title = { Text("Play from YouTube") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Paste a YouTube link. Its audio is downloaded once and cached on this device, " +
                        "so you can play it and run auto-sync on it like any imported file.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    label = { Text("YouTube link") },
                    placeholder = { Text("https://youtu.be/…") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                )
                when (state) {
                    is YouTubeAudioState.Resolving -> {
                        LinearProgressIndicator(modifier = progressModifier())
                        Text("Reading the video…", style = MaterialTheme.typography.bodySmall)
                    }

                    is YouTubeAudioState.Downloading -> {
                        LinearProgressIndicator(
                            progress = { state.fraction.coerceIn(0f, 1f) },
                            modifier = progressModifier()
                        )
                        Text(
                            "${state.title ?: "Downloading audio"} · ${(state.fraction * 100).toInt()}%",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "The file stays in the cache, so this video downloads only once.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    is YouTubeAudioState.Failed -> {
                        Text(
                            state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    else -> Unit
                }
            }
        },
        confirmButton = {
            if (busy) {
                TextButton(onClick = onCancelDownload) { Text("Cancel download") }
            } else {
                TextButton(
                    onClick = { onDownload(link) },
                    enabled = link.isNotBlank()
                ) {
                    Text("Download")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}

@Composable
private fun progressModifier(): Modifier = Modifier
    .fillMaxWidth()
    .height(6.dp)
    .clip(RoundedCornerShape(3.dp))
