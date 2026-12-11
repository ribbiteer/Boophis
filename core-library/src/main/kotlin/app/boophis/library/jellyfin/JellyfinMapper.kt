// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.library.jellyfin

import app.boophis.model.Artwork
import app.boophis.model.Episode
import app.boophis.model.MediaFile
import app.boophis.model.Movie
import app.boophis.model.Season
import app.boophis.model.Show
import app.boophis.model.TrackInfo
import app.boophis.model.TrackType
import app.boophis.model.WatchState
import java.time.Instant
import org.json.JSONObject

/**
 * Jellyfin JSON (BaseItemDto) → Boophis domain objects. Pure apart from [JellyfinApi]'s URL builders.
 * Ids are the first 64 bits of the item GUID, kept positive.
 */
internal class JellyfinMapper(private val api: JellyfinApi) {

    /** Item fields requested with every list call. */
    companion object {
        const val FIELDS = "Overview,Genres,DateCreated,SortName,OfficialRating,ParentId"
        private const val TICKS_PER_MS = 10_000L
        private const val POSTER_W = 400
        private const val BACKDROP_W = 1280
        private const val THUMB_W = 640

        fun idOf(guid: String): Long {
            val hex = guid.replace("-", "")
            return java.lang.Long.parseUnsignedLong(hex.take(16).padEnd(16, '0'), 16) and Long.MAX_VALUE
        }

        fun parseInstant(iso: String?): Long? {
            if (iso.isNullOrEmpty()) return null
            return runCatching { Instant.parse(iso).toEpochMilli() }.getOrNull()
                ?: runCatching { Instant.parse(iso + "Z").toEpochMilli() }.getOrNull()
        }

        fun isoOf(ms: Long): String = Instant.ofEpochMilli(ms).toString()

        fun ticksToMs(t: Long) = t / TICKS_PER_MS
        fun msToTicks(ms: Long) = ms * TICKS_PER_MS

        fun watchOf(i: JfItem): WatchState = WatchState(
            positionMs = ticksToMs(i.positionTicks),
            durationMs = ticksToMs(i.runTimeTicks),
            watched = i.played,
            lastPlayedAt = i.lastPlayed,
        )

        private fun JSONObject.str(key: String): String? = optString(key).takeIf { has(key) && !isNull(key) && it.isNotEmpty() }

        private fun ext(codec: String?): String? = when (codec?.lowercase()) {
            "subrip", "srt" -> "srt"
            "ass" -> "ass"
            "ssa" -> "ssa"
            "webvtt", "vtt" -> "vtt"
            else -> null
        }
    }

    /** One shared copy for every item (it used to be rebuilt per item: 8,000+ maps). */
    private val headers: Map<String, String> by lazy { api.mediaHeaders() }

    private fun file(i: JfItem) = MediaFile(
        path = api.streamUrl(i.id),
        sizeBytes = 0,
        mtimeMs = 0,
        durationMs = ticksToMs(i.runTimeTicks),
        httpHeaders = headers,
        serverBacked = true,
    )

    fun movie(i: JfItem): Movie {
        val poster = api.imageUrl(i.id, "Primary", i.primaryTag, POSTER_W)
        val backdrop = api.imageUrl(i.id, "Backdrop", i.backdropTag, BACKDROP_W)
        val thumb = api.imageUrl(i.id, "Thumb", i.thumbTag, THUMB_W)
        return Movie(
            id = idOf(i.id), title = i.name, sortTitle = i.sortName ?: i.name,
            year = i.year, plot = i.overview, rating = i.communityRating,
            contentRating = i.officialRating, genres = i.genres, runtimeMs = ticksToMs(i.runTimeTicks),
            artwork = Artwork(poster = poster, backdrop = backdrop ?: thumb, thumb = thumb ?: backdrop),
            file = file(i), watch = watchOf(i), addedAt = i.dateCreated ?: 0,
        )
    }

    fun show(i: JfItem): Show = Show(
        id = idOf(i.id), title = i.name, sortTitle = i.sortName ?: i.name,
        year = i.year, plot = i.overview, rating = i.communityRating,
        contentRating = i.officialRating, genres = i.genres,
        artwork = Artwork(
            poster = api.imageUrl(i.id, "Primary", i.primaryTag, POSTER_W),
            backdrop = api.imageUrl(i.id, "Backdrop", i.backdropTag, BACKDROP_W)
                ?: api.imageUrl(i.id, "Thumb", i.thumbTag, BACKDROP_W),
        ),
        addedAt = i.dateCreated ?: 0,
    )

    fun season(i: JfItem): Season? {
        val seriesId = i.seriesId ?: i.parentId ?: return null
        val n = i.index ?: return null
        return Season(
            id = idOf(i.id), showId = idOf(seriesId), number = n,
            title = i.name.ifEmpty { if (n == 0) "Specials" else "Season $n" },
            poster = api.imageUrl(i.id, "Primary", i.primaryTag, POSTER_W),
        )
    }

    /** [shows] gives the series' art for poster/backdrop fallbacks. */
    fun episode(i: JfItem, shows: Map<Long, Show>): Episode? {
        val seriesGuid = i.seriesId ?: return null
        val showId = idOf(seriesGuid)
        val show = shows[showId]
        val still = api.imageUrl(i.id, "Primary", i.primaryTag, THUMB_W)
        return Episode(
            id = idOf(i.id), showId = showId, showTitle = i.seriesName ?: show?.title.orEmpty(),
            seasonNumber = i.parentIndex ?: 1,
            episodeNumber = i.index ?: 0,
            episodeNumberEnd = i.indexEnd,
            title = i.name, plot = i.overview, airDate = i.premiereDate,
            runtimeMs = ticksToMs(i.runTimeTicks),
            artwork = Artwork(
                poster = show?.artwork?.poster ?: still,
                backdrop = show?.artwork?.backdrop ?: still,
                thumb = still ?: show?.artwork?.backdrop,
            ),
            file = file(i), watch = watchOf(i), addedAt = i.dateCreated ?: 0,
        )
    }

    /** A library's own picture (16:9 on most servers), or null. */
    fun viewImage(v: JfView): String? = api.imageUrl(v.id, "Primary", v.primaryTag, THUMB_W)

    /** External subtitle files the server knows about (embedded ones come with the stream). */
    fun externalSubtitles(item: JSONObject): List<TrackInfo> {
        val guid = item.getString("Id")
        val sources = item.optJSONArray("MediaSources") ?: return emptyList()
        if (sources.length() == 0) return emptyList()
        val src = sources.getJSONObject(0)
        val msId = src.optString("Id", guid)
        val streams = src.optJSONArray("MediaStreams") ?: item.optJSONArray("MediaStreams") ?: return emptyList()
        val out = ArrayList<TrackInfo>()
        for (i in 0 until streams.length()) {
            val s = streams.getJSONObject(i)
            if (s.optString("Type") != "Subtitle" || !s.optBoolean("IsExternal", false)) continue
            val e = ext(s.str("Codec")) ?: continue
            out += TrackInfo(
                type = TrackType.SUBTITLE,
                language = s.str("Language"),
                label = s.str("Title") ?: s.str("DisplayTitle"),
                codec = s.str("Codec"),
                isDefault = s.optBoolean("IsDefault", false),
                isForced = s.optBoolean("IsForced", false),
                isHearingImpaired = s.optBoolean("IsHearingImpaired", false),
                externalPath = api.subtitleUrl(guid, msId, s.optInt("Index"), e),
            )
        }
        return out
    }
}
