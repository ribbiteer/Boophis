// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.model

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class ScanReason { APP_START, CAR_SESSION_START, MANUAL }

data class ScanResult(
    val added: Int = 0,
    val updated: Int = 0,
    val removed: Int = 0,
    val unchanged: Int = 0,
    val durationMs: Long = 0,
    val finishedAt: Long = 0,
    /** Human-readable error, null on success. */
    val error: String? = null,
)

sealed interface ScanState {
    /** [last] is the most recent finished scan, persisted across restarts; null before the very first. */
    data class Idle(val last: ScanResult? = null) : ScanState

    /**
     * [filesSeen] counts video files visited so far in this pass. [folder] is the folder being
     * read right now (null between folders), so the UI can say "Looking in Shows · SD card…".
     */
    data class Scanning(val reason: ScanReason, val filesSeen: Int = 0, val folder: LibraryFolder? = null) : ScanState
}

enum class FolderKind { MOVIES, SHOWS }

/** How a folder became part of the library. */
enum class FolderSource {
    /** Found automatically: a top-level `Movies/`, `TV/`, `Shows/` or `TV Shows/` on a volume. */
    DETECTED,

    /** Chosen by the user on the Library folders screen. */
    ADDED,
}

/** One folder the library reads (or, for a disabled detected folder, would read). */
data class LibraryFolder(
    /** Absolute path; the folder's identity. */
    val path: String,
    val kind: FolderKind,
    val source: FolderSource,
    /** "Phone" for the primary volume, otherwise the volume's description (e.g. "SD card"). */
    val volumeLabel: String,
    /** Path relative to its volume, e.g. "Movies" or "Videos/Films". */
    val displayPath: String,
    /** Detected folders can be turned off; added folders are always enabled. */
    val enabled: Boolean,
    /** Movies (MOVIES) or shows (SHOWS) indexed from this folder; null until a scan has read it. */
    val itemCount: Int?,
    /** False when the folder is missing right now (e.g. SD card removed). Its items stay indexed. */
    val available: Boolean,
)

enum class SectionKind { MOVIES, SHOWS, MIXED }

/**
 * A library as the user knows it: the local index has "Movies" and "Shows"; a Jellyfin server has
 * the user's own libraries ("Movies", "TV Shows", "Kids", ...). [artwork] is a 16:9 image or null.
 */
data class LibrarySection(
    val id: String,
    val name: String,
    val kind: SectionKind,
    val artwork: String? = null,
    val itemCount: Int = 0,
)

/**
 * Read side of the library plus scan control. Implemented by core-library (Room-backed).
 * All flows re-emit whenever the index or watch state changes. All functions are main-safe.
 */
interface MediaLibrary {
    val scanState: StateFlow<ScanState>

    /**
     * Every folder: detected ones (enabled or not) followed by added ones, each group sorted by
     * volume then path. Re-emits after scans and after any folder change.
     */
    fun folders(): Flow<List<LibraryFolder>>

    /**
     * Adds [path] as a library folder of [kind] (persisted) and starts a rescan. Adding a folder
     * that is already detected just sets its kind and enables it. Paths inside or containing an
     * existing folder are allowed; files are never indexed twice.
     */
    fun addFolder(path: String, kind: FolderKind)

    /** Removes an added folder, or disables a detected one (persisted), then rescans. */
    fun removeFolder(path: String)

    /** Re-enables a disabled detected folder, then rescans. */
    fun restoreFolder(path: String)

    /**
     * Best guess for a folder about to be added: SHOWS when its name is TV/Shows/TV Shows or it
     * holds `Season NN` folders or SxxEyy-named files near the top, otherwise MOVIES.
     */
    suspend fun guessKind(path: String): FolderKind

    /**
     * Starts an incremental rescan (path + size + mtime) of every enabled library folder.
     * Calls while a scan is running are coalesced into one follow-up pass. Never blocks.
     */
    fun rescan(reason: ScanReason)

    /** True once storage access is granted (MANAGE_EXTERNAL_STORAGE). */
    fun hasStorageAccess(): Boolean

    fun home(): Flow<HomeFeed>

    /** All movies, sorted A–Z by sortTitle. */
    fun movies(): Flow<List<Movie>>

    /** All shows, sorted A–Z by sortTitle. */
    fun shows(): Flow<List<Show>>

    fun movie(id: Long): Flow<Movie?>

    fun showDetail(showId: Long): Flow<ShowDetail?>

    fun episode(id: Long): Flow<Episode?>

    suspend fun playable(ref: MediaRef): Playable?

    /** Next episode in (season, episode) order after [episodeId], skipping Specials; null at the end. */
    suspend fun nextEpisodeAfter(episodeId: Long): Episode?

    /** The most recently played item that is still in progress (for Android Auto "open to Resume"). */
    suspend fun lastInProgress(): Playable?

    /** Every episode (any order); used by search. */
    fun episodes(): Flow<List<Episode>>

    /** The libraries, in the server's order (local: Movies, then Shows; empty ones left out). */
    fun sections(): Flow<List<LibrarySection>>

    /** Movies and shows in one library, A–Z. */
    fun sectionItems(sectionId: String): Flow<List<LibraryItem>>

    /**
     * A server-side conversion of [ref] that any phone can decode (H.264 + AAC over HLS) within
     * [limit]. With [allowDirect], the server may answer [Transcode.Direct] when the original
     * already fits (data saver); without it (decoder fallback) it always converts. Local sources
     * have no server: [Transcode.None].
     */
    suspend fun transcode(ref: MediaRef, limit: StreamLimit = StreamLimit.FALLBACK, allowDirect: Boolean = false): Transcode = Transcode.None

    /** Tells the server a [Transcode.Stream] is no longer needed, so it can stop converting. */
    suspend fun stopTranscode(ref: MediaRef, stream: Transcode.Stream, positionMs: Long) {}

    /** Saving server items on the phone; null for sources whose files already are on the phone. */
    val downloads: Downloads? get() = null
}

/**
 * Server items saved on the phone at full quality. A saved item plays from the phone (no data,
 * works offline); progress still goes to the server when there's a connection.
 */
interface Downloads {
    /** Every item with a download (queued, running, done or failed). Items not in the map have none. */
    val states: StateFlow<Map<MediaRef, DownloadState>>

    /** Queues [refs] (already saved or queued ones are skipped). Waits for Wi-Fi. */
    fun download(refs: List<MediaRef>)

    /** Cancels or deletes the downloads of [refs]. */
    fun remove(refs: List<MediaRef>)
}

sealed interface DownloadState {
    /** Waiting to start; [forWifi] when it's held back until the phone is on Wi-Fi. */
    data class Queued(val forWifi: Boolean = false) : DownloadState

    /** [fraction] of the file so far, null while the size is unknown. */
    data class Running(val fraction: Float?) : DownloadState

    data class Done(val sizeBytes: Long) : DownloadState

    /** [message] is fit for the UI. */
    data class Failed(val message: String) : DownloadState
}

/** Result of [MediaLibrary.transcode]. */
sealed interface Transcode {
    /** No server can convert this item (local files). */
    data object None : Transcode

    /** The original already fits the limit: play it as is. */
    data object Direct : Transcode

    /** The server won't or can't convert it; [message] is fit for the player's error screen. */
    data class Refused(val message: String) : Transcode

    /** An HLS stream to play instead; [playSessionId] identifies the server's conversion job. */
    data class Stream(
        val url: String,
        val httpHeaders: Map<String, String>,
        val playSessionId: String,
    ) : Transcode {
        // The URL carries the access token: never print it.
        override fun toString() = "Transcode.Stream(session=$playSessionId)"
    }
}

/** Local section ids, shared by the local library and the UI. */
object LocalSections {
    const val MOVIES = "local:movies"
    const val SHOWS = "local:shows"
}

/** Write side for playback progress. Implemented by core-library. */
interface WatchStateStore {
    /**
     * Persists the position. The implementation applies [app.boophis.model.rules.ResumePolicy]
     * (marks watched at ≥ 92 % and clears the resume point).
     */
    suspend fun savePosition(ref: MediaRef, positionMs: Long, durationMs: Long)

    suspend fun setWatched(ref: MediaRef, watched: Boolean)
}
