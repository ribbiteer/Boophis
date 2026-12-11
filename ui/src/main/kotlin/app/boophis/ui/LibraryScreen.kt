// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.boophis.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

@Composable
internal fun LibraryScreen(route: Route.Library, actions: Actions) {
    val mode = LocalLayoutMode.current
    val library = actions.deps.library
    val items: List<LibraryItem>? by remember(library, route) { itemsFor(library, route) }.collectOrNull()
    LibraryContent(route, items, actions, mode)
}

private fun itemsFor(library: MediaLibrary, route: Route.Library): Flow<List<LibraryItem>> {
    val section = route.sectionId
    return when {
    section != null -> library.sectionItems(section)
    route.kind == Route.Library.Kind.MOVIES -> library.movies()
    route.kind == Route.Library.Kind.SHOWS -> library.shows()
    else -> combine(library.movies(), library.shows()) { m, s -> m + s }
    }
}

internal fun libraryTitle(route: Route.Library): String = route.title ?: when (route.kind) {
    Route.Library.Kind.MOVIES -> "Movies"
    Route.Library.Kind.SHOWS -> "Shows"
    Route.Library.Kind.MIXED -> "Library"
}

private fun countText(items: List<LibraryItem>): String {
    val movies = items.count { it is Movie }
    val shows = items.size - movies
    return listOfNotNull(
        movies.takeIf { it > 0 }?.let { countLabel(it, "movie", "movies") },
        shows.takeIf { it > 0 }?.let { countLabel(it, "show", "shows") },
    ).joinToString(" · ").ifEmpty { "Nothing here" }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryContent(route: Route.Library, items: List<LibraryItem>?, actions: Actions, mode: LayoutMode) {
    var sort by rememberSaveable { mutableStateOf(LibrarySort.TITLE) }
    var unwatchedOnly by rememberSaveable { mutableStateOf(false) }
    var genre by rememberSaveable { mutableStateOf<String?>(null) }
    var genresOpen by rememberSaveable { mutableStateOf(false) }
    var jumpOpen by rememberSaveable { mutableStateOf(false) }
    val all = items.orEmpty()
    val shown = remember(all, sort, unwatchedOnly, genre) { Browse.apply(all, sort, unwatchedOnly, genre) }
    val genres = remember(all) { Browse.genreCounts(all) }
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    // Phone, A–Z, long lists: a letter rail on the right jumps through the grid.
    val showRail = !mode.isCar && sort == LibrarySort.TITLE && shown.size > 40

    BoxWithConstraints(Modifier.fillMaxSize()) {
    AmbientBackground(all.firstOrNull()?.artwork?.let { it.backdrop ?: it.poster }, strength = if (mode.isCar) 0.35f else 0.5f)
    LazyVerticalGrid(
        columns = if (mode.isCar) {
            GridCells.Fixed(carGridColumns(maxWidth.value, maxHeight.value, mode.gutter.value, 20f))
        } else {
            GridCells.Adaptive(92.dp) // three across on a phone, like Jellyfin
        },
        state = grid,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = mode.gutter, end = if (showRail) mode.gutter + 18.dp else mode.gutter, bottom = listBottomPadding(mode),
        ),
        horizontalArrangement = Arrangement.spacedBy(if (mode.isCar) 20.dp else 10.dp),
        verticalArrangement = Arrangement.spacedBy(if (mode.isCar) 20.dp else 14.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }, key = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ScreenHeader(libraryTitle(route), { actions.nav.back() })
                if (items != null) {
                    val count = if (shown.size == all.size) countText(all) else "${shown.size} of ${countText(all)}"
                    Text(
                        count, style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(if (mode.isCar) 14.dp else 8.dp),
                ) {
                    BrowseChip(sort.label, Icons.AutoMirrored.Filled.Sort, selected = sort != LibrarySort.TITLE) {
                        sort = sort.next()
                        scope.launch { grid.scrollToItem(0) }
                    }
                    BrowseChip("Unwatched", if (unwatchedOnly) Icons.Filled.Check else Icons.Filled.VisibilityOff, selected = unwatchedOnly) {
                        unwatchedOnly = !unwatchedOnly
                    }
                    if (genres.isNotEmpty()) {
                        BrowseChip(
                            genre ?: "Genres", if (genresOpen) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            selected = genre != null,
                        ) { genresOpen = !genresOpen; jumpOpen = false }
                    }
                    // Car: no rail (too small to hit); a letter grid with car-sized targets instead.
                    if (mode.isCar && sort == LibrarySort.TITLE && shown.size > 30) {
                        BrowseChip("Jump to", if (jumpOpen) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, selected = false) {
                            jumpOpen = !jumpOpen; genresOpen = false
                        }
                    }
                }
                if (jumpOpen) {
                    val first = remember(shown) {
                        val m = HashMap<Char, Int>()
                        shown.forEachIndexed { i, it -> m.putIfAbsent(Browse.letter(it), i) }
                        m
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RAIL.filter { it in first }.forEach { c ->
                            BrowseChip(c.toString(), null, selected = false) {
                                jumpOpen = false
                                scope.launch { grid.scrollToItem(first.getValue(c) + 1) }
                            }
                        }
                    }
                }
                if (genresOpen) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(if (mode.isCar) 12.dp else 8.dp),
                        verticalArrangement = Arrangement.spacedBy(if (mode.isCar) 12.dp else 8.dp),
                    ) {
                        BrowseChip("All genres", null, selected = genre == null) { genre = null; genresOpen = false }
                        genres.forEach { (g, n) ->
                            BrowseChip("$g  $n", null, selected = genre == g) {
                                genre = if (genre == g) null else g
                                genresOpen = false
                                scope.launch { grid.scrollToItem(0) }
                            }
                        }
                    }
                }
            }
        }
        if (items != null && shown.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "empty") {
                Text(
                    if (all.isEmpty()) "Nothing in this library yet." else "Nothing matches these filters.",
                    Modifier.padding(vertical = 24.dp), style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        itemsIndexed(shown, key = { _, it -> "${it::class.simpleName}${it.id}" }) { i, it ->
            val sub = if (mode.isCar) null else when (sort) {
                LibrarySort.RATING -> Browse.rating(it)?.let { r -> "★ %.1f".format(r) } ?: Browse.year(it)?.toString()
                else -> Browse.year(it)?.toString()
            }
            PosterCard(it, { openItem(actions.nav, it) }, Modifier.entrance(1 + i), subtitle = sub)
        }
    }
    if (showRail) {
        LetterRail(
            // Starts below the header and chips, so it never covers them.
            shown, Modifier.align(Alignment.TopEnd).padding(top = 190.dp, bottom = 24.dp, end = 2.dp).fillMaxHeight(),
        ) { index -> scope.launch { grid.scrollToItem(index + 1) } } // +1: the header item
    }
    }
}

private val RAIL = listOf('#') + ('A'..'Z')

/** Pill chip for sort/filter. Car: 76 dp tall like every car target. */
@Composable
internal fun BrowseChip(text: String, icon: ImageVector?, selected: Boolean, onClick: () -> Unit) {
    val mode = LocalLayoutMode.current
    val shape = RoundedCornerShape(50)
    val source = remember { MutableInteractionSource() }
    Row(
        Modifier.heightIn(min = if (mode.isCar) 76.dp else 40.dp)
            .pressScale(source, 0.94f)
            .clip(shape)
            .background(if (selected) BoophisColors.Accent.copy(alpha = 0.22f) else BoophisColors.SurfaceHigh.copy(alpha = 0.78f))
            .border(1.dp, if (selected) BoophisColors.Accent else BoophisColors.Edge, shape)
            .clickable(source, null, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (mode.isCar) 24.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(if (mode.isCar) 30.dp else 18.dp), tint = if (selected) BoophisColors.Accent else BoophisColors.TextPrimary)
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text, style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false,
            color = if (selected) BoophisColors.Accent else BoophisColors.TextPrimary,
        )
    }
}

/** A–Z rail: tap or drag a letter to jump to the first title with it. Only letters present are listed. */
@Composable
private fun LetterRail(items: List<LibraryItem>, modifier: Modifier, onJump: (Int) -> Unit) {
    val firstIndex = remember(items) {
        val m = HashMap<Char, Int>()
        items.forEachIndexed { i, it -> m.putIfAbsent(Browse.letter(it), i) }
        m
    }
    val letters = remember(firstIndex) { RAIL.filter { it in firstIndex } }
    var height by remember { mutableIntStateOf(1) }
    var active by remember { mutableStateOf<Char?>(null) }
    fun at(y: Float) {
        if (letters.isEmpty()) return
        val idx = (y / height * letters.size).toInt().coerceIn(0, letters.lastIndex)
        val c = letters[idx]
        if (c != active) {
            active = c
            firstIndex[c]?.let(onJump)
        }
    }
    Column(
        modifier.width(22.dp)
            .onSizeChanged { height = it.height.coerceAtLeast(1) }
            .clip(RoundedCornerShape(50))
            .background(BoophisColors.SurfaceHigh.copy(alpha = 0.55f))
            .pointerInput(letters) { detectTapGestures { at(it.y); active = null } }
            .pointerInput(letters) {
                detectVerticalDragGestures(onDragEnd = { active = null }, onDragCancel = { active = null }) { change, _ -> at(change.position.y) }
            }
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly,
    ) {
        letters.forEach { c ->
            Text(
                c.toString(), maxLines = 1,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = if (c == active) FontWeight.Black else FontWeight.Bold),
                color = if (c == active) BoophisColors.Accent else BoophisColors.TextSecondary,
                overflow = TextOverflow.Clip,
            )
        }
    }
}

/**
 * Car grid columns, in plain dp so it can be unit-tested. As many columns as fit at 124 dp, like
 * `GridCells.Adaptive(124.dp)`. On short screens (6-inch units, about 360 dp tall) it adds columns,
 * with cards no narrower than 100 dp, until a whole first row (poster and title) fits under the
 * header without scrolling.
 */
internal fun carGridColumns(widthDp: Float, heightDp: Float, gutterDp: Float, spacingDp: Float): Int {
    val avail = widthDp - 2 * gutterDp + spacingDp
    fun fit(card: Float) = (avail / (card + spacingDp)).toInt().coerceAtLeast(1)
    val maxCard = (heightDp - CAR_GRID_ROW_CHROME_DP) * 2f / 3f
    var n = fit(124f)
    while (n < fit(100f) && avail / n - spacingDp > maxCard) n++
    return n
}

/** Header above the first row plus the title under a poster, in dp (measured on the DHU). */
private const val CAR_GRID_ROW_CHROME_DP = 144f
