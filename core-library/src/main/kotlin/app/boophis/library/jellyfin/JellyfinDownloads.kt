// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.library.jellyfin

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import app.boophis.model.DownloadState
import app.boophis.model.MediaRef
import app.boophis.model.TrackInfo
import app.boophis.model.TrackType
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Jellyfin items saved on the phone through Android's DownloadManager: the original file (no
 * re-encoding) plus its external subtitles, in Boophis's own folder
 * (Android/data/<app>/files/Movies/Jellyfin, removed with the app, kept through updates and
 * car-ready reinstalls). Wi-Fi only. The index lives in the app's private files.
 */
internal class JellyfinDownloads(context: Context, private val scope: CoroutineScope) {
    private val app = context.applicationContext
    private val dm: DownloadManager? = app.getSystemService(DownloadManager::class.java)
    // Not inside filesDir/jellyfin: the library cache drops stray .json files there.
    private val indexFile = File(app.filesDir, "jellyfin_downloads.json")

    /** Where the files go; null when shared storage isn't available right now. */
    private val dir: File? get() = app.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.let { File(it, SUBDIR) }

    private val entries = LinkedHashMap<String, DownloadEntry>() // by Jellyfin item id
    private val failures = HashMap<String, String>()
    private val _states = MutableStateFlow<Map<MediaRef, DownloadState>>(emptyMap())
    val states: StateFlow<Map<MediaRef, DownloadState>> = _states.asStateFlow()
    private var poll: Job? = null

    init {
        synchronized(entries) {
            runCatching { if (indexFile.isFile) DownloadIndex.decode(indexFile.readText()).forEach { entries[it.guid] = it } }
                .onFailure { Log.w(TAG, "download index unreadable", it) }
        }
        refresh()
    }

    /** The saved file, once complete and still on the phone. */
    fun localFile(guid: String): File? {
        val e = synchronized(entries) { entries[guid] } ?: return null
        if (!e.done) return null
        return dir?.let { File(it, e.file) }?.takeIf { it.isFile }
    }

    /** Saved external subtitles of [guid], as local files. */
    fun localSubtitles(guid: String): List<TrackInfo> {
        val e = synchronized(entries) { entries[guid] } ?: return emptyList()
        val d = dir ?: return emptyList()
        return e.subs.mapNotNull { s -> File(d, s.file).takeIf { it.isFile }?.let { s.track.copy(externalPath = it.path) } }
    }

    /** Saved items, newest download first. */
    fun doneRefs(): List<MediaRef> = synchronized(entries) {
        entries.values.filter { it.done }.sortedByDescending { it.addedAt }.map { it.ref }
    }

    fun has(guid: String): Boolean = synchronized(entries) { guid in entries && guid !in failures }

    /**
     * Queues [guid]'s original file from [url] with [headers] (auth), plus [subtitles] (remote
     * TrackInfos). Returns an error for the UI, or null when queued.
     */
    fun enqueue(
        guid: String, ref: MediaRef, title: String, url: String, headers: Map<String, String>,
        container: String, sizeBytes: Long, subtitles: List<TrackInfo>,
    ): String? {
        val dm = dm ?: return "This phone has no download service."
        val d = dir ?: return "The phone's storage isn't available right now."
        d.mkdirs()
        if (sizeBytes > 0 && d.usableSpace < sizeBytes + FREE_MARGIN) return "Not enough space on the phone for this video."
        remove(guid) // a failed or stale earlier attempt
        val name = "$guid.${DownloadIndex.extension(container)}"
        fun request(u: String, file: String, visible: Boolean) = DownloadManager.Request(Uri.parse(u))
            .apply { headers.forEach { (k, v) -> addRequestHeader(k, v) } }
            .setAllowedOverMetered(false)
            .setAllowedOverRoaming(false)
            .setTitle(title)
            .setDescription("Boophis")
            .setNotificationVisibility(
                if (visible) DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED else DownloadManager.Request.VISIBILITY_HIDDEN,
            )
            .setDestinationInExternalFilesDir(app, Environment.DIRECTORY_MOVIES, "$SUBDIR/$file")
        return try {
            val id = dm.enqueue(request(url, name, visible = true))
            val subs = subtitles.mapIndexedNotNull { i, t ->
                val src = t.externalPath ?: return@mapIndexedNotNull null
                val ext = src.substringBefore('?').substringAfterLast('.', "srt")
                val file = "$guid.sub$i.$ext"
                // Hidden: a subtitle is a few KB and needs no notification of its own.
                val sid = runCatching { dm.enqueue(request(src, file, visible = false)) }.getOrDefault(-1L)
                DownloadEntry.Sub(t.copy(externalPath = null), file, sid)
            }
            synchronized(entries) {
                entries[guid] = DownloadEntry(guid, ref, name, id, subs, done = false, addedAt = System.currentTimeMillis())
                failures.remove(guid)
            }
            save()
            refresh()
            null
        } catch (e: Exception) {
            Log.w(TAG, "enqueue $guid", e)
            "Couldn't start the download (${e.message ?: e::class.java.simpleName})."
        }
    }

    /** Cancels and deletes [guid]'s download (file and subtitles). */
    fun remove(guid: String) {
        val e = synchronized(entries) { failures.remove(guid); entries.remove(guid) } ?: return
        val ids = (listOf(e.dmId) + e.subs.map { it.dmId }).filter { it >= 0 }.toLongArray()
        if (ids.isNotEmpty()) runCatching { dm?.remove(*ids) }
        dir?.let { d -> (listOf(e.file) + e.subs.map { it.file }).forEach { File(d, it).delete() } }
        save()
        publish()
    }

    /** Re-reads DownloadManager, updates [states], and keeps polling while something is in progress. */
    fun refresh() {
        val dm = dm ?: return
        val snapshot = synchronized(entries) { entries.values.toList() }
        val live = snapshot.filter { !it.done }
        val rows = HashMap<Long, DownloadIndex.Row>()
        if (live.isNotEmpty()) {
            val ids = live.map { it.dmId }.toLongArray()
            runCatching {
                dm.query(DownloadManager.Query().setFilterById(*ids))?.use { c ->
                    val iId = c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
                    val iSt = c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                    val iRe = c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
                    val iSo = c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                    val iTo = c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                    while (c.moveToNext()) rows[c.getLong(iId)] = DownloadIndex.Row(c.getInt(iSt), c.getInt(iRe), c.getLong(iSo), c.getLong(iTo))
                }
            }.onFailure { Log.w(TAG, "query", it) }
        }
        var changed = false
        synchronized(entries) {
            for (e in live) {
                val row = rows[e.dmId]
                when (val s = if (row == null) DownloadState.Failed("The download was cancelled.") else DownloadIndex.state(row)) {
                    is DownloadState.Done -> { entries[e.guid] = e.copy(done = true); changed = true }
                    is DownloadState.Failed -> failures[e.guid] = s.message
                    else -> failures.remove(e.guid)
                }
            }
            // A finished file deleted behind Boophis's back (e.g. from the system Downloads app).
            val d = dir
            if (d != null) {
                entries.values.filter { it.done && !File(d, it.file).isFile }.map { it.guid }.forEach { entries.remove(it); changed = true }
            }
        }
        if (changed) save()
        publish(rows)
        val active = synchronized(entries) { entries.values.any { !it.done && it.guid !in failures } }
        if (active && poll?.isActive != true) {
            poll = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                while (isActive) {
                    delay(POLL_MS)
                    refresh()
                    if (synchronized(entries) { entries.values.none { !it.done && it.guid !in failures } }) break
                }
            }
        }
    }

    private fun publish(rows: Map<Long, DownloadIndex.Row> = emptyMap()) {
        val out = LinkedHashMap<MediaRef, DownloadState>()
        synchronized(entries) {
            for (e in entries.values) {
                out[e.ref] = when {
                    e.done -> DownloadState.Done(dir?.let { File(it, e.file).length() } ?: 0L)
                    e.guid in failures -> DownloadState.Failed(failures.getValue(e.guid))
                    else -> rows[e.dmId]?.let { DownloadIndex.state(it) } ?: _states.value[e.ref] ?: DownloadState.Queued()
                }
            }
        }
        _states.value = out
    }

    private fun save() {
        val text = synchronized(entries) { DownloadIndex.encode(entries.values.toList()) }
        runCatching {
            indexFile.parentFile?.mkdirs()
            val tmp = File(indexFile.path + ".tmp")
            tmp.writeText(text)
            tmp.renameTo(indexFile)
        }.onFailure { Log.w(TAG, "download index not saved", it) }
    }

    companion object {
        private const val TAG = "JellyfinDownloads"
        private const val SUBDIR = "Jellyfin"
        private const val POLL_MS = 1_000L
        /** Leave room for the system and other apps. */
        private const val FREE_MARGIN = 500L * 1024 * 1024
    }
}

internal data class DownloadEntry(
    val guid: String,
    val ref: MediaRef,
    /** File name inside the downloads folder. */
    val file: String,
    val dmId: Long,
    val subs: List<Sub>,
    val done: Boolean,
    val addedAt: Long,
) {
    /** An external subtitle: its track info (no path) and file name. */
    data class Sub(val track: TrackInfo, val file: String, val dmId: Long)
}

/** The download index format and DownloadManager status mapping (pure, unit-tested). */
internal object DownloadIndex {
    data class Row(val status: Int, val reason: Int, val soFar: Long, val total: Long)

    fun state(r: Row): DownloadState = when (r.status) {
        DownloadManager.STATUS_SUCCESSFUL -> DownloadState.Done(r.total.coerceAtLeast(r.soFar))
        DownloadManager.STATUS_FAILED -> DownloadState.Failed(failure(r.reason))
        DownloadManager.STATUS_PAUSED -> when (r.reason) {
            DownloadManager.PAUSED_QUEUED_FOR_WIFI, DownloadManager.PAUSED_WAITING_FOR_NETWORK -> DownloadState.Queued(forWifi = true)
            else -> DownloadState.Running(fraction(r)) // waiting to retry: still on its way
        }
        DownloadManager.STATUS_RUNNING -> DownloadState.Running(fraction(r))
        else -> DownloadState.Queued()
    }

    private fun fraction(r: Row): Float? = if (r.total > 0) (r.soFar.toFloat() / r.total).coerceIn(0f, 1f) else null

    fun failure(reason: Int): String = when (reason) {
        401, 403 -> "This Jellyfin account isn't allowed to download. The server's admin can allow it."
        404 -> "The server no longer has this video."
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Not enough space on the phone."
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "The phone's storage isn't available."
        DownloadManager.ERROR_HTTP_DATA_ERROR, DownloadManager.ERROR_CANNOT_RESUME -> "The connection broke off. Try again."
        in 500..599 -> "The server had an error ($reason). Try again later."
        else -> "Download failed ($reason)."
    }

    /** First container name the server gives ("mov,mp4,m4a" → "mp4" for the mp4 family). */
    fun extension(container: String?): String {
        val c = container?.lowercase()?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        return when {
            c.isEmpty() -> "mkv"
            "mp4" in c -> "mp4"
            "matroska" in c || "mkv" in c -> "mkv"
            else -> c.first().filter { it.isLetterOrDigit() }.ifEmpty { "mkv" }
        }
    }

    fun encode(list: List<DownloadEntry>): String = JSONObject().put("version", 1).put(
        "items",
        JSONArray().apply {
            list.forEach { e ->
                put(
                    JSONObject()
                        .put("guid", e.guid).put("kind", e.ref.kind.name).put("id", e.ref.id)
                        .put("file", e.file).put("dm", e.dmId).put("done", e.done).put("added", e.addedAt)
                        .put(
                            "subs",
                            JSONArray().apply {
                                e.subs.forEach { s ->
                                    put(
                                        JSONObject().put("file", s.file).put("dm", s.dmId)
                                            .put("lang", s.track.language ?: JSONObject.NULL).put("label", s.track.label ?: JSONObject.NULL)
                                            .put("codec", s.track.codec ?: JSONObject.NULL)
                                            .put("default", s.track.isDefault).put("forced", s.track.isForced)
                                            .put("hi", s.track.isHearingImpaired),
                                    )
                                }
                            },
                        ),
                )
            }
        },
    ).toString()

    fun decode(text: String): List<DownloadEntry> {
        val arr = JSONObject(text).optJSONArray("items") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            runCatching {
                val o = arr.getJSONObject(i)
                val subs = o.optJSONArray("subs") ?: JSONArray()
                DownloadEntry(
                    guid = o.getString("guid"),
                    ref = MediaRef(MediaRef.Kind.valueOf(o.getString("kind")), o.getLong("id")),
                    file = o.getString("file"),
                    dmId = o.getLong("dm"),
                    subs = (0 until subs.length()).map { j ->
                        val s = subs.getJSONObject(j)
                        DownloadEntry.Sub(
                            TrackInfo(
                                type = TrackType.SUBTITLE,
                                language = s.optString("lang").takeIf { !s.isNull("lang") && it.isNotEmpty() },
                                label = s.optString("label").takeIf { !s.isNull("label") && it.isNotEmpty() },
                                codec = s.optString("codec").takeIf { !s.isNull("codec") && it.isNotEmpty() },
                                isDefault = s.optBoolean("default"),
                                isForced = s.optBoolean("forced"),
                                isHearingImpaired = s.optBoolean("hi"),
                            ),
                            s.getString("file"), s.optLong("dm", -1),
                        )
                    },
                    done = o.optBoolean("done"),
                    addedAt = o.optLong("added"),
                )
            }.getOrNull()
        }
    }
}
