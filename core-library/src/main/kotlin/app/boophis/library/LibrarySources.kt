// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.library

import android.content.Context
import android.os.Build
import app.boophis.library.jellyfin.JellyfinApi
import app.boophis.library.jellyfin.JellyfinException
import app.boophis.library.jellyfin.JellyfinLibrary
import app.boophis.model.Episode
import app.boophis.model.FolderKind
import app.boophis.model.HomeFeed
import app.boophis.model.JellyfinAccount
import app.boophis.model.JellyfinServerInfo
import app.boophis.model.LibraryFolder
import app.boophis.model.MediaLibrary
import app.boophis.model.MediaRef
import app.boophis.model.Movie
import app.boophis.model.Playable
import app.boophis.model.QuickConnectCode
import app.boophis.model.ScanReason
import app.boophis.model.ScanState
import app.boophis.model.Show
import app.boophis.model.ShowDetail
import app.boophis.model.SourceKind
import app.boophis.model.SourceManager
import app.boophis.model.WatchStateStore
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The library the UI and the player see: delegates every call to the active source (the local
 * [BoophisLibrary] or a signed-in [JellyfinLibrary]) and owns the Jellyfin sign-in.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LibrarySources(
    context: Context,
    scope: CoroutineScope,
    val local: BoophisLibrary,
    appVersion: String,
) : MediaLibrary, WatchStateStore, SourceManager {

    private val prefs = context.getSharedPreferences("boophis_sources", Context.MODE_PRIVATE)
    private val client = JellyfinApi.ClientInfo(
        deviceName = Build.MODEL ?: "Android",
        deviceId = prefs.getString(KEY_DEVICE_ID, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        },
        version = appVersion,
    )
    val jellyfinLibrary = JellyfinLibrary(context, scope, client)

    private val _streamQuality = MutableStateFlow(
        prefs.getString(KEY_STREAM_QUALITY, null)?.let { n -> app.boophis.model.StreamQuality.entries.firstOrNull { it.name == n } }
            ?: app.boophis.model.StreamQuality.ORIGINAL,
    )
    override val streamQuality: StateFlow<app.boophis.model.StreamQuality> = _streamQuality.asStateFlow()

    override fun setStreamQuality(quality: app.boophis.model.StreamQuality) {
        _streamQuality.value = quality
        prefs.edit().putString(KEY_STREAM_QUALITY, quality.name).apply()
    }

    init {
        // A data limit also makes automatic library syncs as sparing as on mobile data.
        jellyfinLibrary.dataSaver = { _streamQuality.value.limit != null }
    }

    /** Runs on the main thread right before the active source changes (the app stops and saves playback here). */
    var beforeSwitch: (() -> Unit)? = null

    private val _jellyfin = MutableStateFlow<JellyfinAccount?>(null)
    override val jellyfin: StateFlow<JellyfinAccount?> = _jellyfin.asStateFlow()

    private val _active = MutableStateFlow(SourceKind.LOCAL)
    override val active: StateFlow<SourceKind> = _active.asStateFlow()

    init {
        storedAccount()?.let { a ->
            jellyfinLibrary.connect(a)
            _jellyfin.value = JellyfinAccount(a.url, a.serverName, a.userName)
            if (prefs.getString(KEY_ACTIVE, null) == SourceKind.JELLYFIN.name) _active.value = SourceKind.JELLYFIN
        }
    }

    private fun lib(kind: SourceKind = _active.value): MediaLibrary = when (kind) {
        SourceKind.LOCAL -> local
        SourceKind.JELLYFIN -> jellyfinLibrary
    }

    private fun store(): WatchStateStore = when (_active.value) {
        SourceKind.LOCAL -> local
        SourceKind.JELLYFIN -> jellyfinLibrary
    }

    // ---- SourceManager ----

    override fun select(kind: SourceKind) {
        if (kind == SourceKind.JELLYFIN && _jellyfin.value == null) return
        if (_active.value == kind) return
        beforeSwitch?.invoke()
        _active.value = kind
        prefs.edit().putString(KEY_ACTIVE, kind.name).apply()
        lib(kind).rescan(ScanReason.APP_START)
    }

    override suspend fun checkServer(address: String): Result<JellyfinServerInfo> = withContext(Dispatchers.IO) {
        val candidates = JellyfinApi.candidates(address)
        if (candidates.isEmpty()) return@withContext Result.failure(JellyfinException("Type the server address."))
        var last: Exception? = null
        for (url in candidates) {
            try {
                val info = JellyfinApi(url, client).publicInfo()
                if (!info.has("Id") && !info.has("ServerName")) throw JellyfinException("$url isn't a Jellyfin server.")
                return@withContext Result.success(
                    JellyfinServerInfo(url, info.optString("ServerName", "Jellyfin"), info.optString("Version")),
                )
            } catch (e: Exception) {
                last = e
            }
        }
        Result.failure(last ?: JellyfinException("Can't reach the server."))
    }

    override suspend fun signIn(server: JellyfinServerInfo, userName: String, password: String): Result<JellyfinAccount> =
        withContext(Dispatchers.IO) {
            runCatching {
                val r = JellyfinApi(server.url, client).authenticateByName(userName.trim(), password)
                withContext(Dispatchers.Main) { finishSignIn(server, r) }
            }
        }

    override suspend fun startQuickConnect(server: JellyfinServerInfo): Result<QuickConnectCode> = withContext(Dispatchers.IO) {
        runCatching {
            val api = JellyfinApi(server.url, client)
            if (!api.quickConnectEnabled()) throw JellyfinException("Quick Connect is turned off on this server.")
            val (secret, code) = api.quickConnectInitiate()
            QuickConnectCode(code, secret)
        }
    }

    override suspend fun awaitQuickConnect(
        server: JellyfinServerInfo,
        code: QuickConnectCode,
        timeoutMs: Long,
    ): Result<JellyfinAccount> = withContext(Dispatchers.IO) {
        val api = JellyfinApi(server.url, client)
        val approved = withTimeoutOrNull(timeoutMs) {
            while (true) {
                if (runCatching { api.quickConnectApproved(code.secret) }.getOrDefault(false)) return@withTimeoutOrNull true
                delay(2_500)
            }
            @Suppress("UNREACHABLE_CODE") false
        } ?: false
        if (!approved) return@withContext Result.failure(JellyfinException("The code wasn't approved in time."))
        runCatching {
            val r = api.authenticateWithQuickConnect(code.secret)
            withContext(Dispatchers.Main) { finishSignIn(server, r) }
        }
    }

    /** Main thread: switches sources (which may stop playback). */
    private fun finishSignIn(server: JellyfinServerInfo, r: JellyfinApi.AuthResult): JellyfinAccount {
        val a = JellyfinLibrary.Account(server.url, server.name, r.userId, r.userName, r.token)
        if (_jellyfin.value != null) jellyfinLibrary.disconnect()
        prefs.edit()
            .putString(KEY_URL, a.url).putString(KEY_SERVER_NAME, a.serverName)
            .putString(KEY_USER_ID, a.userId).putString(KEY_USER_NAME, a.userName).putString(KEY_TOKEN, a.token)
            .apply()
        jellyfinLibrary.connect(a)
        val account = JellyfinAccount(a.url, a.serverName, a.userName)
        _jellyfin.value = account
        select(SourceKind.JELLYFIN)
        return account
    }

    override fun signOut() {
        if (_jellyfin.value == null) return
        select(SourceKind.LOCAL)
        jellyfinLibrary.disconnect()
        prefs.edit().remove(KEY_URL).remove(KEY_SERVER_NAME).remove(KEY_USER_ID).remove(KEY_USER_NAME)
            .remove(KEY_TOKEN).remove(KEY_ACTIVE).apply()
        _jellyfin.value = null
    }

    private fun storedAccount(): JellyfinLibrary.Account? {
        val url = prefs.getString(KEY_URL, null) ?: return null
        val token = prefs.getString(KEY_TOKEN, null) ?: return null
        val userId = prefs.getString(KEY_USER_ID, null) ?: return null
        return JellyfinLibrary.Account(
            url, prefs.getString(KEY_SERVER_NAME, null) ?: "Jellyfin", userId,
            prefs.getString(KEY_USER_NAME, null).orEmpty(), token,
        )
    }

    // ---- MediaLibrary (active source) ----

    override val scanState: StateFlow<ScanState> =
        _active.flatMapLatest { lib(it).scanState }.stateIn(scope, SharingStarted.Eagerly, local.scanState.value)

    override fun folders(): Flow<List<LibraryFolder>> = local.folders()
    override fun addFolder(path: String, kind: FolderKind) = local.addFolder(path, kind)
    override fun removeFolder(path: String) = local.removeFolder(path)
    override fun restoreFolder(path: String) = local.restoreFolder(path)
    override suspend fun guessKind(path: String): FolderKind = local.guessKind(path)
    override fun rescan(reason: ScanReason) = lib().rescan(reason)
    override fun hasStorageAccess(): Boolean = local.hasStorageAccess()

    override fun home(): Flow<HomeFeed> = _active.flatMapLatest { lib(it).home() }
    override fun movies(): Flow<List<Movie>> = _active.flatMapLatest { lib(it).movies() }
    override fun shows(): Flow<List<Show>> = _active.flatMapLatest { lib(it).shows() }
    override fun movie(id: Long): Flow<Movie?> = _active.flatMapLatest { lib(it).movie(id) }
    override fun showDetail(showId: Long): Flow<ShowDetail?> = _active.flatMapLatest { lib(it).showDetail(showId) }
    override fun episode(id: Long): Flow<Episode?> = _active.flatMapLatest { lib(it).episode(id) }
    override suspend fun playable(ref: MediaRef): Playable? = lib().playable(ref)
    override suspend fun nextEpisodeAfter(episodeId: Long): Episode? = lib().nextEpisodeAfter(episodeId)
    override suspend fun lastInProgress(): Playable? = lib().lastInProgress()
    override val downloads: app.boophis.model.Downloads? get() = lib().downloads
    override suspend fun transcode(ref: MediaRef, limit: app.boophis.model.StreamLimit, allowDirect: Boolean): app.boophis.model.Transcode =
        lib().transcode(ref, limit, allowDirect)
    override suspend fun stopTranscode(ref: MediaRef, stream: app.boophis.model.Transcode.Stream, positionMs: Long) =
        lib().stopTranscode(ref, stream, positionMs)
    override fun episodes(): Flow<List<Episode>> = _active.flatMapLatest { lib(it).episodes() }
    override fun sections(): Flow<List<app.boophis.model.LibrarySection>> = _active.flatMapLatest { lib(it).sections() }
    override fun sectionItems(sectionId: String): Flow<List<app.boophis.model.LibraryItem>> =
        _active.flatMapLatest { lib(it).sectionItems(sectionId) }

    // ---- WatchStateStore (active source) ----

    override suspend fun savePosition(ref: MediaRef, positionMs: Long, durationMs: Long) =
        store().savePosition(ref, positionMs, durationMs)

    override suspend fun setWatched(ref: MediaRef, watched: Boolean) = store().setWatched(ref, watched)

    companion object {
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_STREAM_QUALITY = "stream_quality"
        private const val KEY_ACTIVE = "active"
        private const val KEY_URL = "jf_url"
        private const val KEY_SERVER_NAME = "jf_server_name"
        private const val KEY_USER_ID = "jf_user_id"
        private const val KEY_USER_NAME = "jf_user_name"
        private const val KEY_TOKEN = "jf_token"
    }
}
