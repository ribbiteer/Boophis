// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Login
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.boophis.model.JellyfinServerInfo
import app.boophis.model.QuickConnectCode
import app.boophis.model.Route
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Phone only: find a Jellyfin server, then sign in with a password or Quick Connect. */
@Composable
internal fun JellyfinSignInScreen(actions: Actions) {
    val sources = actions.deps.sources ?: return
    val mode = LocalLayoutMode.current
    val scope = rememberCoroutineScope()

    var address by rememberSaveable { mutableStateOf("") }
    var server by remember { mutableStateOf<JellyfinServerInfo?>(null) }
    var user by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var quick by remember { mutableStateOf<QuickConnectCode?>(null) }
    var quickJob by remember { mutableStateOf<Job?>(null) }

    fun done() = actions.nav.replaceAll(Route.Sources, Route.Home)

    fun check() {
        if (busy) return
        busy = true; error = null
        scope.launch {
            sources.checkServer(address)
                .onSuccess { server = it }
                .onFailure { error = it.message ?: "Can't reach the server." }
            busy = false
        }
    }

    fun signIn() {
        val s = server ?: return
        if (busy || user.isBlank()) return
        busy = true; error = null
        scope.launch {
            sources.signIn(s, user, password)
                .onSuccess { password = ""; done() }
                .onFailure { error = it.message ?: "Sign-in failed." }
            busy = false
        }
    }

    fun startQuick() {
        val s = server ?: return
        if (busy) return
        busy = true; error = null
        quickJob = scope.launch {
            val code = sources.startQuickConnect(s).getOrElse { error = it.message; busy = false; return@launch }
            quick = code
            sources.awaitQuickConnect(s, code)
                .onSuccess { done() }
                .onFailure { error = it.message ?: "Quick Connect failed." }
            quick = null
            busy = false
        }
    }

    Box(Modifier.fillMaxSize()) {
        AmbientBackground(null, strength = 0.6f)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding()
                .padding(horizontal = mode.gutter).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ScreenHeader("Connect Jellyfin", {
                quickJob?.cancel()
                actions.nav.back()
            })
            Text(
                "Boophis streams from your own Jellyfin server. Use the address you open Jellyfin with; " +
                    "away from home it has to be reachable over the internet (or your VPN).",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val s = server
            if (s == null) {
                OutlinedTextField(
                    address, { address = it; error = null },
                    Modifier.fillMaxWidth(),
                    label = { Text("Server address") },
                    placeholder = { Text("jellyfin.example.com or 192.168.1.20:8096") }, // example LAN address. identity-scan: allow
                    singleLine = true,
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onGo = { check() }),
                )
                BoophisButton(if (busy) "Looking…" else "Continue", ::check, icon = Icons.Filled.Dns)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.name, style = MaterialTheme.typography.titleLarge)
                        Text(
                            "${s.url}${if (s.version.isNotEmpty()) " · Jellyfin ${s.version}" else ""}",
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (quick == null) BoophisTextButton("Change", {
                        server = null; error = null
                    })
                }
                val q = quick
                if (q != null) {
                    SectionTitle("Quick Connect")
                    Text(
                        "In Jellyfin on another device, open your profile → Quick Connect and enter:",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        q.code, style = MaterialTheme.typography.displayMedium.copy(
                            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, letterSpacing = 6.sp,
                        ),
                        color = BoophisColors.Accent,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        GlowSpinner(Modifier.size(28.dp), stroke = 3.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Waiting for approval…", style = MaterialTheme.typography.bodyLarge)
                    }
                    BoophisButton("Cancel", {
                        quickJob?.cancel(); quick = null; busy = false
                    }, primary = false)
                } else {
                    OutlinedTextField(
                        user, { user = it; error = null }, Modifier.fillMaxWidth(),
                        label = { Text("User name") }, singleLine = true, enabled = !busy,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next, autoCorrectEnabled = false),
                    )
                    OutlinedTextField(
                        password, { password = it; error = null }, Modifier.fillMaxWidth(),
                        label = { Text("Password") }, singleLine = true, enabled = !busy,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { signIn() }),
                        trailingIcon = {
                            IconButton({ showPassword = !showPassword }) {
                                Icon(
                                    if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    if (showPassword) "Hide password" else "Show password",
                                )
                            }
                        },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        BoophisButton(if (busy) "Signing in…" else "Sign in", ::signIn, icon = Icons.Filled.Login)
                        BoophisButton("Quick Connect", ::startQuick, primary = false)
                    }
                }
            }
            error?.let {
                Text(it, style = MaterialTheme.typography.bodyLarge, color = BoophisColors.Coral)
            }
        }
    }
}
