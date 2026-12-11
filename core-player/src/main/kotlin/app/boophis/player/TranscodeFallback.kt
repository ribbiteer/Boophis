// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.player

import androidx.media3.common.PlaybackException

/**
 * When a server stream fails because this phone can't decode it (e.g. HEVC Main 10 on a phone
 * whose hardware decoder stops at 8-bit), Boophis asks the server for an H.264/AAC conversion
 * once per item (also for a downloaded copy, while the server is reachable). Local files have no
 * server, so they keep the error.
 */
internal object TranscodeFallback {
    val DECODER_ERRORS = setOf(
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
    )

    /** [hasServer]: the item comes from a server (streamed, or a downloaded copy of a server item). */
    fun shouldRetry(errorCode: Int, hasServer: Boolean, transcoding: Boolean, alreadyTried: Boolean): Boolean =
        hasServer && !transcoding && !alreadyTried && errorCode in DECODER_ERRORS
}
