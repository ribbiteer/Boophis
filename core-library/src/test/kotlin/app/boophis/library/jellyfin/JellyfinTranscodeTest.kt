// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.library.jellyfin

import app.boophis.model.StreamQuality
import app.boophis.model.Transcode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JellyfinTranscodeTest {
    private val base = "https://jf.example.test"
    private val headers = mapOf("Authorization" to "MediaBrowser Token=\"t\"")

    @Test fun requestAsksForFullHlsConversionOnly() {
        val b = JellyfinTranscode.requestBody("user1", "item1")
        assertEquals("user1", b.getString("UserId"))
        assertEquals("item1", b.getString("MediaSourceId"))
        assertEquals(8_000_000, b.getInt("MaxStreamingBitrate"))
        assertEquals(2, b.getInt("MaxAudioChannels"))
        assertFalse(b.getBoolean("EnableDirectPlay"))
        assertFalse(b.getBoolean("EnableDirectStream"))
        assertTrue(b.getBoolean("EnableTranscoding"))
        assertFalse(b.getBoolean("AllowVideoStreamCopy"))
        assertFalse(b.getBoolean("AllowAudioStreamCopy"))
        val profile = b.getJSONObject("DeviceProfile")
        assertEquals(0, profile.getJSONArray("DirectPlayProfiles").length())
        val tp = profile.getJSONArray("TranscodingProfiles").getJSONObject(0)
        assertEquals("hls", tp.getString("Protocol"))
        assertEquals("h264", tp.getString("VideoCodec"))
        assertEquals("aac", tp.getString("AudioCodec"))
        assertEquals("Video", tp.getString("Type"))
        assertEquals("Streaming", tp.getString("Context"))
        val conds = profile.getJSONArray("CodecProfiles").getJSONObject(0).getJSONArray("Conditions")
        val byProp = (0 until conds.length()).associate { conds.getJSONObject(it).let { c -> c.getString("Property") to c.getString("Value") } }
        assertEquals("8", byProp["VideoBitDepth"])
        assertEquals("1080", byProp["Height"])
    }

    @Test fun relativeTranscodingUrlIsResolved() {
        val r = JSONObject()
            .put("PlaySessionId", "ps1")
            .put("MediaSources", JSONArray().put(JSONObject().put("Id", "item1").put("TranscodingUrl", "/videos/item1/master.m3u8?MediaSourceId=item1&PlaySessionId=ps1")))
        val t = JellyfinTranscode.parse(r, base, headers, "item1") as Transcode.Stream
        assertEquals("$base/videos/item1/master.m3u8?MediaSourceId=item1&PlaySessionId=ps1", t.url)
        assertEquals("ps1", t.playSessionId)
        assertEquals(headers, t.httpHeaders)
        assertFalse("token-bearing URL must not be printed", t.toString().contains("m3u8"))
    }

    @Test fun sessionIdFallsBackToTheUrl() {
        val r = JSONObject().put("MediaSources", JSONArray().put(JSONObject().put("Id", "item1").put("TranscodingUrl", "videos/item1/master.m3u8?playSessionId=abc&x=1")))
        val t = JellyfinTranscode.parse(r, base, headers, "item1") as Transcode.Stream
        assertEquals("$base/videos/item1/master.m3u8?playSessionId=abc&x=1", t.url)
        assertEquals("abc", t.playSessionId)
    }

    @Test fun picksTheMatchingMediaSource() {
        val r = JSONObject().put("PlaySessionId", "p").put(
            "MediaSources",
            JSONArray()
                .put(JSONObject().put("Id", "other").put("TranscodingUrl", "/a.m3u8"))
                .put(JSONObject().put("Id", "item1").put("TranscodingUrl", "/b.m3u8")),
        )
        assertEquals("$base/b.m3u8", (JellyfinTranscode.parse(r, base, headers, "item1") as Transcode.Stream).url)
    }

    @Test fun refusalsBecomeMessages() {
        assertEquals(
            Transcode.Refused(JellyfinTranscode.NOT_ALLOWED),
            JellyfinTranscode.parse(JSONObject().put("ErrorCode", "NotAllowed"), base, headers, "i"),
        )
        assertEquals(
            Transcode.Refused(JellyfinTranscode.NO_STREAM),
            JellyfinTranscode.parse(JSONObject().put("ErrorCode", "NoCompatibleStream"), base, headers, "i"),
        )
        // A source without a TranscodingUrl (server chose not to convert).
        val noUrl = JSONObject().put("MediaSources", JSONArray().put(JSONObject().put("Id", "i").put("SupportsDirectPlay", true)))
        assertEquals(Transcode.Refused(JellyfinTranscode.NO_STREAM), JellyfinTranscode.parse(noUrl, base, headers, "i"))
    }

    @Test fun stopReportAlwaysCarriesThePosition() {
        val b = JellyfinTranscode.stoppedBody("item1", "item1", "ps1", 61_000)
        assertEquals(610_000_000L, b.getLong("PositionTicks"))
        assertEquals("ps1", b.getString("PlaySessionId"))
        assertEquals(0L, JellyfinTranscode.stoppedBody("i", "i", "p", -5).getLong("PositionTicks"))
    }

    @Test fun dataSaverAllowsDirectPlayWithinTheLimit() {
        val limit = StreamQuality.DATA_SAVER.limit!!
        val b = JellyfinTranscode.requestBody("u", "i", limit, allowDirect = true)
        assertTrue(b.getBoolean("EnableDirectPlay"))
        assertEquals(3_000_000, b.getInt("MaxStreamingBitrate"))
        val profile = b.getJSONObject("DeviceProfile")
        assertEquals(3_000_000, profile.getInt("MaxStreamingBitrate"))
        val dp = profile.getJSONArray("DirectPlayProfiles").getJSONObject(0)
        assertTrue(dp.getString("VideoCodec").split(',').containsAll(listOf("h264", "hevc")))
        assertTrue(dp.getString("AudioCodec").split(',').containsAll(listOf("aac", "ac3", "eac3", "dts", "truehd")))
        val conds = profile.getJSONArray("CodecProfiles").getJSONObject(0).getJSONArray("Conditions")
        val byProp = (0 until conds.length()).associate { conds.getJSONObject(it).let { c -> c.getString("Property") to c.getString("Value") } }
        assertEquals("1280", byProp["Width"])
        assertEquals("720", byProp["Height"])
    }

    @Test fun maxSavingsIsSmaller() {
        val ds = StreamQuality.DATA_SAVER.limit!!
        val ms = StreamQuality.MAX_SAVINGS.limit!!
        assertTrue(ms.maxBitrate < ds.maxBitrate && ms.maxHeight < ds.maxHeight)
        assertEquals(null, StreamQuality.ORIGINAL.limit)
    }

    @Test fun originalThatFitsPlaysDirect() {
        val r = JSONObject().put("PlaySessionId", "p")
            .put("MediaSources", JSONArray().put(JSONObject().put("Id", "i").put("SupportsDirectPlay", true)))
        assertEquals(Transcode.Direct, JellyfinTranscode.parse(r, base, headers, "i", saving = true))
    }

    @Test fun dataSaverRefusalsSayHowToGetOut() {
        val r = JellyfinTranscode.parse(JSONObject().put("ErrorCode", "NotAllowed"), base, headers, "i", saving = true) as Transcode.Refused
        assertTrue(r.message.contains("Data saver"))
        assertTrue(r.message.contains("Original"))
    }
}
