// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.library.jellyfin

import app.boophis.model.StreamLimit
import app.boophis.model.Transcode
import org.json.JSONArray
import org.json.JSONObject

/**
 * Asking the server to convert a video the phone can't decode, the way Jellyfin's own apps do:
 * `POST /Items/{id}/PlaybackInfo` with a device profile that allows nothing but HLS with H.264 and
 * AAC, then play the `TranscodingUrl` it answers with. Checked against the server's OpenAPI
 * description (Jellyfin 12.4: PlaybackInfoDto, DeviceProfile, TranscodingProfile, PlaybackErrorCode).
 */
internal object JellyfinTranscode {
    /** Phones and Android Auto play stereo, so a stereo AAC track keeps the stream small. */
    private const val MAX_AUDIO_CHANNELS = 2

    /**
     * [limit] caps bit rate and picture size. [allowDirect] (data saver): the server may let the
     * original play as is when it already fits; otherwise (decoder fallback, direct play already
     * failed) it must convert, without copying the streams the phone couldn't decode.
     */
    fun requestBody(
        userId: String,
        mediaSourceId: String,
        limit: StreamLimit = StreamLimit.FALLBACK,
        allowDirect: Boolean = false,
    ): JSONObject =
        JSONObject()
            .put("UserId", userId)
            .put("MediaSourceId", mediaSourceId)
            .put("MaxStreamingBitrate", limit.maxBitrate)
            .put("MaxAudioChannels", MAX_AUDIO_CHANNELS)
            .put("EnableDirectPlay", allowDirect)
            .put("EnableDirectStream", false)
            .put("EnableTranscoding", true)
            .put("AllowVideoStreamCopy", false)
            .put("AllowAudioStreamCopy", false)
            .put("AutoOpenLiveStream", false)
            .put("DeviceProfile", deviceProfile(limit, allowDirect))

    private fun deviceProfile(limit: StreamLimit, allowDirect: Boolean): JSONObject = JSONObject()
        .put("Name", if (allowDirect) "Boophis (data saver)" else "Boophis (transcode fallback)")
        .put("MaxStreamingBitrate", limit.maxBitrate)
        .put("MaxStaticBitrate", limit.maxBitrate)
        .put(
            "DirectPlayProfiles",
            if (!allowDirect) JSONArray() else JSONArray().put(
                // What Boophis plays straight from the server today (Media3 + platform decoders + FFmpeg audio).
                JSONObject()
                    .put("Type", "Video")
                    .put("Container", "mkv,matroska,mp4,m4v,mov,webm,ts,mpegts")
                    .put("VideoCodec", "h264,hevc,vp8,vp9,av1,mpeg4")
                    .put("AudioCodec", "aac,mp3,ac3,eac3,opus,vorbis,flac,alac,dts,dca,truehd,mlp"),
            ),
        )
        .put(
            "TranscodingProfiles",
            JSONArray().put(
                JSONObject()
                    .put("Type", "Video")
                    .put("Container", "ts")
                    .put("Protocol", "hls")
                    .put("Context", "Streaming")
                    .put("VideoCodec", "h264")
                    .put("AudioCodec", "aac")
                    .put("MaxAudioChannels", MAX_AUDIO_CHANNELS.toString())
                    .put("BreakOnNonKeyFrames", true)
                    .put("MinSegments", 1),
            ),
        )
        .put(
            "CodecProfiles",
            JSONArray().put(
                // 8-bit H.264 is what every phone's hardware decoder handles (10-bit H.264 often isn't);
                // the size caps also set the converted picture's size.
                JSONObject()
                    .put("Type", "Video")
                    .put("Codec", "h264")
                    .put(
                        "Conditions",
                        JSONArray()
                            .put(cond("LessThanEqual", "VideoBitDepth", "8"))
                            .put(cond("LessThanEqual", "Width", limit.maxWidth.toString()))
                            .put(cond("LessThanEqual", "Height", limit.maxHeight.toString())),
                    ),
            ),
        )
        // Boophis loads the server's external subtitles itself; embedded ones aren't burned in.
        .put("SubtitleProfiles", JSONArray())

    private fun cond(condition: String, property: String, value: String) = JSONObject()
        .put("Condition", condition).put("Property", property).put("Value", value).put("IsRequired", false)

    /** Turns the PlaybackInfo answer into something the player can use. */
    fun parse(response: JSONObject, baseUrl: String, headers: Map<String, String>, mediaSourceId: String, saving: Boolean = false): Transcode {
        when (response.optString("ErrorCode")) {
            "NotAllowed" -> return Transcode.Refused(notAllowed(saving))
            "NoCompatibleStream" -> return Transcode.Refused(noStream(saving))
            "RateLimitExceeded" -> return Transcode.Refused("The server is busy converting other videos. Try again later.")
        }
        val sources = response.optJSONArray("MediaSources") ?: JSONArray()
        val source = (0 until sources.length()).map { sources.getJSONObject(it) }
            .firstOrNull { it.optString("Id") == mediaSourceId } ?: sources.optJSONObject(0)
        val path = source?.optString("TranscodingUrl")?.takeIf { it.isNotEmpty() }
            // The original may play as is only in data-saver mode; for a decoder fallback it already failed.
            ?: return if (saving && source?.optBoolean("SupportsDirectPlay", false) == true) Transcode.Direct else Transcode.Refused(noStream(saving))
        val session = response.optString("PlaySessionId").takeIf { it.isNotEmpty() }
            ?: Regex("[?&]PlaySessionId=([^&]+)", RegexOption.IGNORE_CASE).find(path)?.groupValues?.get(1).orEmpty()
        val url = if (path.startsWith("http://") || path.startsWith("https://")) path else baseUrl + (if (path.startsWith("/")) path else "/$path")
        return Transcode.Stream(url, headers, session)
    }

    /** `POST /Sessions/Playing/Stopped` body. PositionTicks is always sent: without it the server marks the item played. */
    fun stoppedBody(itemId: String, mediaSourceId: String, playSessionId: String, positionMs: Long): JSONObject =
        JSONObject()
            .put("ItemId", itemId)
            .put("MediaSourceId", mediaSourceId)
            .put("PlaySessionId", playSessionId)
            .put("PositionTicks", positionMs.coerceAtLeast(0) * 10_000)

    private const val SAVER_HINT = " Download it on Wi-Fi, or set Streaming data to Original."

    /** The account may not have the server convert video. [saving]: asked for data saver, not a decoder fallback. */
    fun notAllowed(saving: Boolean = false) =
        if (saving) "Data saver needs the server to convert this video, and this Jellyfin account isn't allowed to.$SAVER_HINT"
        else "This phone can't decode this video, and this Jellyfin account isn't allowed to have the server convert it."

    fun noStream(saving: Boolean = false) =
        if (saving) "The server couldn't make a data-saving version of this video.$SAVER_HINT"
        else "This phone can't decode this video, and the server couldn't convert it."

    fun unreachable(detail: String?, saving: Boolean = false) =
        if (saving) "Couldn't ask the server for a data-saving stream (${detail ?: "no connection"})."
        else "This phone can't decode this video, and the server couldn't be asked to convert it (${detail ?: "no connection"})."

    val NOT_ALLOWED = notAllowed()
    val NO_STREAM = noStream()
}
