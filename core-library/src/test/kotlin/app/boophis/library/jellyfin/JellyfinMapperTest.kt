// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.library.jellyfin

import app.boophis.library.SnapshotBuilder
import app.boophis.model.TrackType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JellyfinMapperTest {
    private val api = JellyfinApi("http://jf.test:8096", JellyfinApi.ClientInfo("Phone", "dev-1", "0.2.0"), "tok")
    private val m = JellyfinMapper(api)

    private val seriesGuid = "11112222333344445555666677778888"

    private val movieJson = JSONObject(
        """
        {"Id":"0123456789abcdef0123456789abcdef","Name":"Paper Harbor","SortName":"paper harbor","Type":"Movie",
         "ProductionYear":2021,"Overview":"A harbor.","CommunityRating":7.4,"OfficialRating":"PG",
         "Genres":["Drama","Mystery"],"RunTimeTicks":66000000000,"DateCreated":"2026-11-01T10:00:00.1234567Z",
         "ImageTags":{"Primary":"ptag"},"BackdropImageTags":["btag"],"LocationType":"FileSystem",
         "UserData":{"PlaybackPositionTicks":3000000000,"Played":false,"LastPlayedDate":"2026-11-20T08:30:00.0000000Z"}}
        """,
    )

    private fun episodeJson(id: String, season: Int, ep: Int, extra: String = "") = JSONObject(
        """
        {"Id":"$id","Name":"Ep $ep","Type":"Episode","SeriesId":"$seriesGuid","SeriesName":"Saltmarsh Station",
         "ParentIndexNumber":$season,"IndexNumber":$ep,"RunTimeTicks":18000000000,
         "DateCreated":"2026-11-02T10:00:00Z","ImageTags":{"Primary":"e$ep"}$extra}
        """,
    )

    @Test fun idIsStablePositiveAndFromTheGuid() {
        val a = JellyfinMapper.idOf("0123456789abcdef0123456789abcdef")
        assertEquals(0x0123456789abcdefL, a)
        val b = JellyfinMapper.idOf("ffffffff-ffff-ffff-0000-000000000000")
        assertTrue(b >= 0)
        assertEquals(b, JellyfinMapper.idOf("ffffffffffffffff0000000000000000"))
    }

    @Test fun movieMapsMetadataArtworkStreamAndProgress() {
        val mv = m.movie(JfItem.from(movieJson))
        assertEquals("Paper Harbor", mv.title)
        assertEquals("paper harbor", mv.sortTitle)
        assertEquals(2021, mv.year)
        assertEquals(listOf("Drama", "Mystery"), mv.genres)
        assertEquals(6_600_000L, mv.runtimeMs)
        assertEquals(300_000L, mv.watch.positionMs)
        assertEquals(6_600_000L, mv.watch.durationMs)
        assertFalse(mv.watch.watched)
        assertNotNull(mv.watch.lastPlayedAt)
        assertTrue(mv.addedAt > 0)
        assertEquals("http://jf.test:8096/Videos/0123456789abcdef0123456789abcdef/stream?static=true", mv.file.path)
        assertTrue(mv.file.isRemote)
        assertTrue(mv.file.httpHeaders.getValue("Authorization").contains("Token=\"tok\""))
        assertEquals(
            "http://jf.test:8096/Items/0123456789abcdef0123456789abcdef/Images/Primary?tag=ptag&maxWidth=400&quality=90",
            mv.artwork.poster,
        )
        assertTrue(mv.artwork.backdrop!!.contains("/Images/Backdrop/0?tag=btag"))
    }

    @Test fun missingAndVirtualItemsAreNotPlayable() {
        assertTrue(JfItem.from(movieJson).playable)
        assertFalse(JfItem.from(JSONObject("""{"Id":"x","LocationType":"Virtual"}""")).playable)
        assertFalse(JfItem.from(JSONObject("""{"Id":"x","IsMissing":true}""")).playable)
    }

    @Test fun episodesFallBackToSeriesArtAndAssembleIntoAShow() {
        val show = m.show(JfItem.from(JSONObject("""{"Id":"$seriesGuid","Name":"Saltmarsh Station","ImageTags":{"Primary":"sp"},"BackdropImageTags":["sb"]}""")))
        val shows = mapOf(show.id to show)
        val e1 = m.episode(JfItem.from(episodeJson("aaaa0000000000000000000000000001", 1, 1, ""","UserData":{"Played":true}""")), shows)!!
        val e2 = m.episode(JfItem.from(episodeJson("aaaa0000000000000000000000000002", 1, 2)), shows)!!
        val e3 = m.episode(JfItem.from(episodeJson("aaaa0000000000000000000000000003", 2, 1)), shows)!!
        assertEquals(show.id, e1.showId)
        assertEquals("S01E02", e2.code)
        assertEquals(show.artwork.poster, e2.artwork.poster)
        assertTrue(e2.artwork.thumb!!.contains("tag=e2"))
        val season = m.season(JfItem.from(JSONObject("""{"Id":"bbbb0000000000000000000000000001","SeriesId":"$seriesGuid","IndexNumber":1,"Name":"Season 1","ImageTags":{"Primary":"s1"}}""")))!!

        val snap = SnapshotBuilder.assemble(emptyList(), listOf(show), listOf(season), listOf(e3, e2, e1))
        val d = snap.showDetails.getValue(show.id)
        assertEquals(listOf(e1.id, e2.id, e3.id), d.episodes.map { it.id })
        assertEquals(2, d.show.seasonCount)
        assertEquals(2, d.show.unwatchedCount)
        assertEquals(e2.id, d.nextUp?.id)
        assertTrue(d.seasons.first().poster!!.contains("tag=s1"))
        assertEquals(listOf(e2.id), snap.home.nextUp.map { it.id })
        assertFalse(snap.home.isLibraryEmpty)
    }

    @Test fun showWithoutEpisodesIsDropped() {
        val show = m.show(JfItem.from(JSONObject("""{"Id":"$seriesGuid","Name":"Empty"}""")))
        val snap = SnapshotBuilder.assemble(emptyList(), listOf(show), emptyList(), emptyList())
        assertTrue(snap.shows.isEmpty())
        assertTrue(snap.home.isLibraryEmpty)
    }

    @Test fun itemsShareHeadersAndKeepOnlyWhatIsUsed() {
        val a = m.movie(JfItem.from(movieJson))
        val b = m.movie(JfItem.from(movieJson))
        assertTrue(a.file.httpHeaders === b.file.httpHeaders)
        val i = JfItem.from(movieJson)
        assertEquals(3_000_000_000L, i.positionTicks)
        assertEquals("ptag", i.primaryTag)
        assertEquals("btag", i.backdropTag)
    }

    @Test fun cacheRoundTripsAndRejectsGarbage() {
        val items = listOf(
            JfItem.from(movieJson),
            JfItem.from(JSONObject("""{"Id":"c1","Name":"Ünïcode ✓ ${"x".repeat(70_000)}","Type":"Movie"}""")), // > writeUTF's 64 KB
        )
        val eps = (1..3).map { JfItem.from(episodeJson("e$it", 1, it)) }
        val lib = JfLibrary(items, emptyList(), emptyList(), eps, listOf(JfView("v1", "Movies", "movies", null, listOf("a", "b"))))
        val bytes = java.io.ByteArrayOutputStream().also { JfCache.write(lib, java.io.DataOutputStream(it)) }.toByteArray()
        val back = JfCache.read(java.io.DataInputStream(bytes.inputStream()))
        assertEquals(2, back.movies.size)
        assertEquals(items[1].name, back.movies[1].name)
        assertEquals(listOf("e1", "e2", "e3"), back.episodes.map { it.id })
        assertEquals(3_000_000_000L, back.movies[0].positionTicks)
        assertEquals(listOf("Drama", "Mystery"), back.movies[0].genres)
        assertEquals(seriesGuid, back.episodes[0].seriesId)
        assertEquals(listOf("a", "b"), back.views.single().members)
        // Old JSON cache / truncated file: an IOException the caller turns into "sync again".
        val bad = runCatching { JfCache.read(java.io.DataInputStream("[{\"Id\":1}]".toByteArray().inputStream())) }
        assertTrue(bad.exceptionOrNull() is java.io.IOException)
        val cut = runCatching { JfCache.read(java.io.DataInputStream(bytes.copyOf(bytes.size / 2).inputStream())) }
        assertTrue(cut.exceptionOrNull() is java.io.IOException)
    }

    @Test fun externalSubtitlesBecomeUrls() {
        val item = JSONObject(
            """
            {"Id":"0123456789abcdef0123456789abcdef","MediaSources":[{"Id":"ms1","MediaStreams":[
              {"Type":"Audio","Index":1,"Codec":"ac3"},
              {"Type":"Subtitle","Index":2,"Codec":"subrip","Language":"eng","IsExternal":true,"IsForced":true},
              {"Type":"Subtitle","Index":3,"Codec":"subrip","Language":"spa","IsExternal":false},
              {"Type":"Subtitle","Index":4,"Codec":"pgssub","IsExternal":true}
            ]}]}
            """,
        )
        val subs = m.externalSubtitles(item)
        assertEquals(1, subs.size)
        val s = subs.single()
        assertEquals(TrackType.SUBTITLE, s.type)
        assertEquals("eng", s.language)
        assertTrue(s.isForced)
        assertEquals("http://jf.test:8096/Videos/0123456789abcdef0123456789abcdef/ms1/Subtitles/2/0/Stream.srt", s.externalPath)
    }

    @Test fun datesParseWithOrWithoutZone() {
        assertNotNull(JellyfinMapper.parseInstant("2026-11-20T08:30:00.0000000Z"))
        assertNotNull(JellyfinMapper.parseInstant("2026-11-20T08:30:00"))
        assertNull(JellyfinMapper.parseInstant("not a date"))
        assertNull(JellyfinMapper.parseInstant(null))
    }

    @Test fun addressCandidates() {
        assertEquals(listOf("https://jf.example.com"), JellyfinApi.candidates(" https://jf.example.com/ "))
        assertEquals(
            listOf("https://192.168.1.20:8096", "http://192.168.1.20:8096"), // example LAN address. identity-scan: allow
            JellyfinApi.candidates("192.168.1.20:8096"), // example LAN address. identity-scan: allow
        )
        assertEquals(
            listOf("https://jf.lan", "http://jf.lan", "http://jf.lan:8096"),
            JellyfinApi.candidates("jf.lan"),
        )
        assertEquals(
            listOf("https://host/jellyfin", "http://host/jellyfin", "http://host:8096/jellyfin"),
            JellyfinApi.candidates("host/jellyfin"),
        )
        assertTrue(JellyfinApi.candidates("  ").isEmpty())
    }

    @Test fun authHeaderCarriesClientAndToken() {
        val h = api.authHeader()
        assertTrue(h.startsWith("MediaBrowser Client=\"Boophis\""))
        assertTrue(h.contains("DeviceId=\"dev-1\""))
        assertTrue(h.endsWith("Token=\"tok\""))
    }
}
