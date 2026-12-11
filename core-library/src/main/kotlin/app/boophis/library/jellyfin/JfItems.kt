// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.library.jellyfin

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import org.json.JSONObject

/**
 * The fields Boophis uses from one Jellyfin item (BaseItemDto), nothing else.
 *
 * Every page from the server is turned into these right away and the JSON is dropped: a library of
 * ~8,000 episodes kept as `JSONObject`s, and serialized to one string for the cache, ran a 2 GB
 * phone (128 MB heap) out of memory. These are a fraction of the size and stream to and from disk
 * one at a time ([JfCache]).
 */
internal class JfItem(
    val id: String,
    val type: String,
    val name: String,
    val sortName: String?,
    val year: Int?,
    val overview: String?,
    val communityRating: Float?,
    val officialRating: String?,
    val genres: List<String>,
    val runTimeTicks: Long,
    val dateCreated: Long?,
    val seriesId: String?,
    val seriesName: String?,
    val parentId: String?,
    val parentIndex: Int?,
    val index: Int?,
    val indexEnd: Int?,
    val premiereDate: String?,
    val primaryTag: String?,
    val thumbTag: String?,
    val backdropTag: String?,
    /** False for missing/virtual items (known from metadata, no file). */
    val playable: Boolean,
    val positionTicks: Long,
    val played: Boolean,
    val lastPlayed: Long?,
) {
    companion object {
        private fun JSONObject.str(key: String): String? =
            if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotEmpty() } else null
        private fun JSONObject.int(key: String): Int? = if (has(key) && !isNull(key)) optInt(key) else null

        fun from(o: JSONObject): JfItem {
            val ud = o.optJSONObject("UserData")
            val tags = o.optJSONObject("ImageTags")
            val genres = o.optJSONArray("Genres")?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { g -> g.isNotEmpty() }?.intern() } }
            return JfItem(
                id = o.getString("Id"),
                type = o.optString("Type").intern(),
                name = o.optString("Name"),
                sortName = o.str("SortName"),
                year = o.int("ProductionYear"),
                overview = o.str("Overview"),
                communityRating = if (o.has("CommunityRating") && !o.isNull("CommunityRating")) o.optDouble("CommunityRating").toFloat() else null,
                officialRating = o.str("OfficialRating")?.intern(),
                genres = genres.orEmpty(),
                runTimeTicks = o.optLong("RunTimeTicks", 0),
                dateCreated = JellyfinMapper.parseInstant(o.str("DateCreated")),
                // Repeated on every episode of a show: share one copy.
                seriesId = o.str("SeriesId")?.intern(),
                seriesName = o.str("SeriesName")?.intern(),
                parentId = o.str("ParentId")?.intern(),
                parentIndex = o.int("ParentIndexNumber"),
                index = o.int("IndexNumber"),
                indexEnd = o.int("IndexNumberEnd"),
                premiereDate = o.str("PremiereDate")?.take(10),
                primaryTag = tags?.str("Primary"),
                thumbTag = tags?.str("Thumb"),
                backdropTag = o.optJSONArray("BackdropImageTags")?.takeIf { it.length() > 0 }?.optString(0)?.takeIf { it.isNotEmpty() },
                playable = o.optString("LocationType") != "Virtual" && !o.optBoolean("IsMissing", false),
                positionTicks = ud?.optLong("PlaybackPositionTicks", 0) ?: 0,
                played = ud?.optBoolean("Played", false) ?: false,
                lastPlayed = ud?.str("LastPlayedDate")?.let { JellyfinMapper.parseInstant(it) },
            )
        }
    }
}

/** One of the user's libraries, with the ids of the movies and series in it. */
internal class JfView(
    val id: String,
    val name: String,
    val collectionType: String,
    val primaryTag: String?,
    val members: List<String>,
)

/** Everything one sync fetched. */
internal class JfLibrary(
    val movies: List<JfItem> = emptyList(),
    val series: List<JfItem> = emptyList(),
    val seasons: List<JfItem> = emptyList(),
    val episodes: List<JfItem> = emptyList(),
    val views: List<JfView> = emptyList(),
) {
    val isEmpty: Boolean get() = movies.isEmpty() && series.isEmpty() && episodes.isEmpty()
}

/**
 * Binary cache of a [JfLibrary], written and read as a stream (one item at a time), so the cache
 * never exists as one big string in memory. Unknown magic/version → [IOException] (caller resyncs).
 */
internal object JfCache {
    private const val MAGIC = 0x4A464C42 // "JFLB"
    private const val VERSION = 1

    fun write(lib: JfLibrary, out: DataOutputStream) {
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        for (list in listOf(lib.movies, lib.series, lib.seasons, lib.episodes)) {
            out.writeInt(list.size)
            list.forEach { writeItem(out, it) }
        }
        out.writeInt(lib.views.size)
        for (v in lib.views) {
            out.writeStr(v.id); out.writeStr(v.name); out.writeStr(v.collectionType); out.writeOptStr(v.primaryTag)
            out.writeInt(v.members.size)
            v.members.forEach { out.writeStr(it) }
        }
    }

    fun read(inp: DataInputStream): JfLibrary {
        if (inp.readInt() != MAGIC) throw IOException("not a Boophis Jellyfin cache")
        val v = inp.readInt()
        if (v != VERSION) throw IOException("cache version $v")
        fun items() = List(inp.readCount()) { readItem(inp) }
        val movies = items()
        val series = items()
        val seasons = items()
        val episodes = items()
        val views = List(inp.readCount()) {
            JfView(
                inp.readStr(), inp.readStr(), inp.readStr(), inp.readOptStr(),
                List(inp.readCount()) { inp.readStr().intern() },
            )
        }
        return JfLibrary(movies, series, seasons, episodes, views)
    }

    private fun writeItem(o: DataOutputStream, i: JfItem) {
        o.writeStr(i.id); o.writeStr(i.type); o.writeStr(i.name); o.writeOptStr(i.sortName)
        o.writeOptInt(i.year); o.writeOptStr(i.overview)
        o.writeBoolean(i.communityRating != null); i.communityRating?.let { o.writeFloat(it) }
        o.writeOptStr(i.officialRating)
        o.writeInt(i.genres.size); i.genres.forEach { o.writeStr(it) }
        o.writeLong(i.runTimeTicks); o.writeOptLong(i.dateCreated)
        o.writeOptStr(i.seriesId); o.writeOptStr(i.seriesName); o.writeOptStr(i.parentId)
        o.writeOptInt(i.parentIndex); o.writeOptInt(i.index); o.writeOptInt(i.indexEnd)
        o.writeOptStr(i.premiereDate)
        o.writeOptStr(i.primaryTag); o.writeOptStr(i.thumbTag); o.writeOptStr(i.backdropTag)
        o.writeBoolean(i.playable)
        o.writeLong(i.positionTicks); o.writeBoolean(i.played); o.writeOptLong(i.lastPlayed)
    }

    private fun readItem(i: DataInputStream): JfItem = JfItem(
        id = i.readStr(),
        type = i.readStr().intern(),
        name = i.readStr(),
        sortName = i.readOptStr(),
        year = i.readOptInt(),
        overview = i.readOptStr(),
        communityRating = if (i.readBoolean()) i.readFloat() else null,
        officialRating = i.readOptStr()?.intern(),
        genres = List(i.readCount()) { i.readStr().intern() },
        runTimeTicks = i.readLong(),
        dateCreated = i.readOptLong(),
        seriesId = i.readOptStr()?.intern(),
        seriesName = i.readOptStr()?.intern(),
        parentId = i.readOptStr()?.intern(),
        parentIndex = i.readOptInt(),
        index = i.readOptInt(),
        indexEnd = i.readOptInt(),
        premiereDate = i.readOptStr(),
        primaryTag = i.readOptStr(),
        thumbTag = i.readOptStr(),
        backdropTag = i.readOptStr(),
        playable = i.readBoolean(),
        positionTicks = i.readLong(),
        played = i.readBoolean(),
        lastPlayed = i.readOptLong(),
    )

    // Length-prefixed UTF-8 (writeUTF caps at 64 KB, which a long overview could hit).
    private fun DataOutputStream.writeStr(s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        writeInt(b.size); write(b)
    }
    private fun DataOutputStream.writeOptStr(s: String?) {
        writeBoolean(s != null); if (s != null) writeStr(s)
    }
    private fun DataOutputStream.writeOptInt(v: Int?) {
        writeBoolean(v != null); if (v != null) writeInt(v)
    }
    private fun DataOutputStream.writeOptLong(v: Long?) {
        writeBoolean(v != null); if (v != null) writeLong(v)
    }

    private fun DataInputStream.readCount(): Int {
        val n = readInt()
        if (n < 0 || n > 10_000_000) throw IOException("bad count $n")
        return n
    }
    private fun DataInputStream.readStr(): String {
        val n = readInt()
        if (n < 0 || n > 16_000_000) throw IOException("bad string length $n")
        val b = ByteArray(n); readFully(b)
        return String(b, Charsets.UTF_8)
    }
    private fun DataInputStream.readOptStr(): String? = if (readBoolean()) readStr() else null
    private fun DataInputStream.readOptInt(): Int? = if (readBoolean()) readInt() else null
    private fun DataInputStream.readOptLong(): Long? = if (readBoolean()) readLong() else null
}
