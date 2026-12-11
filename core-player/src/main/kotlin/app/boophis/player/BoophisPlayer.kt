// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import app.boophis.model.AutoNextCountdown
import app.boophis.model.Episode
import app.boophis.model.MediaLibrary
import app.boophis.model.MediaRef
import app.boophis.model.Playable
import app.boophis.model.PlayerController
import app.boophis.model.PlayerState
import app.boophis.model.TrackInfo
import app.boophis.model.TrackType
import app.boophis.model.StreamLimit
import app.boophis.model.StreamQuality
import app.boophis.model.Transcode
import app.boophis.model.WatchStateStore
import app.boophis.model.rules.ResumePolicy
import app.boophis.model.rules.TrackSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

/**
 * The player core: one ExoPlayer for the process, KICKOFF §6 automation on top.
 * Must be created and used on the main thread; [scope] must be a main-thread scope.
 */
@OptIn(UnstableApi::class)
class BoophisPlayer(
    context: Context,
    private val library: MediaLibrary,
    private val watch: WatchStateStore,
    private val scope: CoroutineScope,
    /** Jellyfin streaming data level (null: always original quality). */
    private val streamQuality: StateFlow<StreamQuality>? = null,
) : PlayerController {

    private val appContext = context.applicationContext
    val exoPlayer: ExoPlayer = PlayerEngine.create(appContext)
    private val prefs = appContext.getSharedPreferences("boophis_player", Context.MODE_PRIVATE)
    /** Server artwork for the media session, kept so replays and offline plays need no download. */
    private val artCache = File(appContext.cacheDir, "session_art")

    private val _state = MutableStateFlow(PlayerState())
    override val state: StateFlow<PlayerState> = _state.asStateFlow()

    private var current: Playable? = null
    private var nextEpisode: Episode? = null
    private var tracksApplied = false
    private var loadJob: Job? = null
    private var tickJob: Job? = null
    private var countdownJob: Job? = null
    private var openWatchdog: Job? = null
    private var lastSaveAt = 0L
    /** The server conversion playing now, if direct play of [current] failed. */
    private var transcode: Transcode.Stream? = null
    /** A conversion was already asked for [current] (once per item). */
    private var transcodeTried = false

    init {
        DataMeter.init(appContext)
        exoPlayer.volume = prefs.getFloat(KEY_VOLUME, 1f)
        exoPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                publish()
                if (isPlaying) startTicker() else { saveProgress(force = true); DataMeter.flush() }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                publish()
                if (playbackState == Player.STATE_ENDED) onEnded()
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (!tracksApplied && !tracks.isEmpty) {
                    tracksApplied = true
                    applyAutoTracks(tracks)
                }
            }

            override fun onPlayerError(error: PlaybackException) = handleError(error)

            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                publish()
            }

            override fun onVolumeChanged(volume: Float) {
                prefs.edit().putFloat(KEY_VOLUME, volume).apply()
            }
        })
    }

    private fun handleError(error: PlaybackException) {
        Log.e(TAG, "playback error", error)
        val item = current
        if (item != null && TranscodeFallback.shouldRetry(error.errorCode, item.file.isRemote || item.file.serverBacked, transcode != null, transcodeTried)) {
            // No error screen: keep "buffering" while the server starts converting.
            transcodeTried = true
            val at = exoPlayer.currentPosition.coerceAtLeast(0)
            Log.i(TAG, "direct play failed (${error.errorCodeName}); asking the server to convert ${item.ref} from ${at}ms")
            openWatchdog?.cancel()
            _state.update { it.copy(error = null, isBuffering = true, isPlaying = false) }
            loadJob?.cancel()
            loadJob = scope.launch { playTranscoded(item, at) }
            return
        }
        val msg = if (transcode != null) "The server's converted stream failed (${error.errorCodeName})." else describe(error)
        _state.update { it.copy(error = msg, isPlaying = false, isBuffering = false) }
    }

    /**
     * Debug builds only (adb hook): behaves as if the decoder had just failed with
     * NO_EXCEEDS_CAPABILITIES, to test the server-conversion fallback on phones that decode everything.
     */
    fun debugSimulateDecoderError() {
        exoPlayer.stop()
        handleError(PlaybackException("simulated decoder failure", null, PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES))
    }

    // ---- PlayerController ----

    override fun play(ref: MediaRef, fromStart: Boolean) {
        loadJob?.cancel()
        cancelCountdown()
        // Clear any ended/error flag right away so the player screen doesn't bounce out.
        _state.update { it.copy(ended = false, error = null, autoNext = null, isBuffering = true) }
        loadJob = scope.launch {
            saveProgress(force = true)
            val item = library.playable(ref)
            if (item == null) {
                _state.value = PlayerState(error = "This video is no longer in the library.")
                return@launch
            }
            load(item, fromStart)
        }
    }

    override fun togglePlayPause() {
        if (exoPlayer.playbackState == Player.STATE_ENDED) {
            exoPlayer.seekTo(0)
            exoPlayer.play()
        } else if (exoPlayer.playWhenReady) {
            exoPlayer.pause()
        } else {
            resume()
        }
    }

    override fun pause() {
        exoPlayer.pause()
    }

    override fun resume() {
        if (current == null) return
        if (exoPlayer.playbackState == Player.STATE_IDLE) exoPlayer.prepare()
        exoPlayer.play()
    }

    override fun seekTo(positionMs: Long) {
        val dur = exoPlayer.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
        exoPlayer.seekTo(positionMs.coerceIn(0, dur))
        publish()
    }

    override fun seekBy(deltaMs: Long) = seekTo(exoPlayer.currentPosition + deltaMs)

    override fun skipToNext() {
        val next = _state.value.autoNext?.next ?: nextEpisode ?: return
        cancelCountdown()
        scope.launch {
            markCurrentWatched()
            load(next, fromStart = false)
        }
    }

    override fun skipToPrevious() {
        if (exoPlayer.currentPosition > 5_000) {
            seekTo(0)
            return
        }
        val ep = current as? Episode ?: run { seekTo(0); return }
        scope.launch {
            val eps = library.showDetail(ep.showId).first()?.episodes.orEmpty()
                .filter { it.seasonNumber > 0 }
                .sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
            val idx = eps.indexOfFirst { it.id == ep.id }
            val prev = if (idx > 0) eps[idx - 1] else null
            if (prev == null) seekTo(0) else {
                saveProgress(force = true)
                load(prev, fromStart = true)
            }
        }
    }

    override fun cancelAutoNext() {
        if (_state.value.autoNext == null) return
        cancelCountdown()
        _state.update { it.copy(autoNext = null, ended = true) }
    }

    override fun stop() {
        loadJob?.cancel()
        cancelCountdown()
        saveProgress(force = true)
        endTranscode()
        tickJob?.cancel()
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
        current = null
        nextEpisode = null
        _state.value = PlayerState()
    }

    /** Pause and persist (car disconnect, app going away). */
    fun pauseAndSave() {
        exoPlayer.pause()
        saveProgress(force = true)
        DataMeter.flush()
    }

    /** Has an item loaded (playing or paused). */
    val hasMedia: Boolean get() = current != null

    // ---- internals ----

    /**
     * Plays [item]: directly, or through the server's conversion [via] (then from [startAt], the
     * position where direct play failed). Any other load ends a conversion still running.
     */
    private suspend fun load(item: Playable, fromStart: Boolean, requested: Transcode.Stream? = null, startAt: Long? = null) {
        endTranscode()
        var via = requested
        val limit = streamQuality?.value?.limit
        if (via == null && item.file.isRemote && limit != null) {
            // Data saver: the server sends the original only if it already fits the limit.
            when (val t = library.transcode(item.ref, limit, allowDirect = true)) {
                is Transcode.Stream -> via = t
                Transcode.Direct, Transcode.None -> Unit
                is Transcode.Refused -> {
                    // Don't quietly stream full quality on a data plan.
                    current = item
                    nextEpisode = null
                    _state.value = PlayerState(item = item, error = t.message)
                    return
                }
            }
        }
        current = item
        transcode = via
        if (requested == null) transcodeTried = false
        tracksApplied = false
        nextEpisode = (item as? Episode)?.let { library.nextEpisodeAfter(it.id) }
        val remote = item.file.isRemote
        if (remote) PlayerEngine.http.setDefaultRequestProperties(via?.httpHeaders ?: item.file.httpHeaders)
        fun uriOf(path: String): Uri = if (path.startsWith("http://") || path.startsWith("https://")) Uri.parse(path) else Uri.fromFile(File(path))
        val subs = item.file.tracks.filter { it.type == TrackType.SUBTITLE && it.externalPath != null }.mapNotNull { t ->
            val ext = t.externalPath!!
            val mime = subtitleMime(ext) ?: return@mapNotNull null
            MediaItem.SubtitleConfiguration.Builder(uriOf(ext))
                .setMimeType(mime)
                .setLanguage(t.language)
                .setLabel(t.label)
                .setSelectionFlags(
                    (if (t.isForced) C.SELECTION_FLAG_FORCED else 0) or (if (t.isDefault) C.SELECTION_FLAG_DEFAULT else 0),
                )
                .setRoleFlags(if (t.isHearingImpaired) C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND else 0)
                .build()
        }
        val art = withContext(Dispatchers.IO) { artworkJpeg(item.artwork.thumb ?: item.artwork.poster, artCache) }
        val mediaItem = MediaItem.Builder()
            .setUri(uriOf(via?.url ?: item.file.path))
            .apply { if (via != null) setMimeType(MimeTypes.APPLICATION_M3U8) }
            .setMediaId("${item.ref.kind}:${item.ref.id}")
            .setSubtitleConfigurations(subs)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(displayTitle(item))
                    .setArtist((item as? Episode)?.showTitle)
                    .setArtworkData(art, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    .build(),
            )
            .build()
        val start = if (startAt != null) {
            startAt.takeIf { it > 0 }
        } else if (fromStart) {
            null
        } else {
            // Re-read watch state: the library item may be stale relative to the last save.
            val fresh = withContext(NonCancellable) { library.playable(item.ref) } ?: item
            ResumePolicy.resumePosition(fresh.watch)
        }
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
            .clearOverrides()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        exoPlayer.setMediaItem(mediaItem, start ?: 0L)
        exoPlayer.prepare()
        exoPlayer.play()
        lastSaveAt = System.currentTimeMillis()
        _state.value = PlayerState(item = item, isBuffering = true, positionMs = start ?: 0L, hasNext = nextEpisode != null)
        // A file that never yields tracks (unsupported/odd container) must not hang the player forever.
        openWatchdog?.cancel()
        openWatchdog = scope.launch {
            val timeout = if (remote) REMOTE_OPEN_TIMEOUT_MS else OPEN_TIMEOUT_MS
            delay(timeout)
            if (current?.ref == item.ref && !tracksApplied && _state.value.error == null) {
                Log.w(TAG, "no tracks after ${timeout}ms: ${if (remote) "remote ${item.ref}" else item.file.path}")
                exoPlayer.stop()
                val msg = when {
                    via != null -> "The server is too slow converting this video right now."
                    remote -> "The server is too slow to start this video right now."
                    else -> "Couldn't open this video (unsupported file layout)."
                }
                _state.update { it.copy(error = msg, isBuffering = false, isPlaying = false) }
            }
        }
        Log.i(TAG, "load ${item.ref} start=$start next=${nextEpisode?.code}${if (via != null) " (server conversion)" else ""}")
    }

    /** Direct play of [item] hit a decoder error: play the server's H.264/AAC conversion instead. */
    private suspend fun playTranscoded(item: Playable, atMs: Long) {
        val t = library.transcode(item.ref, streamQuality?.value?.limit ?: StreamLimit.FALLBACK, allowDirect = false)
        if (current?.ref != item.ref) {
            if (t is Transcode.Stream) withContext(NonCancellable) { library.stopTranscode(item.ref, t, atMs) }
            return
        }
        when (t) {
            is Transcode.Stream -> load(item, fromStart = false, requested = t, startAt = atMs)
            is Transcode.Refused -> _state.update { it.copy(error = t.message, isBuffering = false, isPlaying = false) }
            Transcode.Direct, Transcode.None -> _state.update { it.copy(error = "This phone can't decode this video format.", isBuffering = false, isPlaying = false) }
        }
    }

    /** Lets the server stop converting (playback moved on or stopped). */
    private fun endTranscode() {
        val t = transcode ?: return
        val item = current ?: return
        transcode = null
        val pos = exoPlayer.currentPosition.coerceAtLeast(0)
        scope.launch { withContext(NonCancellable) { library.stopTranscode(item.ref, t, pos) } }
    }

    private fun applyAutoTracks(tracks: Tracks) {
        val audio = mutableListOf<Pair<Tracks.Group, Int>>()
        val text = mutableListOf<Pair<Tracks.Group, Int>>()
        for (g in tracks.groups) {
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                when (g.type) {
                    C.TRACK_TYPE_AUDIO -> audio += g to i
                    C.TRACK_TYPE_TEXT -> text += g to i
                }
            }
        }
        val audioInfo = audio.map { (g, i) -> g.getTrackFormat(i).toTrackInfo(TrackType.AUDIO) }
        val textInfo = text.map { (g, i) -> g.getTrackFormat(i).toTrackInfo(TrackType.SUBTITLE) }
        val choice = TrackSelection.choose(audioInfo, textInfo)
        val b = exoPlayer.trackSelectionParameters.buildUpon()
        choice.audioIndex?.let { idx ->
            val (g, i) = audio[idx]
            b.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
        }
        val sub = choice.subtitleIndex
        if (sub == null) {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            val (g, i) = text[sub]
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            b.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
        }
        exoPlayer.trackSelectionParameters = b.build()
        Log.i(TAG, "auto tracks: audio=${choice.audioIndex?.let { audioInfo[it].language }} sub=${sub?.let { textInfo[it].language + if (textInfo[it].isForced) "(forced)" else "" } ?: "off"} of ${audioInfo.size}a/${textInfo.size}s")
    }

    private fun onEnded() {
        val item = current ?: return
        scope.launch { markCurrentWatched() }
        val next = nextEpisode
        if (item is Episode && next != null) {
            startCountdown(next)
        } else {
            _state.update { it.copy(ended = true, isPlaying = false) }
        }
    }

    private fun startCountdown(next: Episode) {
        cancelCountdown()
        countdownJob = scope.launch {
            for (s in AUTO_NEXT_SECONDS downTo 1) {
                _state.update { it.copy(autoNext = AutoNextCountdown(next, s), isPlaying = false) }
                delay(1_000)
            }
            _state.update { it.copy(autoNext = null) }
            load(next, fromStart = false)
        }
    }

    private fun cancelCountdown() {
        countdownJob?.cancel()
        countdownJob = null
    }

    private suspend fun markCurrentWatched() {
        val item = current ?: return
        val dur = exoPlayer.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: item.file.durationMs
        withContext(NonCancellable) { watch.savePosition(item.ref, dur, dur) }
    }

    private fun saveProgress(force: Boolean) {
        val item = current ?: return
        val pos = exoPlayer.currentPosition
        val dur = exoPlayer.duration.takeIf { it != C.TIME_UNSET } ?: 0L
        if (dur <= 0 && pos <= 0) return
        if (exoPlayer.playbackState == Player.STATE_ENDED) return // handled by markCurrentWatched
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveAt < SAVE_INTERVAL_MS) return
        lastSaveAt = now
        scope.launch { withContext(NonCancellable) { watch.savePosition(item.ref, pos, dur) } }
    }

    private fun startTicker() {
        tickJob?.cancel()
        tickJob = scope.launch {
            while (isActive) {
                publish()
                saveProgress(force = false)
                delay(500)
            }
        }
    }

    private fun publish() {
        val item = current
        val vs = exoPlayer.videoSize
        _state.update {
            it.copy(
                item = item,
                isPlaying = exoPlayer.isPlaying,
                isBuffering = exoPlayer.playbackState == Player.STATE_BUFFERING,
                positionMs = exoPlayer.currentPosition.coerceAtLeast(0),
                durationMs = exoPlayer.duration.takeIf { d -> d != C.TIME_UNSET } ?: (item?.file?.durationMs ?: 0),
                videoAspectRatio = if (vs.width > 0 && vs.height > 0) vs.width * vs.pixelWidthHeightRatio / vs.height else null,
                hasNext = nextEpisode != null,
                ended = if (exoPlayer.playbackState == Player.STATE_ENDED) it.ended else false,
                error = if (exoPlayer.playerError == null) null else it.error,
            )
        }
    }

    private fun Format.toTrackInfo(type: TrackType) = TrackInfo(
        type = type,
        language = language,
        label = label,
        codec = sampleMimeType,
        channels = channelCount.takeIf { it != Format.NO_VALUE },
        isDefault = (selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0,
        isForced = (selectionFlags and C.SELECTION_FLAG_FORCED) != 0,
        isHearingImpaired = (roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND) != 0,
    )

    private fun describe(e: PlaybackException): String = when (e.errorCode) {
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "The file is missing. Try Rescan."
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> "Boophis can't read this file. Allow All files access."
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> "This phone can't decode this video format."
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Can't reach the Jellyfin server. Check the connection."
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "The server refused this video. Try signing in again."
        else -> "Playback failed (${e.errorCodeName})."
    }

    fun release() {
        stop()
        exoPlayer.release()
    }

    companion object {
        private const val TAG = "BoophisPlayer"
        private const val KEY_VOLUME = "volume"
        const val AUTO_NEXT_SECONDS = 10
        private const val OPEN_TIMEOUT_MS = 20_000L
        private const val REMOTE_OPEN_TIMEOUT_MS = 45_000L
        private const val SAVE_INTERVAL_MS = 10_000L
        private const val ARTWORK_MAX_PX = 512
        private const val ART_CACHE_FILES = 300

        /**
         * The session's artwork as JPEG bytes, at most [ARTWORK_MAX_PX] on the long side. Android
         * Auto's dashboard card and the lock screen run in other apps, which can't open a file://
         * path inside Boophis's private storage, so the session carries the picture itself.
         */
        internal fun artworkJpeg(path: String?, cache: File? = null): ByteArray? {
            if (path == null) return null
            val remote = path.startsWith("http://") || path.startsWith("https://")
            val cached = if (remote && cache != null) File(cache, sha1(path) + ".jpg") else null
            cached?.takeIf { it.isFile }?.let { f -> runCatching { return f.readBytes() } }
            return runCatching { scaledJpeg(path) }
                .onFailure { Log.w(TAG, "artwork ${if (remote) "(server)" else path}: ${it.message}") }
                .getOrNull()
                ?.also { bytes ->
                    if (cached != null) runCatching {
                        cache!!.mkdirs()
                        trimCache(cache)
                        cached.writeBytes(bytes)
                    }
                }
        }

        private fun sha1(s: String): String =
            java.security.MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        /** Keeps the newest [ART_CACHE_FILES] pictures (each ~30 KB). */
        private fun trimCache(dir: File) {
            val files = dir.listFiles() ?: return
            if (files.size < ART_CACHE_FILES) return
            files.sortedBy { it.lastModified() }.take(files.size - ART_CACHE_FILES + 1).forEach { it.delete() }
        }

        private fun scaledJpeg(path: String): ByteArray? {
            val remote = path.startsWith("http://") || path.startsWith("https://")
            val bytes = if (remote) fetch(path) ?: return null else null
            fun decode(o: BitmapFactory.Options): Bitmap? =
                if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) else BitmapFactory.decodeFile(path, o)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            decode(bounds)
            val longSide = maxOf(bounds.outWidth, bounds.outHeight)
            if (longSide <= 0) return null
            var sample = 1
            while (longSide / (sample * 2) >= ARTWORK_MAX_PX) sample *= 2
            val decoded = decode(BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val scale = ARTWORK_MAX_PX.toFloat() / maxOf(decoded.width, decoded.height)
            val bitmap = if (scale < 1f) {
                Bitmap.createScaledBitmap(decoded, (decoded.width * scale).roundToInt(), (decoded.height * scale).roundToInt(), true)
            } else {
                decoded
            }
            return ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                out.toByteArray()
            }
        }

        /** Small artwork download for the media session (Jellyfin images need no auth). */
        private fun fetch(url: String): ByteArray? {
            val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            return try {
                c.connectTimeout = 5_000
                c.readTimeout = 8_000
                if (c.responseCode !in 200..299) null else c.inputStream.use { it.readBytes() }
            } finally {
                c.disconnect()
            }
        }

        fun displayTitle(item: Playable): String = when (item) {
            is Episode -> "${item.code} · ${item.title}"
            else -> item.title
        }

        private fun subtitleMime(path: String): String? = when (path.substringBefore('?').substringAfterLast('.').lowercase()) {
            "srt" -> MimeTypes.APPLICATION_SUBRIP
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "vtt" -> MimeTypes.TEXT_VTT
            else -> null
        }
    }
}
