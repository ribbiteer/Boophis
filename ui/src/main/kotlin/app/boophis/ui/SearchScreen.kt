// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.boophis.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Phone only: titles of movies, shows and episodes in the active source. Runs on the phone, no server calls. */
@Composable
internal fun SearchScreen(actions: Actions) {
    val mode = LocalLayoutMode.current
    val library = actions.deps.library
    val movies by remember(library) { library.movies() }.collectAsState(initial = emptyList())
    val shows by remember(library) { library.shows() }.collectAsState(initial = emptyList())
    val episodes by remember(library) { library.episodes() }.collectAsState(initial = emptyList())
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<Browse.Results?>(null) }
    LaunchedEffect(query, movies, shows, episodes) {
        delay(150) // let typing settle; 8,000+ episodes take a few ms to scan
        results = if (query.isBlank()) null else withContext(Dispatchers.Default) { Browse.search(query, movies, shows, episodes) }
    }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(Unit) { focus.requestFocus() }

    Box(Modifier.fillMaxSize()) {
        AmbientBackground(null, strength = 0.5f)
        LazyColumn(
            Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(bottom = listBottomPadding(mode)),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            item(key = "bar") {
                Row(
                    Modifier.padding(horizontal = mode.gutter).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BackButton({ actions.nav.back() })
                    OutlinedTextField(
                        query, { query = it },
                        Modifier.weight(1f).focusRequester(focus),
                        placeholder = { Text("Movies, shows, episodes") },
                        leadingIcon = { Icon(Icons.Filled.Search, null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) IconButton({ query = "" }) { Icon(Icons.Filled.Close, "Clear") }
                        },
                        singleLine = true,
                        shape = CardShape,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                    )
                }
            }
            val r = results
            when {
                r == null -> item(key = "hint") {
                    Text(
                        "Type part of a title. Episodes match on their own title, the show's name or a code like S02E05.",
                        Modifier.padding(horizontal = mode.gutter),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                r.isEmpty -> item(key = "none") {
                    Text(
                        "Nothing called “${query.trim()}”.",
                        Modifier.padding(horizontal = mode.gutter),
                        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                else -> {
                    if (r.movies.isNotEmpty()) item(key = "m") {
                        MediaRow("Movies · ${r.movies.size}", 0) {
                            items(r.movies.take(60), key = { "m${it.id}" }) {
                                PosterCard(it, { actions.nav.open(Route.MovieDetail(it.id)) }, Modifier.width(mode.posterWidth), it.year?.toString())
                            }
                        }
                    }
                    if (r.shows.isNotEmpty()) item(key = "s") {
                        MediaRow("Shows · ${r.shows.size}", 1) {
                            items(r.shows.take(60), key = { "s${it.id}" }) {
                                PosterCard(it, { actions.nav.open(Route.ShowDetail(it.id)) }, Modifier.width(mode.posterWidth), it.year?.toString())
                            }
                        }
                    }
                    if (r.episodes.isNotEmpty()) {
                        item(key = "eh") { SectionTitle("Episodes", Modifier.padding(horizontal = mode.gutter)) }
                        items(r.episodes, key = { "e${it.id}" }) { e ->
                            EpisodeResult(e) {
                                actions.nav.open(Route.ShowDetail(e.showId, focusEpisodeId = e.id))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EpisodeResult(e: Episode, onClick: () -> Unit) {
    val mode = LocalLayoutMode.current
    Row(
        Modifier.padding(horizontal = mode.gutter).fillMaxWidth().cardClickable(onClick).padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.width(132.dp).aspectRatio(16f / 9f).artFrame()) {
            ArtImage(e.artwork.thumb ?: e.artwork.backdrop, e.title, Modifier.fillMaxSize(), showTitle = false)
        }
        Column(Modifier.weight(1f)) {
            Text(e.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${e.code} · ${e.showTitle}", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
