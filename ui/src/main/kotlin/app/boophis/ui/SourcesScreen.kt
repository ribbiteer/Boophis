// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.boophis.model.JellyfinAccount
import app.boophis.model.LayoutMode
import app.boophis.model.Route
import app.boophis.model.SourceKind

/**
 * The launch picker: "On this phone" or the signed-in Jellyfin server. It is the root screen while
 * Jellyfin is signed in (phone and car). Phone only: connect or sign out.
 */
@Composable
internal fun SourcesScreen(actions: Actions, mode: LayoutMode) {
    val sources = actions.deps.sources
    val account by (sources?.jellyfin ?: remember { kotlinx.coroutines.flow.MutableStateFlow<JellyfinAccount?>(null) }).collectAsState()
    val active by (sources?.active ?: remember { kotlinx.coroutines.flow.MutableStateFlow(SourceKind.LOCAL) }).collectAsState()
    SourcesContent(
        account = account,
        active = active,
        mode = mode,
        onLocal = { actions.openSource(SourceKind.LOCAL) },
        onJellyfin = { actions.openSource(SourceKind.JELLYFIN) },
        onConnect = { actions.nav.open(Route.JellyfinSignIn) },
        onSignOut = {
            sources?.signOut()
            actions.nav.replaceAll(Route.Home)
        },
        onAbout = { actions.nav.open(Route.About) },
        streaming = if (sources != null && account != null) {
            { StreamingDataChoice(sources, actions.deps.streamedThisMonth, mode) }
        } else null,
    )
}

@Composable
internal fun SourcesContent(
    account: JellyfinAccount?,
    active: SourceKind,
    mode: LayoutMode,
    onLocal: () -> Unit,
    onJellyfin: () -> Unit,
    onConnect: () -> Unit,
    onSignOut: () -> Unit,
    onAbout: () -> Unit,
    /** The Jellyfin "Streaming data" choice, while signed in. */
    streaming: (@Composable () -> Unit)? = null,
) {
    Box(Modifier.fillMaxSize()) {
        AmbientBackground(null, strength = 0.6f)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(horizontal = mode.gutter, vertical = if (mode.isCar) 12.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(if (mode.isCar) 16.dp else 20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.entrance(0)) {
                Frog(FrogArt.Head, Modifier.size(if (mode.isCar) 52.dp else 44.dp), idle = FrogIdle.BlinkOnly)
                Spacer(Modifier.width(12.dp))
                Text(
                    "What are we watching?", Modifier.weight(1f),
                    style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            val local: @Composable (Modifier) -> Unit = { m ->
                SourceCard(
                    Icons.Filled.PhoneAndroid, "On this phone", "Movies and shows on the phone and SD card",
                    last = active == SourceKind.LOCAL, onClick = onLocal, modifier = m,
                )
            }
            val remote: @Composable (Modifier) -> Unit = { m ->
                if (account != null) {
                    SourceCard(
                        Icons.Filled.Dns, account.serverName, "Jellyfin · ${account.userName}",
                        last = active == SourceKind.JELLYFIN, onClick = onJellyfin, modifier = m,
                    )
                } else if (!mode.isCar) {
                    SourceCard(Icons.Filled.Add, "Connect Jellyfin", "Stream from your own Jellyfin server", false, onConnect, m)
                }
            }
            if (mode.isCar) {
                // Car screens are wide and short: the two choices side by side, no scrolling needed.
                Row(Modifier.fillMaxWidth().entrance(1), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    local(Modifier.weight(1f))
                    remote(Modifier.weight(1f))
                }
            } else {
                Column(Modifier.entrance(1), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    local(Modifier.fillMaxWidth())
                    remote(Modifier.fillMaxWidth())
                }
            }
            if (streaming != null) Box(Modifier.entrance(2)) { streaming() }
            Row(Modifier.entrance(3), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (!mode.isCar && account != null) {
                    BoophisTextButton("Sign out of Jellyfin", onSignOut, icon = Icons.AutoMirrored.Filled.Logout)
                }
                BoophisTextButton("About", onAbout, icon = Icons.Filled.Info)
            }
        }
    }
}

@Composable
private fun SourceCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    last: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val mode = LocalLayoutMode.current
    val shape = RoundedCornerShape(if (mode.isCar) 22.dp else 18.dp)
    Row(
        modifier
            .heightIn(min = if (mode.isCar) 140.dp else 96.dp)
            .cardClickable(onClick)
            .clip(shape)
            .background(BoophisColors.SurfaceHigh.copy(alpha = 0.78f))
            .border(if (last) 2.dp else 1.dp, if (last) BoophisColors.Accent else BoophisColors.Edge, shape)
            .padding(horizontal = if (mode.isCar) 24.dp else 18.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(if (mode.isCar) 76.dp else 56.dp).clip(RoundedCornerShape(50))
                .background(BoophisColors.AccentBrush),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(if (mode.isCar) 40.dp else 30.dp), tint = BoophisColors.OnAccent)
        }
        Spacer(Modifier.width(if (mode.isCar) 20.dp else 16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                subtitle, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Jellyfin "Streaming data": Original / Data saver / Max savings, with this month's streamed total
 * so a capped hotspot plan stays in view. Phone and car (big targets in the car).
 */
@Composable
private fun StreamingDataChoice(sources: app.boophis.model.SourceManager, streamed: kotlinx.coroutines.flow.StateFlow<Long>?, mode: LayoutMode) {
    val quality by sources.streamQuality.collectAsState()
    val used = streamed?.collectAsState()?.value
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("Streaming data")
        val options = app.boophis.model.StreamQuality.entries
        if (mode.isCar) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                options.forEach { q -> QualityOption(q, q == quality, Modifier.weight(1f)) { sources.setStreamQuality(q) } }
            }
        } else {
            options.forEach { q -> QualityOption(q, q == quality, Modifier.fillMaxWidth()) { sources.setStreamQuality(q) } }
        }
        val note = buildString {
            if (used != null) append("Streamed from Jellyfin this month: ${formatBytes(used)}. ")
            append("Downloads keep full quality and use Wi-Fi only.")
        }
        Text(note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun QualityOption(q: app.boophis.model.StreamQuality, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val mode = LocalLayoutMode.current
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .heightIn(min = mode.target)
            .clip(shape)
            .background(if (selected) BoophisColors.Accent.copy(alpha = 0.16f) else BoophisColors.SurfaceHigh.copy(alpha = 0.78f), shape)
            .border(if (selected) 2.dp else 1.dp, if (selected) BoophisColors.Accent else BoophisColors.Edge, shape)
            .cardClickable(onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(q.title, style = MaterialTheme.typography.titleMedium, color = if (selected) BoophisColors.Accent else MaterialTheme.colorScheme.onSurface)
        Text(
            q.detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = if (mode.isCar) 2 else 1, overflow = TextOverflow.Ellipsis,
        )
    }
}
