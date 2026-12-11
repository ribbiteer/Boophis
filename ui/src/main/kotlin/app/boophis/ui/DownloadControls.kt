// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.boophis.model.DownloadState
import app.boophis.model.Downloads
import app.boophis.model.MediaRef

/*
 * Saving Jellyfin items on the phone (phone only; the car just plays what's saved). A saved item
 * plays from the phone with no data and works offline.
 */

@Composable
internal fun downloadStates(downloads: Downloads): State<Map<MediaRef, DownloadState>> = downloads.states.collectAsState()

/** "Download" / "Waiting for Wi-Fi" / "Downloading 42%" / "Downloaded · 2.1 GB" on a movie page. */
@Composable
internal fun MovieDownloadButton(ref: MediaRef, downloads: Downloads) {
    val states by downloadStates(downloads)
    val state = states[ref]
    var confirm by remember { mutableStateOf(false) }
    Column {
        BoophisButton(
            downloadLabel(state), {
                when (state) {
                    null, is DownloadState.Failed -> downloads.download(listOf(ref))
                    else -> confirm = true
                }
            },
            primary = false, icon = downloadIcon(state),
            subtitle = when (state) {
                null -> "Full quality, on Wi-Fi. Plays without data."
                is DownloadState.Failed -> state.message
                else -> null
            },
            subtitleLines = 2,
        )
    }
    if (confirm && state != null) {
        RemoveDownloadDialog(
            running = state !is DownloadState.Done,
            sizeBytes = (state as? DownloadState.Done)?.sizeBytes,
            count = 1,
            onDismiss = { confirm = false },
            onConfirm = { confirm = false; downloads.remove(listOf(ref)) },
        )
    }
}

/** Download, or remove, every episode of the season on screen. */
@Composable
internal fun SeasonDownloadButton(refs: List<MediaRef>, downloads: Downloads) {
    if (refs.isEmpty()) return
    val states by downloadStates(downloads)
    val mine = refs.mapNotNull { states[it] }
    val done = mine.filterIsInstance<DownloadState.Done>()
    val active = mine.count { it is DownloadState.Queued || it is DownloadState.Running }
    var confirm by remember { mutableStateOf(false) }
    val label = when {
        done.size == refs.size -> "Season downloaded · ${formatBytes(done.sumOf { it.sizeBytes })}"
        active > 0 -> "Downloading ${done.size} of ${refs.size}"
        done.isNotEmpty() -> "Download the other ${refs.size - done.size}"
        else -> "Download season (${countLabel(refs.size, "episode", "episodes")})"
    }
    Box {
        BoophisButton(
            label, {
                if (done.size == refs.size || active > 0) confirm = true
                else downloads.download(refs.filter { states[it] == null || states[it] is DownloadState.Failed })
            },
            primary = false,
            icon = if (done.size == refs.size) Icons.Filled.DownloadDone else Icons.Outlined.Download,
            subtitle = if (done.isEmpty() && active == 0) "Full quality, on Wi-Fi" else null,
        )
    }
    if (confirm) {
        RemoveDownloadDialog(
            running = active > 0, sizeBytes = done.sumOf { it.sizeBytes }.takeIf { it > 0 },
            count = mine.size,
            onDismiss = { confirm = false },
            onConfirm = { confirm = false; downloads.remove(refs.filter { states[it] != null }) },
        )
    }
}

/** The small download button at the end of an episode row. */
@Composable
internal fun EpisodeDownloadIcon(ref: MediaRef, downloads: Downloads) {
    val states by downloadStates(downloads)
    val state = states[ref]
    var confirm by remember { mutableStateOf(false) }
    IconButton(
        onClick = {
            when (state) {
                null, is DownloadState.Failed -> downloads.download(listOf(ref))
                else -> confirm = true
            }
        },
        modifier = Modifier.size(48.dp),
    ) {
        when (state) {
            is DownloadState.Running -> Box(contentAlignment = Alignment.Center) {
                val f = state.fraction
                if (f == null) CircularProgressIndicator(Modifier.size(24.dp), color = BoophisColors.Accent, strokeWidth = 3.dp)
                else CircularProgressIndicator({ f }, Modifier.size(24.dp), color = BoophisColors.Accent, strokeWidth = 3.dp)
            }
            is DownloadState.Queued -> CircularProgressIndicator(Modifier.size(24.dp), color = BoophisColors.TextSecondary, strokeWidth = 2.dp)
            else -> Icon(
                downloadIcon(state), downloadLabel(state),
                tint = when (state) {
                    is DownloadState.Done -> BoophisColors.Accent
                    is DownloadState.Failed -> MaterialTheme.colorScheme.error
                    else -> BoophisColors.TextSecondary
                },
            )
        }
    }
    if (confirm && state != null) {
        RemoveDownloadDialog(
            running = state !is DownloadState.Done, sizeBytes = (state as? DownloadState.Done)?.sizeBytes, count = 1,
            onDismiss = { confirm = false },
            onConfirm = { confirm = false; downloads.remove(listOf(ref)) },
        )
    }
}

@Composable
private fun RemoveDownloadDialog(running: Boolean, sizeBytes: Long?, count: Int, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val what = if (count == 1) "this video" else "these $count videos"
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BoophisColors.SurfaceHigh,
        title = { Text(if (running) "Stop downloading $what?" else "Remove $what from the phone?") },
        text = {
            Text(
                buildString {
                    if (sizeBytes != null) append("Frees ${formatBytes(sizeBytes)}. ")
                    append("You can still stream from Jellyfin.")
                },
            )
        },
        confirmButton = { BoophisButton(if (running) "Stop" else "Remove", onConfirm) },
        dismissButton = { BoophisTextButton("Keep", onDismiss) },
    )
}

internal fun downloadLabel(state: DownloadState?): String = when (state) {
    null -> "Download"
    is DownloadState.Queued -> if (state.forWifi) "Waiting for Wi-Fi" else "Queued"
    is DownloadState.Running -> state.fraction?.let { "Downloading ${(it * 100).toInt()}%" } ?: "Downloading"
    is DownloadState.Done -> "Downloaded · ${formatBytes(state.sizeBytes)}"
    is DownloadState.Failed -> "Retry download"
}

private fun downloadIcon(state: DownloadState?) = when (state) {
    is DownloadState.Done -> Icons.Filled.DownloadDone
    is DownloadState.Failed -> Icons.Filled.ErrorOutline
    else -> Icons.Outlined.Download
}

/** "850 MB", "2.1 GB". */
internal fun formatBytes(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return when {
        mb < 1 -> "<1 MB"
        mb < 1000 -> "${mb.toInt()} MB"
        else -> String.format(java.util.Locale.US, "%.1f GB", mb / 1024.0)
    }
}
