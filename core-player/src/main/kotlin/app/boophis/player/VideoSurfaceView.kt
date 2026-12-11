// SPDX-License-Identifier: GPL-3.0-or-later
// Boophis — local video player. Copyright (C) 2026 ribbiteer and contributors.
package app.boophis.player

import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.ui.SubtitleView

/**
 * Letterboxed video picture for a Media3 [Player]. Uses a [SurfaceView] by default and a
 * [TextureView] when [useTextureView] is true (fallback for virtual displays that misbehave).
 * Hosted by Compose via AndroidView in ui/ and car/.
 *
 * The phone and the car can each show a picture for the same player, but a player renders into
 * one surface at a time. [VideoOutputs] gives it to the picture whose surface became ready last
 * and hands it back to the other one when that surface goes away (screen closed, phone app sent to
 * the background), so the car never stays frozen on an old frame.
 */
class VideoSurfaceView(context: Context, val useTextureView: Boolean = false) : FrameLayout(context) {
    private val videoView: View = if (useTextureView) TextureView(context) else SurfaceView(context)
    private var aspect = 0f

    /** Subtitles (embedded + sidecar) drawn over the picture; a bare SurfaceView renders none. */
    private val subtitles = SubtitleView(context).apply {
        setUserDefaultStyle()
        setUserDefaultTextSize()
        setBottomPaddingFraction(0.08f)
    }

    private val listener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            updateAspect(videoSize)
        }

        override fun onCues(cueGroup: CueGroup) {
            subtitles.setCues(cueGroup.cues)
        }
    }

    /** The player this view follows (listener for aspect and subtitles). */
    internal var bound: Player? = null
        private set

    /** This view's drawable surface while it exists. */
    internal var surface: Surface? = null
        private set
    private var ownsSurface = false // created from a SurfaceTexture, so ours to release

    /** The player to show. Binding follows window attachment so a detached view never holds the surface. */
    var player: Player? = null
        set(value) {
            field = value
            if (isAttachedToWindow) bind(value)
        }

    private fun bind(p: Player?) {
        if (bound === p) return
        bound?.let { old ->
            old.removeListener(listener)
            subtitles.setCues(null)
        }
        bound = p
        p?.let {
            it.addListener(listener)
            updateAspect(it.videoSize)
            subtitles.setCues(it.currentCues.cues)
        }
        VideoOutputs.update(this)
    }

    private fun surfaceReady(s: Surface, owned: Boolean) {
        surface = s
        ownsSurface = owned
        VideoOutputs.ready(this)
    }

    private fun surfaceGone() {
        val s = surface ?: return
        surface = null
        VideoOutputs.gone(this) // the player lets go of it before it is destroyed
        if (ownsSurface) s.release()
    }

    init {
        setBackgroundColor(Color.BLACK)
        addView(videoView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(subtitles, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        when (val v = videoView) {
            is SurfaceView -> v.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) = surfaceReady(holder.surface, owned = false)
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                override fun surfaceDestroyed(holder: SurfaceHolder) = surfaceGone()
            })
            is TextureView -> v.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) = surfaceReady(Surface(st), owned = true)
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { surfaceGone(); return true }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
            }
        }
    }

    private fun updateAspect(size: VideoSize) {
        val a = if (size.width == 0 || size.height == 0) 0f else size.width * size.pixelWidthHeightRatio / size.height
        if (a != aspect) {
            aspect = a
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        var cw = w
        var ch = h
        if (aspect > 0f && w > 0 && h > 0) {
            if (w.toFloat() / h > aspect) cw = (h * aspect).toInt() else ch = (w / aspect).toInt()
        }
        videoView.measure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY))
        subtitles.measure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val cw = videoView.measuredWidth
        val ch = videoView.measuredHeight
        val l = (width - cw) / 2
        val t = (height - ch) / 2
        videoView.layout(l, t, l + cw, t + ch)
        subtitles.layout(l, t, l + cw, t + ch)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        bind(player)
    }

    override fun onDetachedFromWindow() {
        // Unbind so the player doesn't render into a dead surface; audio keeps playing.
        bind(null)
        super.onDetachedFromWindow()
    }
}

/**
 * Which [VideoSurfaceView] feeds each player: the most recently ready one that shows it. Main
 * thread only (surface callbacks and view attachment both run there).
 */
internal object VideoOutputs {
    /** Views with a live surface, oldest first. */
    private val ready = ArrayList<VideoSurfaceView>()
    /** The surface each player renders into now. */
    private val applied = HashMap<Player, Surface>()

    fun ready(v: VideoSurfaceView) {
        ready.remove(v)
        ready.add(v)
        apply()
    }

    fun gone(v: VideoSurfaceView) {
        ready.remove(v)
        apply()
    }

    /** [v]'s player changed (bound, unbound or swapped). */
    fun update(v: VideoSurfaceView) = apply()

    private fun apply() {
        val players = ready.mapNotNull { it.bound }.toMutableSet().apply { addAll(applied.keys) }
        for (p in players) {
            val want = ready.lastOrNull { it.bound === p && it.surface != null }?.surface
            if (want === applied[p]) continue
            if (want == null) {
                applied.remove(p)
                p.clearVideoSurface()
            } else {
                applied[p] = want
                p.setVideoSurface(want)
            }
        }
    }
}
