// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.player

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.util.Calendar
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Counts what the player streams from the server this calendar month (any network: Android can't
 * tell every hotspot from home Wi-Fi), so the user can keep an eye on a data plan. Local files
 * and downloads don't count.
 */
@OptIn(UnstableApi::class)
object DataMeter : TransferListener {
    private var prefs: SharedPreferences? = null
    private val _thisMonth = MutableStateFlow(0L)
    /** Bytes streamed this month, updated about every megabyte. */
    val thisMonth: StateFlow<Long> = _thisMonth.asStateFlow()

    private var month = -1
    private var bytes = 0L
    private var unsaved = 0L
    private var unpublished = 0L

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences("boophis_data_meter", Context.MODE_PRIVATE)
        synchronized(this) {
            prefs = p
            month = p.getInt(KEY_MONTH, -1)
            bytes = p.getLong(KEY_BYTES, 0)
            rollover()
            _thisMonth.value = bytes
        }
    }

    fun add(n: Long) {
        if (n <= 0) return
        synchronized(this) {
            rollover()
            bytes += n
            unsaved += n
            unpublished += n
            if (unpublished >= PUBLISH_EVERY) { _thisMonth.value = bytes; unpublished = 0 }
            if (unsaved >= SAVE_EVERY) save()
        }
    }

    /** Persist now (playback paused or stopped). */
    fun flush() = synchronized(this) {
        _thisMonth.value = bytes
        unpublished = 0
        if (unsaved > 0) save()
    }

    private fun rollover() {
        val now = Calendar.getInstance().let { it.get(Calendar.YEAR) * 12 + it.get(Calendar.MONTH) }
        if (now != month) {
            month = now
            bytes = 0
            unsaved = 1 // write the new month
            _thisMonth.value = 0
        }
    }

    private fun save() {
        prefs?.edit()?.putInt(KEY_MONTH, month)?.putLong(KEY_BYTES, bytes)?.apply()
        unsaved = 0
    }

    // ---- TransferListener (on PlayerEngine.http) ----

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
        if (isNetwork) add(bytesTransferred.toLong())
    }
    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    private const val KEY_MONTH = "month"
    private const val KEY_BYTES = "bytes"
    private const val PUBLISH_EVERY = 1L shl 20 // 1 MB
    private const val SAVE_EVERY = 16L shl 20 // 16 MB
}
