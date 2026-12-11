// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.library.jellyfin

import android.app.DownloadManager
import app.boophis.model.DownloadState
import app.boophis.model.MediaRef
import app.boophis.model.TrackInfo
import app.boophis.model.TrackType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadIndexTest {
    private fun row(status: Int, reason: Int = 0, so: Long = 0, total: Long = -1) = DownloadIndex.Row(status, reason, so, total)

    @Test fun statusMapping() {
        assertEquals(DownloadState.Queued(), DownloadIndex.state(row(DownloadManager.STATUS_PENDING)))
        assertEquals(DownloadState.Queued(forWifi = true), DownloadIndex.state(row(DownloadManager.STATUS_PAUSED, DownloadManager.PAUSED_QUEUED_FOR_WIFI)))
        assertEquals(DownloadState.Queued(forWifi = true), DownloadIndex.state(row(DownloadManager.STATUS_PAUSED, DownloadManager.PAUSED_WAITING_FOR_NETWORK)))
        assertEquals(DownloadState.Running(0.25f), DownloadIndex.state(row(DownloadManager.STATUS_RUNNING, so = 25, total = 100)))
        assertEquals(DownloadState.Running(null), DownloadIndex.state(row(DownloadManager.STATUS_RUNNING, so = 25)))
        assertEquals(DownloadState.Running(0.5f), DownloadIndex.state(row(DownloadManager.STATUS_PAUSED, DownloadManager.PAUSED_WAITING_TO_RETRY, 50, 100)))
        assertEquals(DownloadState.Done(100), DownloadIndex.state(row(DownloadManager.STATUS_SUCCESSFUL, so = 100, total = 100)))
    }

    @Test fun failuresReadWell() {
        val forbidden = DownloadIndex.state(row(DownloadManager.STATUS_FAILED, 403)) as DownloadState.Failed
        assertTrue(forbidden.message.contains("isn't allowed to download"))
        assertTrue(DownloadIndex.failure(DownloadManager.ERROR_INSUFFICIENT_SPACE).contains("space"))
        assertTrue(DownloadIndex.failure(503).contains("503"))
    }

    @Test fun containerExtension() {
        assertEquals("mkv", DownloadIndex.extension("mkv"))
        assertEquals("mkv", DownloadIndex.extension("matroska,webm"))
        assertEquals("mp4", DownloadIndex.extension("mov,mp4,m4a,3gp,3g2,mj2"))
        assertEquals("avi", DownloadIndex.extension("avi"))
        assertEquals("mkv", DownloadIndex.extension(""))
        assertEquals("mkv", DownloadIndex.extension(null))
    }

    @Test fun indexRoundTrip() {
        val sub = TrackInfo(type = TrackType.SUBTITLE, language = "eng", label = "English SDH", codec = "srt", isForced = false, isHearingImpaired = true)
        val list = listOf(
            DownloadEntry("g1", MediaRef(MediaRef.Kind.MOVIE, 42), "g1.mkv", 7, listOf(DownloadEntry.Sub(sub, "g1.sub0.srt", 8)), done = true, addedAt = 1000),
            DownloadEntry("g2", MediaRef(MediaRef.Kind.EPISODE, -5), "g2.mp4", 9, emptyList(), done = false, addedAt = 2000),
        )
        assertEquals(list, DownloadIndex.decode(DownloadIndex.encode(list)))
    }

    @Test fun badEntriesAreSkipped() {
        val text = """{"version":1,"items":[{"guid":"x"},{"guid":"g","kind":"MOVIE","id":1,"file":"g.mkv","dm":3,"done":true,"added":5}]}"""
        val out = DownloadIndex.decode(text)
        assertEquals(1, out.size)
        assertEquals("g", out[0].guid)
    }
}
