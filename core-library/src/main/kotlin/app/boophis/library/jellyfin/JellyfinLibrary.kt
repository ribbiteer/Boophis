// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.library.jellyfin

import android.content.Context
import android.util.Log
import app.boophis.library.Snapshot
import app.boophis.library.SnapshotBuilder
import app.boophis.model.DownloadState
import app.boophis.model.Downloads
import app.boophis.model.Episode
import app.boophis.model.FolderKind
import app.boophis.model.HomeFeed
import app.boophis.model.LibraryFolder
import app.boophis.model.LibraryItem
import app.boophis.model.LibrarySection
import app.boophis.model.SectionKind
import app.boophis.model.MediaLibrary
import app.boophis.model.MediaRef
import app.boophis.model.Movie
import app.boophis.model.Playable
import app.boophis.model.ScanReason
import app.boophis.model.ScanResult
import app.boophis.model.ScanState
import app.boophis.model.Show
import app.boophis.model.ShowDetail
import app.boophis.model.StreamLimit
import app.boophis.model.Transcode
import app.boophis.model.WatchState
import app.boophis.model.WatchStateStore
import app.boophis.model.rules.NextUp
import app.boophis.model.rules.ResumePolicy
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * [MediaLibrary] + [WatchStateStore] backed by one Jellyfin user. The whole library is pulled in
 * one sync (movies, series, seasons, episodes) and cached on disk, so it opens instantly and stays
 * browsable when the server is out of reach. Progress writes go to the server right away; ones
 * that fail stay in a local overlay and are retried on the next sync.
 */
class JellyfinLibrary internal constructor(
    context: Context,
    private val scope: CoroutineScope,
    private val client: JellyfinApi.ClientInfo,
) : MediaLibrary, WatchStateStore {

    internal data class Account(
        val url: String,
        val serverName: String,
        val userId: String,
        val userName: String,
        val token: String,
    )

    private val io = Dispatchers.IO
    private val cacheDir = File(context.filesDir, "jellyfin")
    private val prefs = context.getSharedPreferences("boophis_jellyfin_state", Context.MODE_PRIVATE)

    private var account: Account? = null
    private val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
    private val dl = JellyfinDownloads(context, scope)

    /** True while the user has a streaming data limit on (set by LibrarySources). */
    internal var dataSaver: () -> Boolean = { false }
    private var api: JellyfinApi? = null
    private var mapper: JellyfinMapper? = null

    /** Compact items from the last sync (or the disk cache). */
    @Volatile private var lib = JfLibrary()
    private var guidById: Map<Long, String> = emptyMap()
    private val subtitleCache = HashMap<String, List<app.boophis.model.TrackInfo>>()

    /** Local watch-state writes by item GUID; [dirty] = not yet accepted by the server. */
    private val overlay = HashMap<String, WatchState>()
    private val dirty = HashSet<String>()

    private val snapshot = MutableStateFlow<Snapshot?>(null)
    /** The server's libraries with the ids of their movies and shows. */
    private val views = MutableStateFlow<List<Pair<LibrarySection, Set<Long>>>>(emptyList())
    private val _scanState = MutableStateFlow<ScanState>(ScanState.Idle(null))
    override val scanState: StateFlow<ScanState> = _scanState.asStateFlow()

    private val syncMutex = Mutex()
    private var syncJob: Job? = null
    private var syncAgain = false
    private var lastGoodSyncAt = 0L

    internal fun connect(a: Account) {
        account = a
        val newApi = JellyfinApi(a.url, client, a.token)
        api = newApi
        mapper = JellyfinMapper(newApi)
        loadOverlay()
        lastGoodSyncAt = prefs.getLong(KEY_LAST_SYNC, 0)
        // A skipped automatic sync still shows "Updated N min ago".
        _scanState.value = ScanState.Idle(lastGoodSyncAt.takeIf { it > 0 }?.let { ScanResult(finishedAt = it) })
        scope.launch(io) {
            loadCache()
            rebuild()
            rescan(ScanReason.APP_START)
        }
    }

    internal fun disconnect() {
        val oldApi = api
        account = null
        api = null
        mapper = null
        syncJob?.cancel()
        lib = JfLibrary()
        guidById = emptyMap()
        synchronized(overlay) { overlay.clear(); dirty.clear() }
        subtitleCache.clear()
        snapshot.value = null
        views.value = emptyList()
        _scanState.value = ScanState.Idle(null)
        prefs.edit().clear().apply()
        cacheDir.deleteRecursively()
        if (oldApi != null) scope.launch(io) { oldApi.logout() }
    }

    // ---- sync ----

    /**
     * MANUAL always syncs. Automatic syncs (app start, source switch, car connect) are skipped while
     * one runs or when the last good sync is under [AUTO_SYNC_MIN_AGE_MS] old (on mobile data or a
     * metered hotspot: [AUTO_SYNC_MIN_AGE_METERED_MS]): a full pull is several MB.
     */
    override fun rescan(reason: ScanReason) {
        if (account == null) return
        synchronized(this) {
            val running = syncJob?.isActive == true
            if (reason != ScanReason.MANUAL) {
                if (running) return
                val minAge = if (dataSaver() || onMeteredNetwork()) AUTO_SYNC_MIN_AGE_METERED_MS else AUTO_SYNC_MIN_AGE_MS
                if (!lib.isEmpty && System.currentTimeMillis() - lastGoodSyncAt < minAge) return
            }
            if (running) { syncAgain = true; return }
            _scanState.value = ScanState.Scanning(reason)
            syncJob = scope.launch(io) {
                do {
                    syncAgain = false
                    _scanState.value = ScanState.Scanning(reason)
                    _scanState.value = ScanState.Idle(syncOnce())
                } while (syncAgain)
            }
        }
    }

    private suspend fun syncOnce(): ScanResult = syncMutex.withLock {
        val start = System.currentTimeMillis()
        val a = account ?: return ScanResult(error = "Not signed in")
        val api = api ?: return ScanResult(error = "Not signed in")
        try {
            flushDirty(api, a)
            val movies = api.items(a.userId, T_MOVIE, JellyfinMapper.FIELDS, JfItem::from)
            val series = api.items(a.userId, T_SERIES, JellyfinMapper.FIELDS, JfItem::from)
            val seasons = api.items(a.userId, T_SEASON, "ParentId", JfItem::from)
            val episodes = api.items(a.userId, T_EPISODE, JellyfinMapper.FIELDS, JfItem::from)
            // Libraries are a nice-to-have: if they fail, keep the last known ones.
            val views = runCatching { fetchViews(api, a) }
                .onFailure { Log.w(TAG, "libraries: ${it.message}") }
                .getOrNull() ?: lib.views
            val before = guidById.size
            val fetched = JfLibrary(movies, series, seasons, episodes, views)
            lib = fetched
            saveCache(fetched)
            synchronized(overlay) {
                // The server now has every accepted write; keep only what it hasn't seen.
                overlay.keys.retainAll(dirty)
            }
            saveOverlay()
            subtitleCache.clear()
            rebuild()
            val now = System.currentTimeMillis()
            lastGoodSyncAt = now
            prefs.edit().putLong(KEY_LAST_SYNC, now).apply()
            val resumable = (movies + episodes).count { it.positionTicks > 0 }
            Log.i(
                TAG,
                "sync: ${movies.size} movies, ${series.size} series, ${seasons.size} seasons, ${episodes.size} episodes, " +
                    "${views.size} libraries ($resumable with a position) in ${now - start} ms",
            )
            ScanResult(
                added = (guidById.size - before).coerceAtLeast(0), unchanged = minOf(before, guidById.size),
                durationMs = now - start, finishedAt = now,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sync failed", e)
            ScanResult(error = e.message ?: e::class.java.simpleName, finishedAt = System.currentTimeMillis())
        }
    }

    /** Movie / TV / home-video / mixed libraries, each with the ids of its movies and series. */
    private fun fetchViews(api: JellyfinApi, a: Account): List<JfView> =
        api.views(a.userId)
            .filter { it.optString("CollectionType", "").lowercase() in BROWSABLE }
            .map { v ->
                JfView(
                    id = v.getString("Id"), name = v.optString("Name"),
                    collectionType = v.optString("CollectionType", "").lowercase(),
                    primaryTag = v.optJSONObject("ImageTags")?.optString("Primary")?.takeIf { it.isNotEmpty() },
                    members = api.memberIds(a.userId, v.getString("Id")),
                )
            }

    private fun flushDirty(api: JellyfinApi, a: Account) {
        val todo = synchronized(overlay) { dirty.mapNotNull { g -> overlay[g]?.let { g to it } } }
        for ((guid, w) in todo) {
            push(api, a, guid, w)
        }
    }

    /** Sends one watch state to the server; clears its dirty flag when accepted. Throws on network failure. */
    private fun push(api: JellyfinApi, a: Account, guid: String, w: WatchState) {
        api.saveUserData(
            a.userId, guid, JellyfinMapper.msToTicks(w.positionMs), w.watched,
            w.lastPlayedAt?.let { JellyfinMapper.isoOf(it) },
        )
        synchronized(overlay) { if (overlay[guid] == w) dirty.remove(guid) }
        saveOverlay()
        Log.i(TAG, "progress saved: pos=${w.positionMs / 1000}s watched=${w.watched}")
    }

    private fun rebuild() {
        val m = mapper ?: return
        val l = lib
        val shows = l.series.mapNotNull { runCatching { m.show(it) }.getOrNull() }
        val showsById = shows.associateBy { it.id }
        val ov = synchronized(overlay) { HashMap(overlay) }
        val ids = HashMap<Long, String>(l.movies.size + l.episodes.size)
        fun watch(guid: String, base: WatchState) = ov[guid]?.let { it.copy(durationMs = if (it.durationMs > 0) it.durationMs else base.durationMs) } ?: base
        val movies = l.movies.filter { it.playable }.mapNotNull { i ->
            runCatching {
                val mv = m.movie(i)
                ids[mv.id] = i.id
                mv.copy(watch = watch(i.id, mv.watch))
            }.getOrNull()
        }
        val seasons = l.seasons.mapNotNull { runCatching { m.season(it) }.getOrNull() }
        val episodes = l.episodes.filter { it.playable }.mapNotNull { i ->
            runCatching {
                val ep = m.episode(i, showsById) ?: return@runCatching null
                ids[ep.id] = i.id
                ep.copy(watch = watch(i.id, ep.watch))
            }.getOrNull()
        }
        guidById = ids
        val snap = SnapshotBuilder.assemble(movies, shows, seasons, episodes)
        val present = HashSet<Long>().apply { snap.movies.forEach { add(it.id) }; snap.shows.forEach { add(it.id) } }
        views.value = l.views.mapNotNull { v ->
            val members = v.members.map { JellyfinMapper.idOf(it) }.filter { it in present }.toSet()
            if (members.isEmpty()) return@mapNotNull null
            val kind = when (v.collectionType) {
                "movies" -> SectionKind.MOVIES
                "tvshows" -> SectionKind.SHOWS
                else -> SectionKind.MIXED
            }
            LibrarySection(id = v.id, name = v.name, kind = kind, artwork = m.viewImage(v), itemCount = members.size) to members
        }
        snapshot.value = snap
    }

    // ---- cache ----

    /** Streams the binary cache in. A missing, old-format or damaged cache just means "sync first". */
    private fun loadCache() {
        // Caches from before the compact format (one JSON file per type) are dropped.
        cacheDir.listFiles()?.filter { it.name.endsWith(".json") || it.name.endsWith(".json.tmp") }?.forEach { it.delete() }
        val f = File(cacheDir, CACHE_FILE)
        if (!f.isFile) return
        lib = runCatching {
            DataInputStream(BufferedInputStream(f.inputStream(), 64 * 1024)).use { JfCache.read(it) }
        }.onFailure {
            Log.w(TAG, "cache unreadable, will resync", it)
            f.delete()
        }.getOrDefault(JfLibrary())
    }

    /** Streams the cache out item by item to a temp file, then swaps it in. */
    private fun saveCache(data: JfLibrary) {
        cacheDir.mkdirs()
        val tmp = File(cacheDir, "$CACHE_FILE.tmp")
        DataOutputStream(BufferedOutputStream(tmp.outputStream(), 64 * 1024)).use { JfCache.write(data, it) }
        if (!tmp.renameTo(File(cacheDir, CACHE_FILE))) Log.w(TAG, "cache rename failed")
    }

    private fun loadOverlay() {
        synchronized(overlay) {
            overlay.clear(); dirty.clear()
            val s = prefs.getString(KEY_OVERLAY, null) ?: return
            runCatching {
                val o = JSONObject(s)
                for (g in o.keys()) {
                    val w = o.getJSONObject(g)
                    overlay[g] = WatchState(
                        w.optLong("p"), w.optLong("d"), w.optBoolean("w"),
                        if (w.has("l")) w.optLong("l") else null,
                    )
                    if (w.optBoolean("dirty")) dirty.add(g)
                }
            }
        }
    }

    private fun saveOverlay() {
        val s = synchronized(overlay) {
            val o = JSONObject()
            for ((g, w) in overlay) {
                val j = JSONObject().put("p", w.positionMs).put("d", w.durationMs).put("w", w.watched)
                w.lastPlayedAt?.let { j.put("l", it) }
                if (g in dirty) j.put("dirty", true)
                o.put(g, j)
            }
            o.toString()
        }
        prefs.edit().putString(KEY_OVERLAY, s).apply()
    }

    // ---- MediaLibrary ----

    private fun snap(): Flow<Snapshot> = snapshot.filterNotNull()

    override fun folders(): Flow<List<LibraryFolder>> = flowOf(emptyList())
    override fun addFolder(path: String, kind: FolderKind) = Unit
    override fun removeFolder(path: String) = Unit
    override fun restoreFolder(path: String) = Unit
    override suspend fun guessKind(path: String): FolderKind = FolderKind.MOVIES
    override fun hasStorageAccess(): Boolean = true

    override fun home(): Flow<HomeFeed> =
        combine(snap(), dl.states) { s, _ ->
            val saved = dl.doneRefs().mapNotNull { r ->
                when (r.kind) {
                    MediaRef.Kind.MOVIE -> s.moviesById[r.id]
                    MediaRef.Kind.EPISODE -> s.episodesById[r.id]
                }
            }
            s.home.copy(downloaded = saved)
        }.distinctUntilChanged()
    override fun movies(): Flow<List<Movie>> = snap().map { it.movies }.distinctUntilChanged()
    override fun shows(): Flow<List<Show>> = snap().map { it.shows }.distinctUntilChanged()
    override fun movie(id: Long): Flow<Movie?> = snap().map { it.moviesById[id] }.distinctUntilChanged()
    override fun showDetail(showId: Long): Flow<ShowDetail?> = snap().map { it.showDetails[showId] }.distinctUntilChanged()
    override fun episode(id: Long): Flow<Episode?> = snap().map { it.episodesById[id] }.distinctUntilChanged()

    override suspend fun playable(ref: MediaRef): Playable? {
        val s = snapshot.value ?: return null
        val item: Playable = when (ref.kind) {
            MediaRef.Kind.MOVIE -> s.moviesById[ref.id]
            MediaRef.Kind.EPISODE -> s.episodesById[ref.id]
        } ?: return null
        val guid = guidById[ref.id] ?: return item
        // A saved copy plays from the phone: no data, works offline, original quality.
        dl.localFile(guid)?.let { f ->
            val file = item.file.copy(path = f.path, httpHeaders = emptyMap(), tracks = item.file.tracks + dl.localSubtitles(guid))
            return when (item) {
                is Movie -> item.copy(file = file)
                is Episode -> item.copy(file = file)
            }
        }
        val subs = externalSubtitles(guid)
        if (subs.isEmpty()) return item
        val file = item.file.copy(tracks = item.file.tracks + subs)
        return when (item) {
            is Movie -> item.copy(file = file)
            is Episode -> item.copy(file = file)
        }
    }

    private suspend fun externalSubtitles(guid: String): List<app.boophis.model.TrackInfo> {
        synchronized(subtitleCache) { subtitleCache[guid]?.let { return it } }
        val a = account ?: return emptyList()
        val api = api ?: return emptyList()
        val m = mapper ?: return emptyList()
        val subs = withContext(io) {
            runCatching { m.externalSubtitles(api.item(a.userId, guid)) }
                .onFailure { Log.w(TAG, "subtitles for $guid", it) }
                .getOrNull()
        } ?: return emptyList() // not cached: retry next time
        synchronized(subtitleCache) { subtitleCache[guid] = subs }
        return subs
    }

    override fun episodes(): Flow<List<Episode>> = snap().map { it.episodesById.values.toList() }.distinctUntilChanged()

    override fun sections(): Flow<List<LibrarySection>> = views.map { l -> l.map { it.first } }.distinctUntilChanged()

    override fun sectionItems(sectionId: String): Flow<List<LibraryItem>> =
        combine(snap(), views) { s, v ->
            val members = v.firstOrNull { it.first.id == sectionId }?.second ?: return@combine emptyList()
            (s.movies.filter { it.id in members } + s.shows.filter { it.id in members })
                .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.sortTitle })
        }.distinctUntilChanged()

    override suspend fun nextEpisodeAfter(episodeId: Long): Episode? {
        val s = snap().first()
        val ep = s.episodesById[episodeId] ?: return null
        val all = s.showDetails[ep.showId]?.episodes ?: return null
        return NextUp.after(ep, all)
    }

    /** Waits briefly for the disk cache right after start-up, so car connect can still resume. */
    override suspend fun lastInProgress(): Playable? =
        withTimeoutOrNull(5_000) { snap().first() }?.home?.continueWatching?.firstOrNull()

    private fun onMeteredNetwork(): Boolean = runCatching { connectivity?.isActiveNetworkMetered ?: false }.getOrDefault(false)

    // ---- downloads ----

    override val downloads: Downloads = object : Downloads {
        override val states: StateFlow<Map<MediaRef, DownloadState>> get() = dl.states

        override fun download(refs: List<MediaRef>) {
            scope.launch(io) { refs.forEach { r -> runCatching { downloadOne(r) }.onFailure { Log.w(TAG, "download ${r.id}", it) } } }
        }

        override fun remove(refs: List<MediaRef>) {
            scope.launch(io) { refs.forEach { r -> guidById[r.id]?.let(dl::remove) } }
        }
    }

    private fun downloadOne(ref: MediaRef) {
        val guid = guidById[ref.id] ?: return
        if (dl.has(guid)) return
        val a = account ?: return
        val api = api ?: return
        val m = mapper ?: return
        val s = snapshot.value ?: return
        val title = when (ref.kind) {
            MediaRef.Kind.MOVIE -> s.moviesById[ref.id]?.title
            MediaRef.Kind.EPISODE -> s.episodesById[ref.id]?.let { "${it.showTitle} · ${it.code}" }
        } ?: "Video"
        // One small GET for the container, size and external subtitles.
        val info = api.item(a.userId, guid)
        val source = info.optJSONArray("MediaSources")?.optJSONObject(0)
        val err = dl.enqueue(
            guid, ref, title, api.downloadUrl(guid), api.mediaHeaders(),
            container = source?.optString("Container").orEmpty(),
            sizeBytes = source?.optLong("Size", 0) ?: 0,
            subtitles = m.externalSubtitles(info),
        )
        if (err != null) Log.w(TAG, "download ${ref.kind} ${ref.id}: $err")
    }

    // ---- transcode fallback ----

    override suspend fun transcode(ref: MediaRef, limit: StreamLimit, allowDirect: Boolean): Transcode {
        val guid = guidById[ref.id] ?: return Transcode.Refused(JellyfinTranscode.noStream(allowDirect))
        val a = account ?: return Transcode.Refused("Sign in to Jellyfin again to play this video.")
        val api = api ?: return Transcode.Refused("Sign in to Jellyfin again to play this video.")
        return withContext(io) {
            try {
                val info = api.playbackInfo(guid, JellyfinTranscode.requestBody(a.userId, guid, limit, allowDirect))
                JellyfinTranscode.parse(info, api.baseUrl, api.mediaHeaders(), guid, saving = allowDirect)
                    .also { Log.i(TAG, "transcode for ${ref.kind} ${ref.id} (${limit.maxBitrate / 1000} kbit/s${if (allowDirect) ", direct allowed" else ""}): $it") }
            } catch (e: JellyfinException) {
                Log.w(TAG, "transcode for ${ref.kind} ${ref.id}: ${e.message} (${e.code})")
                Transcode.Refused(
                    if (e.code == 401 || e.code == 403) JellyfinTranscode.notAllowed(allowDirect)
                    else JellyfinTranscode.unreachable(e.message?.trimEnd('.'), allowDirect),
                )
            }
        }
    }

    override suspend fun stopTranscode(ref: MediaRef, stream: Transcode.Stream, positionMs: Long) {
        val guid = guidById[ref.id] ?: return
        val api = api ?: return
        if (stream.playSessionId.isEmpty()) return
        withContext(io) {
            runCatching { api.playbackStopped(JellyfinTranscode.stoppedBody(guid, guid, stream.playSessionId, positionMs)) }
                .onFailure { Log.w(TAG, "stop transcode: ${it.message}") }
        }
    }

    // ---- WatchStateStore ----

    private fun currentWatch(ref: MediaRef): WatchState? {
        val s = snapshot.value ?: return null
        return when (ref.kind) {
            MediaRef.Kind.MOVIE -> s.moviesById[ref.id]?.watch
            MediaRef.Kind.EPISODE -> s.episodesById[ref.id]?.watch
        }
    }

    override suspend fun savePosition(ref: MediaRef, positionMs: Long, durationMs: Long) {
        val guid = guidById[ref.id] ?: return
        val prev = currentWatch(ref) ?: WatchState.UNWATCHED
        write(guid, ResumePolicy.afterProgress(prev, positionMs, durationMs, System.currentTimeMillis()))
    }

    override suspend fun setWatched(ref: MediaRef, watched: Boolean) {
        val guid = guidById[ref.id] ?: return
        val prev = currentWatch(ref) ?: WatchState.UNWATCHED
        val next = if (watched) {
            WatchState(0, prev.durationMs, true, System.currentTimeMillis())
        } else {
            WatchState(0, prev.durationMs, false, prev.lastPlayedAt)
        }
        write(guid, next)
    }

    private suspend fun write(guid: String, w: WatchState) {
        synchronized(overlay) { overlay[guid] = w; dirty.add(guid) }
        saveOverlay()
        withContext(io) { rebuild() }
        val a = account ?: return
        val api = api ?: return
        scope.launch(io) {
            runCatching { push(api, a, guid, w) }.onFailure { Log.w(TAG, "progress for $guid kept for retry: ${it.message}") }
        }
    }

    companion object {
        private const val TAG = "JellyfinLibrary"
        private const val KEY_OVERLAY = "overlay"
        private const val KEY_LAST_SYNC = "last_sync_at"
        private const val AUTO_SYNC_MIN_AGE_MS = 10 * 60_000L
        private const val AUTO_SYNC_MIN_AGE_METERED_MS = 6 * 60 * 60_000L
        private const val T_MOVIE = "Movie"
        private const val T_SERIES = "Series"
        private const val T_SEASON = "Season"
        private const val T_EPISODE = "Episode"
        private const val CACHE_FILE = "library.bin"
        private val BROWSABLE = setOf("movies", "tvshows", "homevideos", "mixed", "")
    }
}
