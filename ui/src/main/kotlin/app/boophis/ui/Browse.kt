// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.ui

import app.boophis.model.Episode
import app.boophis.model.LibraryItem
import app.boophis.model.Movie
import app.boophis.model.Show
import java.text.Normalizer

/** Library grid ordering. [label] is what the sort chip says. */
internal enum class LibrarySort(val label: String) {
    TITLE("A–Z"),
    ADDED("Recently added"),
    YEAR("Newest"),
    RATING("Top rated"),
    ;

    fun next(): LibrarySort = entries[(ordinal + 1) % entries.size]
}

internal object Browse {
    fun year(item: LibraryItem): Int? = when (item) {
        is Movie -> item.year
        is Show -> item.year
    }

    fun rating(item: LibraryItem): Float? = when (item) {
        is Movie -> item.rating
        is Show -> item.rating
    }

    fun genres(item: LibraryItem): List<String> = when (item) {
        is Movie -> item.genres
        is Show -> item.genres
    }

    fun unwatched(item: LibraryItem): Boolean = when (item) {
        is Movie -> !item.watch.watched
        is Show -> item.unwatchedCount > 0
    }

    /** Genres with how many items carry them, most common first. */
    fun genreCounts(items: List<LibraryItem>): List<Pair<String, Int>> =
        items.flatMap { genres(it).distinct() }.groupingBy { it }.eachCount()
            .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key to it.value }

    fun apply(items: List<LibraryItem>, sort: LibrarySort, unwatchedOnly: Boolean, genre: String?): List<LibraryItem> {
        // Punctuation-blind, so "*batteries not included" files under B and the A–Z rail stays in order.
        val byTitle: Comparator<LibraryItem> = compareBy { titleKey(it) }
        val filtered = items.filter { (!unwatchedOnly || unwatched(it)) && (genre == null || genre in genres(it)) }
        return when (sort) {
            LibrarySort.TITLE -> filtered.sortedWith(byTitle)
            LibrarySort.ADDED -> filtered.sortedWith(compareByDescending<LibraryItem> { it.addedAt }.then(byTitle))
            LibrarySort.YEAR -> filtered.sortedWith(compareByDescending<LibraryItem> { year(it) ?: Int.MIN_VALUE }.then(byTitle))
            LibrarySort.RATING -> filtered.sortedWith(compareByDescending<LibraryItem> { rating(it) ?: -1f }.then(byTitle))
        }
    }

    /** A–Z sort key: [normalize]d sort title (digits sort before letters). */
    fun titleKey(item: LibraryItem): String = normalize(item.sortTitle)

    /** Jump-bar letter for an item sorted A–Z: A–Z, or "#" for digits and symbols. */
    fun letter(item: LibraryItem): Char {
        val c = normalize(item.sortTitle).firstOrNull() ?: return '#'
        return if (c in 'a'..'z') c.uppercaseChar() else '#'
    }

    // ---- search ----

    data class Results(val movies: List<Movie>, val shows: List<Show>, val episodes: List<Episode>) {
        val isEmpty: Boolean get() = movies.isEmpty() && shows.isEmpty() && episodes.isEmpty()
    }

    /** Lowercase, accents removed, punctuation turned into spaces, single-spaced. */
    fun normalize(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase()
            .replace("&", " and ")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()

    /**
     * Every query word must appear in the title. Titles that start with the query rank first, then
     * titles with a word starting with the first query word, then the rest; ties go A–Z.
     * Episodes match on their own title, or on "show title + S01E02" when the query goes beyond the show's name.
     */
    fun search(query: String, movies: List<Movie>, shows: List<Show>, episodes: List<Episode>, episodeCap: Int = 40): Results {
        val q = normalize(query)
        if (q.isEmpty()) return Results(emptyList(), emptyList(), emptyList())
        val words = q.split(' ')
        fun rank(title: String): Int? {
            val t = normalize(title)
            if (words.any { it !in t }) return null
            return when {
                t.startsWith(q) -> 0
                t.split(' ').any { it.startsWith(words[0]) } -> 1
                else -> 2
            }
        }
        fun <T : Any> pick(list: List<T>, text: (T) -> String, sortKey: (T) -> String): List<T> =
            list.mapNotNull { x -> rank(text(x))?.let { x to it } }
                .sortedWith(compareBy<Pair<T, Int>> { it.second }.thenBy(String.CASE_INSENSITIVE_ORDER) { sortKey(it.first) })
                .map { it.first }
        return Results(
            movies = pick(movies, { it.title }, { it.sortTitle }),
            shows = pick(shows, { it.title }, { it.sortTitle }),
            // An episode matches on its own title, or on "show + code" when the query says more than the
            // show's name (typing a show's name finds the show, not 300 of its episodes).
            episodes = episodes.mapNotNull { e ->
                val own = rank(e.title)
                val withShow = if (rank(e.showTitle) == null) rank("${e.showTitle} ${e.code}") else null
                (own ?: withShow?.plus(3))?.let { e to it }
            }.sortedWith(compareBy<Pair<Episode, Int>> { it.second }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.first.showTitle + it.first.code })
                .map { it.first }.take(episodeCap),
        )
    }
}
