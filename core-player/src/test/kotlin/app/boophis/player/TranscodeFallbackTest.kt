// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscodeFallbackTest {
    private val decoderErrors = listOf(
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
    )

    @Test fun decoderErrorOnRemoteRetriesOnce() {
        for (code in decoderErrors) {
            assertTrue(TranscodeFallback.shouldRetry(code, hasServer = true, transcoding = false, alreadyTried = false))
            assertFalse(TranscodeFallback.shouldRetry(code, hasServer = true, transcoding = false, alreadyTried = true))
        }
    }

    @Test fun localFilesKeepTheError() {
        for (code in decoderErrors) assertFalse(TranscodeFallback.shouldRetry(code, hasServer = false, transcoding = false, alreadyTried = false))
    }

    @Test fun noRetryWhileAlreadyConverting() {
        for (code in decoderErrors) assertFalse(TranscodeFallback.shouldRetry(code, hasServer = true, transcoding = true, alreadyTried = false))
    }

    @Test fun networkAndHttpErrorsDontTranscode() {
        for (code in listOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_UNSPECIFIED,
        )) assertFalse(TranscodeFallback.shouldRetry(code, hasServer = true, transcoding = false, alreadyTried = false))
    }
}
