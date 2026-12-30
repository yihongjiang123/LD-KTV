package com.ld.ktv.ui

import android.content.Context
import android.graphics.Canvas
import android.text.TextUtils
import android.util.AttributeSet
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.TextView

/**
 * 轻量跑马灯（2.2.29 重写）：
 *  - 完全不使用 scrollX（scrollX 在硬件加速显示列表下走局部脏矩形重绘，叠加 TextureView 每帧触发重绘会出现闪屏/残影）；
 *  - 由 Choreographer 垂直同步逐帧推进文本绘制坐标 posX 并整行 invalidate；
 *  - 文本未变化时 setText 不重置位置；ellipsize 置空避免系统原生 Marquee 并发修改滚动状态。
 */
class MarqueeTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextView(context, attrs) {

    private var textWidth = 0f
    private var attached = false
    private var posX = 0f
    private var lastTickUptimeMs = 0L
    private val handler = Handler(Looper.getMainLooper())

    init {
        isHorizontalScrollBarEnabled = false
        isVerticalScrollBarEnabled = false
        ellipsize = null
        scrollX = 0
    }

    override fun setText(text: CharSequence?, type: BufferType?) {
        if (TextUtils.equals(text, this.text)) return
        super.setText(text, type)
        post { restartScroll() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) restartScroll()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        scrollX = 0
        restartScroll()
    }

    override fun onDetachedFromWindow() {
        attached = false
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == View.VISIBLE) startLoop() else stopLoop()
    }

    override fun onDraw(canvas: Canvas) {
        val s = text?.toString().orEmpty()
        if (s.isEmpty()) return
        paint.color = currentTextColor
        val baseline = (height + paddingTop - paddingBottom).toFloat() / 2f - (paint.ascent() + paint.descent()) / 2f
        canvas.save()
        canvas.clipRect(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawText(s, posX + paddingLeft, baseline, paint)
        canvas.restore()
    }

    private val frameRunnable = object : Runnable {
        override fun run() {
            if (!attached || visibility != View.VISIBLE) return
            val now = SystemClock.uptimeMillis()
            val dtMs = if (lastTickUptimeMs > 0L) (now - lastTickUptimeMs).toFloat().coerceIn(0f, 100f) else 16f
            lastTickUptimeMs = now
            advanceBy(dtMs)
            handler.postDelayed(this, 16L)
        }
    }

    private fun stopLoop() {
        handler.removeCallbacks(frameRunnable)
        lastTickUptimeMs = 0L
    }

    private fun startLoop() {
        if (!attached || visibility != View.VISIBLE) return
        handler.removeCallbacks(frameRunnable)
        lastTickUptimeMs = 0L
        handler.postDelayed(frameRunnable, 16L)
    }

    private fun advanceBy(dtMs: Float) {
        if (width <= 0) return
        val density = resources.displayMetrics.density
        val speedPx = 68f * density / 1000f
        posX -= speedPx * dtMs
        val rightPad = compoundPaddingRight.coerceAtLeast(0)
        if (posX + textWidth < -rightPad) {
            posX = width.toFloat()
        }
        scrollX = 0
        invalidate()
    }

    private fun restartScroll() {
        textWidth = paint.measureText(text?.toString().orEmpty())
        posX = width.coerceAtLeast(1).toFloat()
        lastTickUptimeMs = 0L
        scrollX = 0
        invalidate()
        startLoop()
    }

    internal fun currentPosXForTest(): Float = posX
    internal fun advanceForTest(dtMs: Float) = advanceBy(dtMs)
}
