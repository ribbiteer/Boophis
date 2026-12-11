// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.library.jellyfin

import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import org.json.JSONArray
import org.json.JSONObject

/** A failed call, with a message fit for the UI. [code] is the HTTP status, or null for network errors. */
class JellyfinException(message: String, val code: Int? = null, cause: Throwable? = null) : IOException(message, cause)

/**
 * The handful of Jellyfin REST calls Boophis needs. Blocking; call from Dispatchers.IO.
 * [baseUrl] has no trailing slash. [token] is null before sign-in.
 */
internal class JellyfinApi(
    val baseUrl: String,
    private val client: ClientInfo,
    @Volatile var token: String? = null,
) {
    data class ClientInfo(val deviceName: String, val deviceId: String, val version: String)

    data class AuthResult(val token: String, val userId: String, val userName: String)

    /** The `Authorization` header Jellyfin expects (10.10+; older servers read it as X-Emby-Authorization too). */
    fun authHeader(): String = buildString {
        append("MediaBrowser Client=\"Boophis\", Device=\"").append(q(client.deviceName))
        append("\", DeviceId=\"").append(q(client.deviceId))
        append("\", Version=\"").append(q(client.version)).append('"')
        token?.let { append(", Token=\"").append(it).append('"') }
    }

    /** Headers for media requests (streams, subtitles) made outside this class. */
    fun mediaHeaders(): Map<String, String> = mapOf("Authorization" to authHeader(), "X-Emby-Authorization" to authHeader())

    // ---- calls ----

    fun publicInfo(timeoutMs: Int = 6_000): JSONObject = JSONObject(call("GET", "/System/Info/Public", timeoutMs = timeoutMs))

    fun authenticateByName(user: String, password: String): AuthResult =
        auth(call("POST", "/Users/AuthenticateByName", JSONObject().put("Username", user).put("Pw", password)))  // Jellyfin API route. identity-scan: allow

    fun quickConnectEnabled(): Boolean = call("GET", "/QuickConnect/Enabled").trim().equals("true", ignoreCase = true)

    /** Returns (secret, code). */
    fun quickConnectInitiate(): Pair<String, String> {
        val o = JSONObject(call("POST", "/QuickConnect/Initiate"))
        return o.getString("Secret") to o.getString("Code")
    }

    fun quickConnectApproved(secret: String): Boolean =
        JSONObject(call("GET", "/QuickConnect/Connect?secret=${enc(secret)}")).optBoolean("Authenticated", false)

    fun authenticateWithQuickConnect(secret: String): AuthResult =
        auth(call("POST", "/Users/AuthenticateWithQuickConnect", JSONObject().put("Secret", secret)))  // Jellyfin API route. identity-scan: allow

    /**
     * Every item of [types] (e.g. "Movie", "Series", "Season", "Episode"), paged, each passed
     * through [map] as soon as its page arrives (null = skip). Uses the 10.9+
     * `/Items?userId=` route and falls back to the legacy `/Users/{id}/Items` on 404.
     */
    fun <T : Any> items(userId: String, types: String, fields: String, map: (JSONObject) -> T?): List<T> {
        val out = ArrayList<T>()
        var start = 0
        var legacy = false
        while (true) {
            val q = "IncludeItemTypes=$types&Recursive=true&Fields=${enc(fields)}&EnableUserData=true" +
                "&EnableImageTypes=Primary,Backdrop,Thumb&ImageTypeLimit=1&SortBy=SortName&StartIndex=$start&Limit=$PAGE"
            val body = try {
                if (legacy) call("GET", "/Users/$userId/Items?$q") else call("GET", "/Items?userId=$userId&$q")
            } catch (e: JellyfinException) {
                if (e.code == 404 && !legacy) { legacy = true; continue } else throw e
            }
            val o = JSONObject(body)
            val arr = o.optJSONArray("Items") ?: JSONArray()
            // Convert while the page is in hand; only the compact result outlives it.
            for (i in 0 until arr.length()) map(arr.getJSONObject(i))?.let(out::add)
            val total = o.optInt("TotalRecordCount", start + arr.length())
            start += arr.length()
            if (arr.length() == 0 || start >= total) break
        }
        return out
    }

    /** The user's libraries ("views"), in the server's order. 10.9+ route, legacy fallback on 404. */
    fun views(userId: String): List<JSONObject> {
        val body = try {
            call("GET", "/UserViews?userId=$userId")
        } catch (e: JellyfinException) {
            if (e.code != 404) throw e
            call("GET", "/Users/$userId/Views") // Jellyfin API route. identity-scan: allow
        }
        val arr = JSONObject(body).optJSONArray("Items") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    /** Ids of the movies and series inside one library (no metadata: a small response). */
    fun memberIds(userId: String, parentId: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        while (true) {
            val q = "userId=$userId&ParentId=$parentId&Recursive=true&IncludeItemTypes=Movie,Series" +
                "&EnableUserData=false&EnableImages=false&Fields=&StartIndex=$start&Limit=2000"
            val o = JSONObject(call("GET", "/Items?$q"))
            val arr = o.optJSONArray("Items") ?: JSONArray()
            for (i in 0 until arr.length()) out.add(arr.getJSONObject(i).getString("Id"))
            start += arr.length()
            if (arr.length() == 0 || start >= o.optInt("TotalRecordCount", start)) break
        }
        return out
    }

    /** One item with its media sources (for external subtitles). */
    fun item(userId: String, itemId: String): JSONObject = try {
        JSONObject(call("GET", "/Items/$itemId?userId=$userId&Fields=MediaSources,MediaStreams"))
    } catch (e: JellyfinException) {
        if (e.code != 404) throw e
        JSONObject(call("GET", "/Users/$userId/Items/$itemId"))
    }

    fun saveUserData(userId: String, itemId: String, positionTicks: Long, played: Boolean, lastPlayedIso: String?) {
        val body = JSONObject().put("PlaybackPositionTicks", positionTicks).put("Played", played)
        if (lastPlayedIso != null) body.put("LastPlayedDate", lastPlayedIso)
        try {
            call("POST", "/UserItems/$itemId/UserData?userId=$userId", body)
        } catch (e: JellyfinException) {
            if (e.code != 404 && e.code != 405) throw e
            call("POST", "/Users/$userId/Items/$itemId/UserData", body)
        }
    }

    fun setPlayed(userId: String, itemId: String, played: Boolean) {
        val method = if (played) "POST" else "DELETE"
        try {
            call(method, "/UserPlayedItems/$itemId?userId=$userId")
        } catch (e: JellyfinException) {
            if (e.code != 404 && e.code != 405) throw e
            call(method, "/Users/$userId/PlayedItems/$itemId")
        }
    }

    /** `POST /Items/{id}/PlaybackInfo` (see [JellyfinTranscode]). */
    fun playbackInfo(itemId: String, body: JSONObject): JSONObject =
        JSONObject(call("POST", "/Items/$itemId/PlaybackInfo", body))

    /** Ends a server-side conversion (and records the position, like any client's stop report). */
    fun playbackStopped(body: JSONObject) {
        call("POST", "/Sessions/Playing/Stopped", body)
    }

    fun logout() {
        runCatching { call("POST", "/Sessions/Logout") }
    }

    // ---- URLs ----

    fun streamUrl(itemId: String): String = "$baseUrl/Videos/$itemId/stream?static=true"

    /** The original file, as uploaded (needs the account's "allow downloads" permission). */
    fun downloadUrl(itemId: String): String = "$baseUrl/Items/$itemId/Download"

    fun imageUrl(itemId: String, type: String, tag: String?, maxWidth: Int): String? {
        if (tag.isNullOrEmpty()) return null
        val index = if (type == "Backdrop") "/0" else ""
        return "$baseUrl/Items/$itemId/Images/$type$index?tag=${enc(tag)}&maxWidth=$maxWidth&quality=90"
    }

    fun subtitleUrl(itemId: String, mediaSourceId: String, index: Int, ext: String): String =
        "$baseUrl/Videos/$itemId/$mediaSourceId/Subtitles/$index/0/Stream.$ext"

    // ---- plumbing ----

    private fun auth(body: String): AuthResult {
        val o = JSONObject(body)
        val user = o.getJSONObject("User")
        return AuthResult(o.getString("AccessToken"), user.getString("Id"), user.optString("Name"))
    }

    internal fun call(method: String, path: String, json: JSONObject? = null, timeoutMs: Int = 15_000): String {
        val conn = try {
            URL(baseUrl + path).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            throw JellyfinException("That doesn't look like a server address.", cause = e)
        }
        try {
            conn.requestMethod = method
            conn.connectTimeout = timeoutMs
            conn.readTimeout = maxOf(timeoutMs, 30_000)
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Authorization", authHeader())
            conn.setRequestProperty("X-Emby-Authorization", authHeader())
            if (json != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(json.toString().toByteArray()) }
            } else if (method == "POST") {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(0)
            }
            val code = conn.responseCode
            if (method != "GET") android.util.Log.i("JellyfinApi", "$method ${path.substringBefore('?').replace(Regex("[0-9a-f]{32}"), "<id>")} -> $code")
            if (code !in 200..299) {
                throw JellyfinException(httpMessage(code), code)
            }
            return conn.inputStream.use { it.readBytes().decodeToString() }
        } catch (e: JellyfinException) {
            throw e
        } catch (e: UnknownHostException) {
            throw JellyfinException("Can't find that server. Check the address and your connection.", cause = e)
        } catch (e: SocketTimeoutException) {
            throw JellyfinException("The server didn't answer in time.", cause = e)
        } catch (e: SSLException) {
            throw JellyfinException("Secure connection failed (${e.message ?: "TLS error"}).", cause = e)
        } catch (e: IOException) {
            throw JellyfinException("Can't reach the server (${e.message ?: e::class.java.simpleName}).", cause = e)
        } finally {
            conn.disconnect()
        }
    }

    private fun httpMessage(code: Int) = when (code) {
        401 -> "Wrong user name or password, or the session expired."
        403 -> "The server refused access."
        404 -> "Not found on this server."
        in 500..599 -> "The server had an error ($code)."
        else -> "The server answered $code."
    }

    companion object {
        /** Small pages keep the peak low on 2 GB phones (one page body + its parsed JSON at a time). */
        private const val PAGE = 200

        private fun q(s: String) = s.replace("\"", "'").replace(",", " ")

        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        /**
         * Base URLs to try for what the user typed: as typed when it has a scheme; otherwise https,
         * then http, then http on Jellyfin's default port 8096 when no port was given.
         */
        fun candidates(address: String): List<String> {
            val a = address.trim().trimEnd('/')
            if (a.isEmpty()) return emptyList()
            if (a.startsWith("http://", true) || a.startsWith("https://", true)) return listOf(a)
            val hostPart = a.substringBefore('/')
            val hasPort = hostPart.contains(':') && !hostPart.startsWith('[')
            val out = mutableListOf("https://$a", "http://$a")
            if (!hasPort) {
                val rest = a.substring(hostPart.length)
                out += "http://$hostPart:8096$rest"
            }
            return out
        }
    }
}
