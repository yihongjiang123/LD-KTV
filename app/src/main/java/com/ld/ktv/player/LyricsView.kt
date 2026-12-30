package com.ld.ktv.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import kotlin.math.abs

/**
 * 两个固定槽位（坐标与原布局基线完全不变）：
 *  - 左槽基线 h - 132dp、左对齐；
 *  - 右槽基线 h - 62dp、右对齐。
 * 文字本身不跨槽位移动：右槽原预备句唱到点在右槽原地渐变，左槽立即换入全新的下一轮预备句；
 * 下一句再对称原地翻转。预加载窗口最多保留 3 句引用，无模糊/阴影/逐字滤镜。
 */
class LyricsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f * density
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#1A081F3A")
        typeface = Typeface.DEFAULT_BOLD
    }

    private val unsungPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F5F2FF")
        typeface = Typeface.DEFAULT_BOLD
    }

    private val sungPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#6E5BE8")
        typeface = Typeface.DEFAULT_BOLD
    }

    private val nextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFFF")
        typeface = Typeface.DEFAULT_BOLD
    }

    @Volatile private var genderMode: Int = SingerGender.MODE_UNKNOWN

    fun setGenderMode(mode: Int) {
        genderMode = mode
        invalidate()
    }

    internal fun genderModeForTest(): Int = genderMode

    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#9C92C6")
        textSize = 20f * density
    }

    private var lyric: Lyric = Lyric.EMPTY
    private var currentIndex = -1
    private var positionMs = 0L
    private var emptyHint: String? = null

    @JvmField
    var globalOffsetMs: Long = 0L

    private var timeArray: LongArray = LongArray(0)
    private var bubbleTimes: LongArray = LongArray(0)
    private var bubbleEnds: LongArray = LongArray(0)
    private var bubbleTexts: List<String> = emptyList()
    private var lastBubbleCountDrawn: Int = -1
    private var lastGuidePlayingState: Boolean = false

    /** 小窗导唱气泡播放态（由绑定器按后台音频 isPlaying 同步；全屏播放页不使用此字段，气泡仍走 welcomeBubble 视图）。 */
    @Volatile var guideBubblePlaying: Boolean = false

    private val bubbleCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = android.graphics.Color.parseColor("#3D6BFF")
    }
    private val bubbleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = android.graphics.Color.parseColor("#66FFFFFF")
    }
    private val bubbleLetterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val preloadWindow = ArrayList<LyricLine>(3)
    private var lastInvalidatedProgress = -1f

    private class FitCache(
        val text: String,
        val avail: Float,
        val size: Float,
        val width: Float,
        val cumAdv: FloatArray // cumAdv[i] 为前 i 个字符的累计像素宽，末尾归一到 width
    )
    private val fitCacheList = ArrayList<FitCache>(4)

    private fun fitText(text: String, avail: Float, baseSize: Float = 46f * density): FitCache {
        for (c in fitCacheList) if (c.text == text && c.avail == avail && c.size <= baseSize + 1f) return c
        var size = baseSize
        unsungPaint.textSize = size
        var measured = unsungPaint.measureText(text)
        if (measured > avail) {
            val minSize = if (baseSize >= 45f * density) 24f * density else baseSize * 0.55f
            size = (size * avail / measured).coerceAtLeast(minSize)
            unsungPaint.textSize = size
            measured = unsungPaint.measureText(text)
        }
        val n = text.length
        val wArr = FloatArray(n)
        if (n > 0) runCatching { unsungPaint.getTextWidths(text, 0, n, wArr) }
        val cum = FloatArray(n + 1)
        for (i in 0 until n) cum[i + 1] = cum[i] + wArr[i]
        if (cum[n] > 0f && measured > 0f) {
            val scale = measured / cum[n]
            for (i in 1..n) cum[i] *= scale
        } else if (n > 0) {
            for (i in 0..n) cum[i] = measured * i / n
        }
        val c = FitCache(text, avail, size, measured, cum)
        fitCacheList.add(0, c)
        if (fitCacheList.size > 4) fitCacheList.removeAt(fitCacheList.size - 1)
        return c
    }

    /** 逐字进度千分比换算为精确像素位置：按真实字符位置与字宽插值，而非整行宽度简单乘比例。 */
    internal fun fillWidthForProgress(cumAdv: FloatArray, textLen: Int, progress: Float, totalWidth: Float): Float {
        if (textLen <= 0 || progress <= 0f) return 0f
        if (progress >= 1f) return totalWidth
        val pos = progress * textLen
        val idx = pos.toInt().coerceIn(0, textLen - 1)
        val frac = (pos - idx).toFloat()
        val a = cumAdv.getOrElse(idx) { totalWidth * idx / textLen }
        val b = cumAdv.getOrElse(idx + 1) { totalWidth * (idx + 1) / textLen }
        return (a + (b - a) * frac).coerceIn(0f, totalWidth)
    }

    fun setLyric(value: Lyric, emptyHint: String = "暂无歌词") {
        lyric = value
        this.emptyHint = emptyHint
        currentIndex = -1
        positionMs = 0L
        lastInvalidatedProgress = -1f
        timeArray = LongArray(value.lines.size) { value.lines[it].timeMs }
        bubbleTimes = LongArray(value.lines.size) { value.lines[it].timeMs }
        bubbleTexts = value.lines.map { it.text }
        val exactEnds = LongArray(value.lines.size) { value.lines[it].endMs }
        bubbleEnds = BubbleTiming.estimateEndTimes(bubbleTimes, bubbleTexts, exactEnds)
        lastBubbleCountDrawn = -1
        rebuildPreload(0)
        invalidate()
    }

    /** 切歌/退出时立即断开旧歌词文本与时间数组引用。 */
    fun clearLyric() {
        lyric = Lyric.EMPTY
        timeArray = LongArray(0)
        bubbleTimes = LongArray(0)
        bubbleEnds = LongArray(0)
        bubbleTexts = emptyList()
        lastBubbleCountDrawn = -1
        preloadWindow.clear()
        fitCacheList.clear()
        currentIndex = -1
        positionMs = 0L
        lastInvalidatedProgress = -1f
        invalidate()
    }

    fun setStatusHint(hint: String?) {
        emptyHint = hint
        invalidate()
    }

    /** 时钟基准只由调用方传入伴奏音频进度；无渐变推进时完全不触发重绘。 */
    fun updatePosition(ms: Long) {
        positionMs = ms
        val effective = ms + globalOffsetMs
        val index = LyricsFlow.indexAt(timeArray, effective)
        val indexChanged = index != currentIndex
        currentIndex = index
        if (indexChanged) rebuildPreload(index.coerceAtLeast(0))

        val activeIdx = index.coerceAtLeast(0)
        val line = lyric.lines.getOrNull(activeIdx)
        val progress = if (line == null || index < 0) 0f else {
            LyricsFlow.progressForLine(line, effective, LyricsFlow.spanForLine(lyric.lines, activeIdx))
        }
        // 只要演唱句还没到区间末尾就持续按伴奏位置刷新（进度阈值降到 0.008，弱电视也顺滑且不空转）
        val moving = line != null && index >= 0 && progress < 1f
        if (indexChanged || (moving && abs(progress - lastInvalidatedProgress) >= 0.008f)) {
            lastInvalidatedProgress = progress
            invalidate()
        }
        if (compactCardMode) {
            val bc = if (guideBubblePlaying) BubbleTiming.evaluate(effective, bubbleTimes, bubbleEnds, bubbleTexts).visibleCount else 0
            if (bc != lastBubbleCountDrawn || guideBubblePlaying != lastGuidePlayingState) {
                lastBubbleCountDrawn = bc
                lastGuidePlayingState = guideBubblePlaying
                invalidate()
            }
        }
    }

    private fun rebuildPreload(fromIndex: Int) {
        preloadWindow.clear()
        val end = minOf(lyric.lines.size, fromIndex + 3)
        for (i in fromIndex.coerceAtMost(end) until end) preloadWindow.add(lyric.lines[i])
    }

    /**
     * 小窗卡片模式（默认 false）：播放页保持原坐标原字号；
     * 小窗内直接在卡片自身像素坐标绘制同款「左槽当前句渐变跟唱 + 右槽下一句」，
     * 字号按卡片高度计算并配深色描边与底部柔和暗衬底，压在 MV 画面上也清晰可读。
     */
    @Volatile var compactCardMode: Boolean = false

    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (compactCardMode) {
            drawCompactCardLyrics(canvas)
            return
        }
        drawLyricsAt(canvas, width.toFloat(), height.toFloat())
    }

    private fun drawCompactCardLyrics(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (lyric.lines.isEmpty()) {
            drawHint(canvas, h, emptyHint ?: "")
            return
        }
        val scrimTop = h * 0.20f
        scrimPaint.shader = android.graphics.LinearGradient(
            0f, scrimTop, 0f, h, android.graphics.Color.TRANSPARENT,
            android.graphics.Color.parseColor("#B30B0726"), android.graphics.Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, scrimTop, w, h, scrimPaint)
        scrimPaint.shader = null

        val fs = (h * 0.155f).coerceIn(14f * density, 22f * density)
        strokePaint.strokeWidth = 4.5f * density
        strokePaint.color = android.graphics.Color.parseColor("#E0100B28")
        val leftBaseline = h - fs * 1.98f
        val rightBaseline = h - fs * 0.58f
        val margin = 16f * density
        val avail = (w - margin * 2f).coerceAtLeast(40f)
        val frame = LyricsFlow.frame(lyric.lines, positionMs + globalOffsetMs)
        frame.left?.let {
            val role = lyric.lines.getOrNull(it.lineIndex)?.role ?: ' '
            val gc = SingerGender.gradientColorsForLine(genderMode, role)
            drawCompactSlot(canvas, it.text, slotIsLeft = true, baseline = leftBaseline, w = w, margin = margin, avail = avail, fs = fs, isCurrent = it.singing, progress = it.progress, colorStart = gc.first, colorEnd = gc.second)
        }
        frame.right?.let {
            val role = lyric.lines.getOrNull(it.lineIndex)?.role ?: ' '
            val gc = SingerGender.gradientColorsForLine(genderMode, role)
            drawCompactSlot(canvas, it.text, slotIsLeft = false, baseline = rightBaseline, w = w, margin = margin, avail = avail, fs = fs, isCurrent = it.singing, progress = it.progress, colorStart = gc.first, colorEnd = gc.second)
        }
        drawCompactGuideBubble(canvas, w, margin, avail, fs, leftBaseline, rightBaseline)
    }

    /** 与全屏 welcomeBubble 同一 BubbleTiming / 5 个 #3D6BFF 蓝圈 M 倒计时规则，贴在目标进唱句正上方，开唱即消失。 */
    private fun drawCompactGuideBubble(
        canvas: Canvas,
        w: Float,
        margin: Float,
        avail: Float,
        fs: Float,
        leftBaseline: Float,
        rightBaseline: Float
    ) {
        if (!guideBubblePlaying || bubbleTimes.isEmpty()) return
        val pos = positionMs + globalOffsetMs
        val d = BubbleTiming.evaluate(pos, bubbleTimes, bubbleEnds, bubbleTexts)
        if (d.visibleCount <= 0) return
        val targetIdx = BubblePlacement.targetIndexAt(bubbleTimes, pos)
        val upText = bubbleTexts.getOrElse(targetIdx) { "" }
        val upW = fitText(upText, avail, fs).width
        val prevIdx = (targetIdx - 1).coerceIn(0, bubbleTimes.lastIndex)
        val leftW = fitText(bubbleTexts.getOrElse(prevIdx) { "" }, avail, fs).width

        val diam = (fs * 1.10f).coerceIn(17f * density, 24f * density)
        val gap = diam * 0.22f
        val totalW = BubbleTiming.MAX_VISIBLE_BUBBLES * diam + (BubbleTiming.MAX_VISIBLE_BUBBLES - 1) * gap
        val targetLeft = if (targetIdx % 2 == 0) {
            margin
        } else {
            val textLeft = w - margin - upW
            val leftRight = margin + leftW
            val rightAligned = w - margin - totalW
            when {
                textLeft >= leftRight + 8f * density -> textLeft
                else -> rightAligned
            }.coerceIn(margin, (w - margin - diam).coerceAtLeast(margin))
        }
        val targetBaseline = if (targetIdx % 2 == 0) leftBaseline else rightBaseline
        val rawBottom = targetBaseline - fs * 1.22f
        val bottomY = maxOf(rawBottom, 46f * density + diam)
        bubbleRingPaint.strokeWidth = 1f * density
        bubbleLetterPaint.textSize = diam * 0.46f
        for (i in 0 until BubbleTiming.MAX_VISIBLE_BUBBLES) {
            if (i >= d.visibleCount) break
            val cx = targetLeft + i * (diam + gap) + diam / 2f
            val cy = bottomY - diam / 2f
            canvas.drawCircle(cx, cy, diam / 2f, bubbleCirclePaint)
            canvas.drawCircle(cx, cy, diam / 2f, bubbleRingPaint)
            canvas.drawText("M", cx, cy - (bubbleLetterPaint.ascent() + bubbleLetterPaint.descent()) / 2f, bubbleLetterPaint)
        }
    }

    private fun drawCompactSlot(
        canvas: Canvas,
        text: String,
        slotIsLeft: Boolean,
        baseline: Float,
        w: Float,
        margin: Float,
        avail: Float,
        fs: Float,
        isCurrent: Boolean,
        progress: Float,
        colorStart: Int,
        colorEnd: Int
    ) {
        val basePaint = if (isCurrent) unsungPaint else nextPaint
        val fit = fitText(text, avail, fs)
        basePaint.textSize = fit.size
        strokePaint.textSize = fit.size
        sungPaint.textSize = fit.size
        val x = if (slotIsLeft) margin else w - margin - fit.width
        canvas.drawText(text, x, baseline, strokePaint)
        canvas.drawText(text, x, baseline, basePaint)
        if (isCurrent && progress > 0f) {
            sungPaint.shader = android.graphics.LinearGradient(
                x, baseline, x + fit.width, baseline, colorStart, colorEnd,
                android.graphics.Shader.TileMode.CLAMP
            )
            val filled = fillWidthForProgress(fit.cumAdv, text.length, progress, fit.width)
            canvas.save()
            canvas.clipRect(x, baseline - fit.size * 1.4f, x + filled, baseline + fit.size * 0.4f)
            canvas.drawText(text, x, baseline, sungPaint)
            canvas.restore()
            sungPaint.shader = null
        }
    }

    private fun drawLyricsAt(canvas: Canvas, w: Float, h: Float) {
        if (lyric.lines.isEmpty()) {
            drawHint(canvas, h, emptyHint ?: "")
            return
        }

        val leftBaseline = h - 132f * density
        val rightBaseline = h - 62f * density
        val frame = LyricsFlow.frame(lyric.lines, positionMs + globalOffsetMs)
        frame.left?.let {
            val role = lyric.lines.getOrNull(it.lineIndex)?.role ?: ' '
            val gc = SingerGender.gradientColorsForLine(genderMode, role)
            drawSlot(canvas, it.text, slotIsLeft = true, baseline = leftBaseline, w = w, isCurrent = it.singing, progress = it.progress, colorStart = gc.first, colorEnd = gc.second)
        }
        frame.right?.let {
            val role = lyric.lines.getOrNull(it.lineIndex)?.role ?: ' '
            val gc = SingerGender.gradientColorsForLine(genderMode, role)
            drawSlot(canvas, it.text, slotIsLeft = false, baseline = rightBaseline, w = w, isCurrent = it.singing, progress = it.progress, colorStart = gc.first, colorEnd = gc.second)
        }
    }


    private fun drawSlot(
        canvas: Canvas,
        text: String,
        slotIsLeft: Boolean,
        baseline: Float,
        w: Float,
        isCurrent: Boolean,
        progress: Float,
        colorStart: Int,
        colorEnd: Int
    ) {
        val margin = 88f * density
        val avail = w - margin * 2f
        val basePaint = if (isCurrent) unsungPaint else nextPaint
        val fit = fitText(text, avail)
        basePaint.textSize = fit.size
        strokePaint.textSize = fit.size
        sungPaint.textSize = fit.size
        val x = if (slotIsLeft) margin else w - margin - fit.width

        canvas.drawText(text, x, baseline, strokePaint)
        canvas.drawText(text, x, baseline, basePaint)
        if (isCurrent && progress > 0f) {
            sungPaint.shader = android.graphics.LinearGradient(
                x, baseline, x + fit.width, baseline, colorStart, colorEnd,
                android.graphics.Shader.TileMode.CLAMP
            )
            val filled = fillWidthForProgress(fit.cumAdv, text.length, progress, fit.width)
            canvas.save()
            canvas.clipRect(x, baseline - fit.size * 1.4f, x + filled, baseline + fit.size * 0.4f)
            canvas.drawText(text, x, baseline, sungPaint)
            canvas.restore()
            sungPaint.shader = null
        }
    }

    private fun drawHint(canvas: Canvas, h: Float, hint: String) {
        if (hint.isBlank()) return
        hintPaint.textSize = 18f * density
        canvas.drawText(hint, 24f * density, h - 40f * density, hintPaint)
    }

    internal fun preloadQueueSizeForTest(): Int = preloadWindow.size
    internal fun currentFrameForTest(): LyricsFlow.Frame = LyricsFlow.frame(lyric.lines, positionMs + globalOffsetMs)
}
