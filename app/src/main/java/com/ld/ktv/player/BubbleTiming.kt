package com.ld.ktv.player

import kotlin.math.min

/**
 * 前奏/间奏气泡纯区间状态机：只认音频时钟位置，不读取 MV 时间，也不做逐帧对象分配以外的计算。
 *
 * 区间边界（左闭右开，保证开唱瞬间 immediately 退出气泡区间）：
 *  - 前奏：[0, 第一句 start)
 *  - 演唱：任一句 [start, end)
 *  - 间奏：[上一句 end, 下一句 start)
 */
object BubbleTiming {

    const val SHOW_WINDOW_MS = 10_000L
    const val PER_BUBBLE_MS = 1_000L
    const val MAX_VISIBLE_BUBBLES = 5

    /** 只有真实非演唱间隔达到 10 秒才算「间奏」；普通两句间的换气停顿（通常 1~6s）一律不算，避免每句都冒泡。 */
    const val MIN_INTERLUDE_GAP_MS = 10_000L

    data class LineInterval(val startMs: Long, val endMs: Long, val text: String)

    data class Decision(
        val inIntro: Boolean,
        val inInterlude: Boolean,
        val visibleCount: Int,
        val reason: String
    )

    /**
     * LRC 模型只有 start、没有独立 end：按中文真实演唱语速（约 280ms/字）估算演唱句尾并封顶到下一句 start。
     * 旧公式 500ms/字会把 20 字长句估成 10.9s，吞掉真实乐器间奏导致间奏气泡被 5s 规则误杀；
     * 新上限 8s 保证长句后的间奏也能正常进入辅助进唱气泡窗口。
     */
    private fun bubbleLineSpanMs(text: String): Long {
        var chars = 0
        for (ch in text) {
            if (ch.isWhitespace()) continue
            if (ch.isLetterOrDigit() || ch.code >= 0x2E80) chars++
        }
        return (1_200L + chars * 280L).coerceIn(2_200L, 8_000L)
    }

    fun estimateEndTimes(starts: LongArray, texts: List<String>, exactEnds: LongArray? = null): LongArray {
        val out = LongArray(starts.size)
        for (i in starts.indices) {
            val start = starts[i].coerceAtLeast(0L)
            val nextStart = starts.getOrNull(i + 1) ?: (start + 8_000L)
            val exact = exactEnds?.getOrNull(i) ?: -1L
            if (exact > start && (i + 1 >= starts.size || exact <= nextStart)) {
                // 逐字 KRC 给出的真实唱完时刻优先
                out[i] = min(exact, nextStart).coerceAtLeast(start)
            } else {
                val natural = bubbleLineSpanMs(texts.getOrElse(i) { "" })
                out[i] = min(start + natural, nextStart).coerceAtLeast(start)
            }
        }
        return out
    }

    fun evaluate(
        nowMs: Long,
        starts: LongArray,
        ends: LongArray,
        texts: List<String>
    ): Decision {
        if (starts.isEmpty() || ends.size < starts.size || nowMs < 0L) {
            return Decision(false, false, 0, "no_zone")
        }
        val firstStart = starts[0]
        if (nowMs < firstStart) {
            return timingDecision(nowMs, true, false, nowMs, firstStart, prevTextOrNull = null)
        }

        // 二分找最后一个 start <= nowMs 的歌词索引
        var lo = 0
        var hi = starts.lastIndex
        var idx = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] <= nowMs) {
                idx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (idx < 0) return Decision(false, false, 0, "no_zone")
        val nextIdx = idx + 1
        if (nextIdx >= starts.size) return Decision(false, false, 0, "after_last_lyric")

        val end = ends[idx]
        if (nowMs < end) return Decision(false, false, 0, "singing")

        val nextStart = starts[nextIdx]
        if (nowMs >= nextStart || nextStart <= end) {
            return Decision(false, false, 0, "singing_boundary")
        }
        val prevText = texts.getOrElse(idx) { "" }
        return timingDecision(nowMs, false, true, end, nextStart, prevText)
    }

    /** 测试与显式 end 数据共用的区间入口，避免依赖 LRC 句尾估算。 */
    fun evaluateIntervals(nowMs: Long, lines: List<LineInterval>): Decision {
        if (lines.isEmpty() || nowMs < 0L) return Decision(false, false, 0, "no_zone")
        val first = lines.first().startMs
        if (nowMs < first) {
            return timingDecision(nowMs, true, false, nowMs, first, null)
        }
        for (i in lines.indices) {
            val cur = lines[i]
            val next = lines.getOrNull(i + 1) ?: return Decision(false, false, 0, "after_last_lyric")
            if (nowMs >= cur.startMs && nowMs < cur.endMs) return Decision(false, false, 0, "singing")
            if (nowMs >= cur.endMs && nowMs < next.startMs && next.startMs > cur.endMs) {
                return timingDecision(nowMs, false, true, cur.endMs, next.startMs, cur.text)
            }
        }
        return Decision(false, false, 0, "singing_boundary")
    }

    private fun timingDecision(
        nowMs: Long,
        intro: Boolean,
        interlude: Boolean,
        zoneStart: Long,
        nextStart: Long,
        prevTextOrNull: String?
    ): Decision {
        // 间奏门槛：真实非演唱间隔必须 >=10s 才算间奏；普通句间换气停顿直接判为非气泡区间（连区间标记也不置位）
        if (interlude) {
            val gap = nextStart - zoneStart
            if (gap < MIN_INTERLUDE_GAP_MS) {
                return Decision(false, false, 0, "interlude_short_filtered")
            }
        }
        val remaining = nextStart - nowMs
        if (remaining <= 0L) return Decision(false, false, 0, "singing_boundary")
        if (remaining > SHOW_WINDOW_MS) {
            // 区间标记保持 true；倒计时窗口未开启时不抢屏，到 <=10s 自动一次性亮 5 个
            return Decision(intro, interlude, 0, "waiting_10s_window")
        }
        val count = (((remaining - 1L) / PER_BUBBLE_MS) + 1L).toInt().coerceIn(1, MAX_VISIBLE_BUBBLES)
        return Decision(intro, interlude, count, if (intro) "intro_countdown" else "interlude_countdown")
    }
}
