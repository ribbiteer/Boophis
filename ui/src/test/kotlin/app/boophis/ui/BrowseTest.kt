// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.ui

import app.boophis.model.Episode
import app.boophis.model.MediaFile
import app.boophis.model.Movie
import app.boophis.model.Show
import app.boophis.model.WatchState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowseTest {
    private fun movie(id: Long, title: String, year: Int? = null, added: Long = 0, rating: Float? = null, genres: List<String> = emptyList(), watched: Boolean = false) =
        Movie(id, title, year = year, addedAt = added, rating = rating, genres = genres, file = MediaFile("/$id", 0, 0), watch = WatchState(watched = watched))

    private val harbor = movie(1, "Paper Harbor", 2021, added = 30, rating = 7f, genres = listOf("Drama"))
    private val orchard = movie(2, "Midnight Orchard", 2018, added = 10, rating = 8.5f, genres = listOf("Drama", "Mystery"), watched = true)
    private val engine = movie(3, "The Quiet Engine", 2023, added = 20, genres = listOf("Sci-Fi"))
    private val amelie = movie(4, "Amélie & Friends", 2001)
    private val show = Show(10, "Saltmarsh Station", unwatchedCount = 0)
    private val ep = Episode(20, 10, "Saltmarsh Station", 1, 2, title = "Late Arrival", file = MediaFile("/e", 0, 0))

    @Test fun sortsAndFilters() {
        val all = listOf(harbor, orchard, engine)
        assertEquals(listOf(orchard, harbor, engine), Browse.apply(all, LibrarySort.TITLE, false, null))
        assertEquals(listOf(harbor, engine, orchard), Browse.apply(all, LibrarySort.ADDED, false, null))
        assertEquals(listOf(engine, harbor, orchard), Browse.apply(all, LibrarySort.YEAR, false, null))
        assertEquals(listOf(orchard, harbor, engine), Browse.apply(all, LibrarySort.RATING, false, null))
        assertEquals(listOf(harbor, engine), Browse.apply(all, LibrarySort.TITLE, true, null))
        assertEquals(listOf(orchard, harbor), Browse.apply(all, LibrarySort.TITLE, false, "Drama"))
        assertEquals(listOf("Drama" to 2, "Mystery" to 1, "Sci-Fi" to 1), Browse.genreCounts(all))
    }

    @Test fun sortCycles() {
        assertEquals(LibrarySort.ADDED, LibrarySort.TITLE.next())
        assertEquals(LibrarySort.TITLE, LibrarySort.RATING.next())
    }

    @Test fun searchMatchesWordsAccentsAndRanksPrefixFirst() {
        val movies = listOf(harbor, orchard, engine, amelie)
        assertEquals(listOf(engine), Browse.search("quiet", movies, emptyList(), emptyList()).movies)
        assertEquals(listOf(amelie), Browse.search("amelie and", movies, emptyList(), emptyList()).movies)
        // "or" starts "Orchard" (rank 1) and is inside "Harbor" (rank 2).
        assertEquals(listOf(orchard, harbor), Browse.search("or", movies, emptyList(), emptyList()).movies)
        assertTrue(Browse.search("  ", movies, emptyList(), emptyList()).isEmpty)
    }

    @Test fun episodesMatchShowTitleAndCode() {
        val r = Browse.search("saltmarsh s01e02", emptyList(), listOf(show), listOf(ep))
        assertEquals(listOf(ep), r.episodes)
        assertEquals(emptyList<Show>(), r.shows) // "s01e02" isn't in the show title
        assertEquals(listOf(ep), Browse.search("late arr", emptyList(), emptyList(), listOf(ep)).episodes)
        // The show's name alone finds the show, not every episode.
        val byName = Browse.search("saltmarsh", emptyList(), listOf(show), listOf(ep))
        assertEquals(listOf(show), byName.shows)
        assertEquals(emptyList<Episode>(), byName.episodes)
    }

    @Test fun jumpLetters() {
        assertEquals('P', Browse.letter(harbor))
        assertEquals('#', Browse.letter(movie(5, "300")))
        assertEquals('A', Browse.letter(amelie))
    }
}
