// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.boophis.model.*
import app.boophis.model.rules.ResumePolicy

@Composable
internal fun HomeScreen(actions: Actions, mode: LayoutMode) {
    val library = actions.deps.library
    val feed by remember(library) { library.home() }.collectOrNull()
    val scan by library.scanState.collectAsState()
    HomeContent(feed, scan, actions, mode)
}

@Composable
internal fun HomeContent(feed: HomeFeed?, scan: ScanState, actions: Actions, mode: LayoutMode) {
    val scanning = scan is ScanState.Scanning
    val nav = actions.nav
    val sources = actions.deps.sources
    val account = sources?.jellyfin?.collectAsState()?.value
    val activeKind = sources?.active?.collectAsState()?.value ?: SourceKind.LOCAL
    /** Non-null while browsing the Jellyfin source. */
    val jf = account?.takeIf { activeKind == SourceKind.JELLYFIN }
    val statusText = libraryStatusText(scan, feed, rememberNow()).let { t ->
        if (jf == null) t else jf.serverName + " · " + t.replace("Update failed", "Offline, showing the saved library")
    }
    val onStatusClick: (() -> Unit)? = if (jf == null) ({ nav.open(Route.LibraryFolders) }) else null
    /** Phone: Sources when Jellyfin is signed in, otherwise "Connect Jellyfin". */
    val onSources: (() -> Unit)? = when {
        sources == null -> null
        account != null -> actions::showSources
        else -> ({ nav.open(Route.JellyfinSignIn) })
    }

    @Composable
    fun TopBar() {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = mode.gutter).heightIn(min = mode.target),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Frog(FrogArt.Head, Modifier.size(if (mode.isCar) 44.dp else 34.dp), idle = FrogIdle.BlinkOnly, react = LocalFrogFound.current)
                Spacer(Modifier.width(10.dp))
                Text(
                    "Boophis", Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge.copy(brush = BoophisColors.AccentBrushH),
                )
                IconButton({ nav.open(Route.Search) }) { Icon(Icons.Filled.Search, "Search") }
                if (onSources != null) {
                    IconButton(onSources) { Icon(Icons.Filled.Dns, if (account != null) "Sources" else "Connect Jellyfin") }
                }
                IconButton(actions::rescan) { Icon(Icons.Filled.Refresh, "Refresh library") }
                IconButton({ nav.open(Route.About) }) { Icon(Icons.Filled.Info, "About") }
            }
            ScanBar(scanning)
            LibraryStatusLine(statusText, Modifier.padding(bottom = 4.dp), onStatusClick)
        }
    }

    if (feed == null) {
        HomeSkeleton(mode)
        return
    }
    if (feed.isLibraryEmpty) {
        Column(Modifier.fillMaxSize()) {
            if (mode.isCar) ScanBar(scanning) else TopBar()
            CarReadyCard(actions.deps.carReady, Modifier.padding(vertical = 8.dp))
            if (jf != null) {
                val err = (scan as? ScanState.Idle)?.last?.error
                EmptyStateLayout(
                    title = when {
                        scanning -> "Loading ${jf.serverName}…"
                        err != null -> "Can't reach ${jf.serverName}"
                        else -> "Nothing on ${jf.serverName} yet"
                    },
                    body = err ?: "Boophis shows the movies and shows in your Jellyfin libraries.",
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        BoophisButton(if (scanning) "Updating…" else "Try again", actions::rescan, icon = Icons.Filled.Refresh)
                        BoophisButton("Sources", actions::showSources, primary = false, icon = Icons.Filled.Dns)
                    }
                }
                return@Column
            }
            EmptyStateLayout(
                title = if (scanning) "Looking for your videos…" else "No videos found yet",
                body = "Boophis looks in Movies, TV and Shows folders on your phone and SD card.",
            ) {
                if (mode.isCar) {
                    BoophisButton(if (scanning) "Updating…" else "Refresh library", actions::rescan, icon = Icons.Filled.Refresh)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Add folders in Boophis on your phone", style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        BoophisButton("Choose folders", { nav.open(Route.LibraryFolders) })
                        BoophisButton("Refresh", actions::rescan, primary = false)
                    }
                }
            }
        }
        return
    }

    val wide = mode.wideWidth
    val posterHeight = mode.posterWidth * 3 / 2
    val heroes = remember(feed) { heroItems(feed, actions) }
    val sections by remember(actions.deps.library) { actions.deps.library.sections() }.collectAsState(initial = emptyList())
    var ambient by remember { mutableStateOf(heroes.firstOrNull()?.image) }

    BoxWithConstraints(Modifier.fillMaxSize()) {
    // Car screens are short and wide (800×480 … 1920×720): the spotlight takes ~60% of the visible
    // height so the first row's title still shows below it. Phone: a tall, near-square card.
    val heroHeight = if (mode.isCar) (maxHeight * 0.6f).coerceIn(210.dp, 340.dp)
    else (maxWidth * 0.95f).coerceIn(300.dp, 460.dp)
    AmbientBackground(ambient, strength = if (mode.isCar) 0.45f else 0.5f)
    ProvideEntrance {
    Column(Modifier.fillMaxSize()) {
        // Car: no title bar (the AA rail already shows the app); Rescan/About live at the bottom.
        if (!mode.isCar) TopBar() else ScanBar(scanning)
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = if (mode.isCar) 4.dp else 4.dp, bottom = listBottomPadding(mode)),
            verticalArrangement = Arrangement.spacedBy(if (mode.isCar) 24.dp else 22.dp),
        ) {
            if (!mode.isCar && actions.deps.carReady != null) item(key = "carReady") {
                CarReadyCard(actions.deps.carReady, Modifier.entrance(0))
            }
            if (heroes.isNotEmpty()) item(key = "hero") {
                HomeHero(heroes, heroHeight, { ambient = it }, Modifier.entrance(0))
            }
            if (feed.continueWatching.isNotEmpty()) item {
                MediaRow("Continue watching", 1) {
                    items(feed.continueWatching, key = { "cw${it.ref}" }) { p ->
                        val (title, sub) = when (p) {
                            is Episode -> p.showTitle to "${p.code} · ${p.title}"
                            is Movie -> p.title to remainingLabel(p.watch)
                        }
                        WideCard(
                            p.artwork.thumb ?: p.artwork.backdrop ?: p.artwork.poster, title,
                            title, sub, p.watch.progress.takeIf { it > 0f },
                            { actions.play(p.ref) }, Modifier.width(wide),
                        )
                    }
                }
            }
            // Saved on the phone: plays without data, and is what's watchable offline.
            if (feed.downloaded.isNotEmpty()) item {
                MediaRow("Downloaded", 2) {
                    items(feed.downloaded, key = { "dl${it.ref}" }) { p ->
                        val (title, sub) = when (p) {
                            is Episode -> p.showTitle to "${p.code} · ${p.title}"
                            is Movie -> p.title to (remainingLabel(p.watch) ?: formatRuntime(p.runtimeMs))
                        }
                        WideCard(
                            p.artwork.thumb ?: p.artwork.backdrop ?: p.artwork.poster, title,
                            title, sub, p.watch.progress.takeIf { ResumePolicy.hasResumePoint(p.watch) },
                            { actions.play(p.ref) }, Modifier.width(wide),
                        )
                    }
                }
            }
            if (feed.nextUp.isNotEmpty()) item {
                MediaRow("Next up", 2) {
                    items(feed.nextUp, key = { "nu${it.id}" }) { e ->
                        WideCard(
                            e.artwork.thumb ?: e.artwork.backdrop ?: e.artwork.poster, e.showTitle,
                            e.showTitle, "${e.code} · ${e.title}", null,
                            { actions.play(e.ref) }, Modifier.width(wide),
                        )
                    }
                }
            }
            // Jellyfin: the per-library "Latest in …" rows below cover this.
            if (jf == null && feed.recentlyAdded.isNotEmpty()) item {
                MediaRow("Recently added", 3) {
                    items(feed.recentlyAdded, key = { "ra${it::class.simpleName}${it.id}" }) { it ->
                        PosterCard(it, { openItem(nav, it) }, Modifier.width(mode.posterWidth))
                    }
                }
            }
            if (jf != null) {
                if (sections.isNotEmpty()) item(key = "libs") {
                    MediaRow("Libraries", 4) {
                        items(sections, key = { "lib${it.id}" }) { sec ->
                            LibraryTile(sec, Modifier.width(wide)) { nav.open(sectionRoute(sec)) }
                        }
                    }
                }
                sections.forEachIndexed { i, sec ->
                    item(key = "latest${sec.id}") { LatestRow(sec, 5 + i, actions, mode, posterHeight) }
                }
            }
            if (jf == null && feed.movies.isNotEmpty()) item {
                MediaRow("Movies", 4) {
                    items(feed.movies, key = { "m${it.id}" }) {
                        PosterCard(it, { nav.open(Route.MovieDetail(it.id)) }, Modifier.width(mode.posterWidth))
                    }
                    item { SeeAllTile(mode.posterWidth, posterHeight) { nav.open(Route.Library(Route.Library.Kind.MOVIES)) } }
                }
            }
            if (jf == null && feed.shows.isNotEmpty()) item {
                MediaRow("Shows", 5) {
                    items(feed.shows, key = { "s${it.id}" }) {
                        PosterCard(it, { nav.open(Route.ShowDetail(it.id)) }, Modifier.width(mode.posterWidth))
                    }
                    item { SeeAllTile(mode.posterWidth, posterHeight) { nav.open(Route.Library(Route.Library.Kind.SHOWS)) } }
                }
            }
            if (mode.isCar) item {
                Column {
                    LibraryStatusLine(statusText, car = true)
                    Row(Modifier.padding(horizontal = mode.gutter), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (account != null) BoophisTextButton("Sources", actions::showSources, icon = Icons.Filled.Dns)
                        BoophisTextButton(if (scanning) "Updating…" else "Refresh library", actions::rescan, icon = Icons.Filled.Refresh)
                        BoophisTextButton("About", { nav.open(Route.About) }, icon = Icons.Filled.Info)
                    }
                }
            }
        }
    }
    }
    }
}

/** Thin animated gradient bar while a scan runs (keeps its height so content doesn't jump). */
@Composable
internal fun ScanBar(scanning: Boolean) {
    Box(Modifier.fillMaxWidth().height(3.dp)) {
        androidx.compose.animation.AnimatedVisibility(
            scanning, enter = androidx.compose.animation.fadeIn(), exit = androidx.compose.animation.fadeOut(),
        ) {
            LinearProgressIndicator(
                Modifier.fillMaxWidth().height(3.dp),
                color = BoophisColors.Accent, trackColor = BoophisColors.Accent2.copy(alpha = 0.2f),
            )
        }
    }
}

/** Shimmering placeholders shaped like the real Home while the first feed loads. */
@Composable
private fun HomeSkeleton(mode: LayoutMode) {
    BoxWithConstraints(Modifier.fillMaxSize().background(BoophisColors.Background)) {
        val heroHeight = if (mode.isCar) (maxHeight * 0.6f).coerceIn(210.dp, 340.dp)
        else (maxWidth * 0.95f).coerceIn(300.dp, 460.dp)
        Column(
            Modifier.fillMaxSize().padding(top = if (mode.isCar) 8.dp else mode.target + 8.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Box(
                Modifier.padding(horizontal = mode.gutter).fillMaxWidth().height(heroHeight)
                    .clip(RoundedCornerShape(20.dp)).shimmer(),
            )
            Box(Modifier.padding(horizontal = mode.gutter).width(180.dp).height(24.dp).clip(RoundedCornerShape(50)).shimmer())
            Row(Modifier.padding(horizontal = mode.gutter), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                repeat(6) {
                    Box(Modifier.width(mode.posterWidth).aspectRatio(2f / 3f).clip(CardShape).shimmer())
                }
            }
        }
    }
}

internal fun sectionRoute(sec: LibrarySection) = Route.Library(
    kind = when (sec.kind) {
        SectionKind.MOVIES -> Route.Library.Kind.MOVIES
        SectionKind.SHOWS -> Route.Library.Kind.SHOWS
        SectionKind.MIXED -> Route.Library.Kind.MIXED
    },
    sectionId = sec.id,
    title = sec.name,
)

/** "Latest in <library>": newest 20, then See all → that library's grid. */
@Composable
private fun LatestRow(sec: LibrarySection, index: Int, actions: Actions, mode: LayoutMode, posterHeight: androidx.compose.ui.unit.Dp) {
    val library = actions.deps.library
    val all by remember(library, sec.id) { library.sectionItems(sec.id) }.collectAsState(initial = emptyList())
    val latest = remember(all) { all.sortedByDescending { it.addedAt }.take(20) }
    if (latest.isEmpty()) return
    MediaRow("Latest in ${sec.name}", index) {
        items(latest, key = { "l${sec.id}${it::class.simpleName}${it.id}" }) {
            PosterCard(it, { openItem(actions.nav, it) }, Modifier.width(mode.posterWidth))
        }
        item { SeeAllTile(mode.posterWidth, posterHeight) { actions.nav.open(sectionRoute(sec)) } }
    }
}

/** A library: its 16:9 picture (or a gradient) with the name and count over it. */
@Composable
private fun LibraryTile(sec: LibrarySection, modifier: Modifier, onClick: () -> Unit) {
    val car = LocalLayoutMode.current.isCar
    Box(modifier.aspectRatio(16f / 9f).cardClickable(onClick).artFrame()) {
        ArtImage(sec.artwork, sec.name, Modifier.fillMaxSize(), showTitle = false)
        Box(
            Modifier.matchParentSize().background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    0.35f to androidx.compose.ui.graphics.Color.Transparent,
                    1f to androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.75f),
                ),
            ),
        )
        Column(Modifier.align(Alignment.BottomStart).padding(if (car) 14.dp else 10.dp)) {
            Text(
                sec.name, style = MaterialTheme.typography.titleMedium, color = androidx.compose.ui.graphics.Color.White,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            Text(
                when (sec.kind) {
                    SectionKind.MOVIES -> countLabel(sec.itemCount, "movie", "movies")
                    SectionKind.SHOWS -> countLabel(sec.itemCount, "show", "shows")
                    SectionKind.MIXED -> countLabel(sec.itemCount, "title", "titles")
                }, style = MaterialTheme.typography.bodyMedium,
                color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.8f),
            )
        }
    }
}

internal fun openItem(nav: BoophisNavigator, item: LibraryItem) {
    when (item) {
        is Movie -> nav.open(Route.MovieDetail(item.id))
        is Show -> nav.open(Route.ShowDetail(item.id))
    }
}

private fun remainingLabel(w: WatchState): String? {
    val left = w.durationMs - w.positionMs
    if (w.durationMs <= 0 || ResumePolicy.resumePosition(w) == null) return null
    return formatRuntime(left)?.let { "$it left" }
}
