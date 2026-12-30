package com.ld.ktv.ui

import android.graphics.Outline
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import com.ld.ktv.play.MiniPlayerEngine
import com.ld.ktv.player.LyricsView
import com.ld.ktv.player.SingerGender
import com.ld.ktv.source.Lyric

/**
 * 首页 cardNowPlaying 与子页面 shellMvWindow 的小播放窗绑定器：
 * - 所有新增视图都放在严格 MATCH_PARENT 的内层圆角裁剪框 contentFrame 内（不超出卡片边框、不覆盖边框描边与圆角）；
 * - 歌词使用与播放页完全同一个 LyricsView（当前句左槽渐变跟唱 + 下一句右槽），不改成 TextView、不改变显示方式；
 * - 通过 LyricsView compactCardMode 在卡片自身坐标按卡片尺寸绘制字号并配暗衬底（scaleX=1 不放大子 View 布局），杜绝越界溢出；
 * - 原跑马灯在 contentFrame 外并置顶显示。
 */
class MiniPlayerBinder(
    private val container: FrameLayout,
    private val marquee: View?
) {
    private val handler = Handler(Looper.getMainLooper())
    private val contentFrame = FrameLayout(container.context).apply {
        visibility = View.VISIBLE
        clipChildren = true
        clipToPadding = true
        clipToOutline = true
        isClickable = false
        isFocusable = false
        val radius = 18f * resources.displayMetrics.density
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
    }
    private val textureView = TextureView(container.context).apply {
        visibility = View.GONE
        isClickable = false
        isFocusable = false
    }
    private val lyricView = LyricsView(container.context).apply {
        visibility = View.GONE
        isClickable = false
        isFocusable = false
        globalOffsetMs = 0L
        compactCardMode = true
    }
    private var bound = false
    private var attachedVideo = false
    private var viewsAdded = false
    private var lastLyricRef: List<com.ld.ktv.source.LyricLine>? = null
    private var lastLyricHash = 0
    private var lastScaleH = -1

    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        applyLyricScale()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!bound) return
            renderOnce()
            handler.postDelayed(this, 80L)
        }
    }

    fun bind() {
        if (bound) return
        bound = true
        ensureViewsAdded()
        container.addOnLayoutChangeListener(layoutListener)
        renderOnce()
        handler.postDelayed(tick, 80L)
    }

    fun unbind() {
        if (!bound) return
        bound = false
        handler.removeCallbacks(tick)
        container.removeOnLayoutChangeListener(layoutListener)
        if (attachedVideo) {
            MiniPlayerEngine.detachVideo(textureView)
            attachedVideo = false
        }
        textureView.visibility = View.GONE
        lyricView.visibility = View.GONE
        lastLyricRef = null
        marquee?.bringToFront()
    }

    internal fun lyricViewForTest(): LyricsView = lyricView
    internal fun contentFrameForTest(): FrameLayout = contentFrame

    private fun ensureViewsAdded() {
        if (viewsAdded) return
        viewsAdded = true
        container.clipChildren = true
        container.clipToPadding = true
        val d = container.resources.displayMetrics.density
        val inset = (2f * d).toInt().coerceAtLeast(1)
        val outerLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ).apply {
            leftMargin = inset
            rightMargin = inset
            topMargin = inset
            bottomMargin = inset
        }
        container.addView(contentFrame, 0, outerLp)
        contentFrame.addView(
            textureView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        contentFrame.addView(
            lyricView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        applyLyricScale(force = true)
        marquee?.bringToFront()
    }

    private fun applyLyricScale(force: Boolean = false) {
        lyricView.scaleX = 1f
        lyricView.scaleY = 1f
    }

    private fun renderOnce() {
        val active = MiniPlayerEngine.isActive
        if (active && MiniPlayerEngine.hasVideo()) {
            if (!attachedVideo) attachedVideo = MiniPlayerEngine.attachVideo(textureView)
            textureView.visibility = if (attachedVideo) View.VISIBLE else View.GONE
        } else {
            if (attachedVideo) {
                MiniPlayerEngine.detachVideo(textureView)
                attachedVideo = false
            }
            textureView.visibility = View.GONE
        }

        if (!active) {
            if (lyricView.visibility != View.GONE) lyricView.visibility = View.GONE
            return
        }
        applyLyricScale()
        lyricView.guideBubblePlaying = MiniPlayerEngine.isPlaying()
        if (lyricView.visibility != View.VISIBLE) lyricView.visibility = View.VISIBLE

        val lines = MiniPlayerEngine.lyricSnapshot()
        val song = com.ld.ktv.play.PlaybackHub.state.song
        if (lines.isNotEmpty()) {
            val hash = lines.hashCode()
            if (lines !== lastLyricRef || hash != lastLyricHash) {
                lastLyricRef = lines
                lastLyricHash = hash
                val gender = SingerGender.modeFor(song?.singer.orEmpty(), song?.name.orEmpty(), lines)
                lyricView.setGenderMode(gender)
                lyricView.globalOffsetMs = 0L
                lyricView.setLyric(Lyric(lines), "")
            }
            lyricView.updatePosition(MiniPlayerEngine.positionMs())
        } else {
            if (lastLyricRef != null || lastLyricHash != -1) {
                lastLyricRef = null
                lastLyricHash = -1
                lyricView.setLyric(Lyric.EMPTY, "正在加载歌词…")
            }
            lyricView.updatePosition(MiniPlayerEngine.positionMs())
        }
    }

    companion object {
        private val attachedMap = java.util.WeakHashMap<FrameLayout, MiniPlayerBinder>()

        @JvmStatic
        @Synchronized
        fun attach(container: FrameLayout, marquee: View?): MiniPlayerBinder {
            attachedMap[container]?.let { return it }
            val b = MiniPlayerBinder(container, marquee)
            attachedMap[container] = b
            return b
        }
    }
}
