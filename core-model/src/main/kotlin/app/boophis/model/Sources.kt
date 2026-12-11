// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.model

import kotlinx.coroutines.flow.StateFlow

/** Where the library comes from. Exactly one source is active at a time. */
enum class SourceKind { LOCAL, JELLYFIN }

/** A signed-in Jellyfin account (the token itself never leaves core-library). */
data class JellyfinAccount(
    val serverUrl: String,
    val serverName: String,
    val userName: String,
)

/** Public info about a server, from `/System/Info/Public`, before signing in. */
data class JellyfinServerInfo(
    /** Normalized base URL (scheme + host + port + base path, no trailing slash). */
    val url: String,
    val name: String,
    val version: String,
)

/** Quick Connect: the user approves [code] in another Jellyfin app or the web UI. */
data class QuickConnectCode(val code: String, val secret: String)

/**
 * Picks the active library source and owns the Jellyfin sign-in. Implemented in core-library.
 * [MediaLibrary] / [WatchStateStore] handed to the UI and the player always delegate to the
 * active source.
 */
interface SourceManager {
    val active: StateFlow<SourceKind>

    /** Non-null while a Jellyfin account is signed in. */
    val jellyfin: StateFlow<JellyfinAccount?>

    /** Makes [kind] the active source (stops playback when it changes). No-op for JELLYFIN when signed out. */
    fun select(kind: SourceKind)

    /** Reaches the server at [address] (with or without scheme/port). Fails with a readable message. */
    suspend fun checkServer(address: String): Result<JellyfinServerInfo>

    suspend fun signIn(server: JellyfinServerInfo, userName: String, password: String): Result<JellyfinAccount>

    /** Starts Quick Connect; fails when the server has it turned off. */
    suspend fun startQuickConnect(server: JellyfinServerInfo): Result<QuickConnectCode>

    /**
     * Polls until the code is approved (then signs in) or [timeoutMs] passes. Cancel the coroutine
     * to give up early.
     */
    suspend fun awaitQuickConnect(server: JellyfinServerInfo, code: QuickConnectCode, timeoutMs: Long = 300_000): Result<JellyfinAccount>

    /** Forgets the token and cached library; switches back to LOCAL. */
    fun signOut()

    /** How much data Jellyfin streaming may use (saved; applies from the next video). */
    val streamQuality: StateFlow<StreamQuality>

    fun setStreamQuality(quality: StreamQuality)
}

/** Jellyfin streaming levels. Downloads always keep the original file. */
enum class StreamQuality(val title: String, val detail: String, val limit: StreamLimit?) {
    ORIGINAL("Original", "Full quality. Often 2–8 GB an hour.", null),
    DATA_SAVER("Data saver", "Up to 720p, about 1.3 GB an hour.", StreamLimit(maxBitrate = 3_000_000, maxWidth = 1280, maxHeight = 720)),
    MAX_SAVINGS("Max savings", "Up to 480p, about 0.7 GB an hour.", StreamLimit(maxBitrate = 1_500_000, maxWidth = 854, maxHeight = 480)),
}

/** A cap on what the server sends: total bit rate (video + audio) and picture size. */
data class StreamLimit(val maxBitrate: Int, val maxWidth: Int, val maxHeight: Int) {
    companion object {
        /** For the decoder fallback when no data limit is set: good 1080p. */
        val FALLBACK = StreamLimit(maxBitrate = 8_000_000, maxWidth = 1920, maxHeight = 1080)
    }
}
