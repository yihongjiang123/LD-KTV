package com.ld.ktv.player

import com.ld.ktv.source.LyricLine

/**
 * 双位置歌词流转纯逻辑（槽位坐标永不改变，文字不跨槽搬运）：
 *  状态 i（i 为当前演唱句下标，从 0 起）：
 *   - i 偶数：左上演唱第 i 句（渐变），右下第 i+1 句白字预备；
 *   - i 奇数：右下原本的预备句第 i 句在右下原地切为演唱渐变，左上立刻刷新全新的第 i+1 句作预备。
 *  因而第 i+1 句从预备态切到演唱态时始终留在它原来的槽位。
 *  预加载窗口只暴露当前句起最多 3 句引用，不额外复制字符串。
 */
object LyricsFlow {

    enum class Slot { LEFT_TOP, RIGHT_BOTTOM }

    data class SlotContent(
        val lineIndex: Int,
        val text: String,
        val slot: Slot,
        val singing: Boolean,
        val progress: Float
    )

    data class Frame(
        val left: SlotContent?,
        val right: SlotContent?,
        val currentIndex: Int,
        val activeSlot: Slot,
        val preloadWindow: List<LyricLine>
    )

    fun indexAt(times: LongArray, ms: Long): Int {
        var lo = 0
        var hi = times.size - 1
        var result = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (times[mid] <= ms) {
                result = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return result
    }

    /**
     * 计算本句渐变的伴奏时间跨度：严格取相邻 LRC 句首时间戳区间 [curr.start, next.start)，
     * 不按字数匀速估算句长（字数估算会导致短句拖腔快几秒、长句慢几秒）。
     */
    fun spanForLine(lines: List<LyricLine>, index: Int): Long {
        val line = lines.getOrNull(index) ?: return 6_000L
        val next = lines.getOrNull(index + 1)
        val end = next?.timeMs ?: (line.timeMs + 6_000L)
        return (end - line.timeMs).coerceAtLeast(300L)
    }

    fun progressAt(currStartMs: Long, spanMs: Long, positionMs: Long): Float =
        ((positionMs - currStartMs).toFloat() / spanMs.toFloat()).coerceIn(0f, 1f)

    /**
     * 单句渐变进度：有酷狗逐字 KRC 曲线时按真实每字起止时间插值（唱字时平滑走秒、停顿不爬、唱完即 100%）；
     * 无逐字数据时退回原「句首→下一句首」线性区间。
     */
    fun progressForLine(line: LyricLine, positionMs: Long, fallbackSpanMs: Long): Float =
        com.ld.ktv.source.KugouKrc.curveProgress(line.krcCurve, positionMs)
            ?: progressAt(line.timeMs, fallbackSpanMs, positionMs)

    fun frame(lines: List<LyricLine>, positionMs: Long): Frame {
        if (lines.isEmpty()) {
            return Frame(null, null, -1, Slot.LEFT_TOP, emptyList())
        }
        var lo = 0
        var hi = lines.size - 1
        var rawIndex = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= positionMs) {
                rawIndex = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        val i = rawIndex.coerceAtLeast(0)
        val beforeFirst = rawIndex < 0
        val current = lines[i]
        val next = lines.getOrNull(i + 1)
        // 唯一自变量是传入的伴奏音频播放位置 positionMs；有逐字 KRC 按每字精确时间推进，否则按相邻句首区间线性推进
        val span = spanForLine(lines, i)
        val progress = if (beforeFirst) 0f else progressForLine(current, positionMs, span)

        val activeSlot = if (i % 2 == 0) Slot.LEFT_TOP else Slot.RIGHT_BOTTOM
        val reserveSlot = if (activeSlot == Slot.LEFT_TOP) Slot.RIGHT_BOTTOM else Slot.LEFT_TOP
        val activeContent = SlotContent(i, current.text, activeSlot, singing = !beforeFirst, progress = progress)
        val reserveContent = next?.let {
            SlotContent(i + 1, it.text, reserveSlot, singing = false, progress = 0f)
        }
        val preloadEnd = minOf(lines.size, i + 3)
        val preload = if (preloadEnd > i) lines.subList(i, preloadEnd) else emptyList()
        return if (activeSlot == Slot.LEFT_TOP) {
            Frame(activeContent, reserveContent, rawIndex, activeSlot, preload)
        } else {
            Frame(reserveContent, activeContent, rawIndex, activeSlot, preload)
        }
    }

    /**
     * 气泡区间分支开关：只要存在有效来源（伴奏/原曲音源或歌曲来源）且加载了清洗后 LRC，
     * 所有歌曲都开启前奏/间奏第 1 句歌词的辅助进唱气泡；仅两者皆空时关闭。
     */
    fun bubbleBranchEnabled(trackSourceId: String, songSourceId: String): Boolean {
        val effective = trackSourceId.ifBlank { songSourceId }
        return effective.isNotBlank()
    }
}
