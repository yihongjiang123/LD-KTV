package com.ld.ktv.player

/**
 * 辅助进唱气泡位置计算（纯函数，不读视频时间、不改 activity_player.xml）：
 *  - 目标句 = 前奏的第 1 句歌词（lines[0]）或间奏后的第 1 句歌词（lines[idx+1]）；
 *  - 目标句槽位与 LyricsView 定稿槽位严格一致：偶数下标在 LEFT_TOP（基线 h-132dp，左 x=88dp），
 *    奇数下标在 RIGHT_BOTTOM（基线 h-62dp，右对齐）；
 *  - 气泡底边贴在目标句可见字顶上方一点点（距基线 44dp，字顶约距基线 35~37dp，视觉缝隙约 7~9dp，
 *    较原 bottomMargin=195dp 再往下挪 19dp）。
 */
object BubblePlacement {

    const val LEFT_BASELINE_FROM_BOTTOM_DP = 132f
    const val RIGHT_BASELINE_FROM_BOTTOM_DP = 62f
    const val TEXT_MARGIN_DP = 88f
    const val TEXT_BASE_SIZE_DP = 46f
    const val TEXT_MIN_SIZE_DP = 24f
    const val BUBBLE_BOTTOM_ABOVE_BASELINE_DP = 44f
    const val BUBBLE_ROW_WIDTH_DP = 174f

    data class Placement(
        val targetIndex: Int,
        val slot: LyricsFlow.Slot,
        val marginStartPx: Float,
        val bottomMarginPx: Float
    )

    fun targetIndexAt(bubbleTimes: LongArray, posMs: Long): Int {
        if (bubbleTimes.isEmpty()) return 0
        val raw = LyricsFlow.indexAt(bubbleTimes, posMs)
        return (raw + 1).coerceIn(0, bubbleTimes.lastIndex)
    }

    fun compute(
        targetIndex: Int,
        containerWidthPx: Float,
        density: Float,
        upcomingTextWidthPx: Float,
        leftTextWidthPx: Float
    ): Placement {
        val d = density.coerceAtLeast(0.5f)
        val isLeft = targetIndex % 2 == 0
        val slot = if (isLeft) LyricsFlow.Slot.LEFT_TOP else LyricsFlow.Slot.RIGHT_BOTTOM
        val bottomMarginDp = if (isLeft) LEFT_BASELINE_FROM_BOTTOM_DP else RIGHT_BASELINE_FROM_BOTTOM_DP
        val bottomMarginPx = (bottomMarginDp + BUBBLE_BOTTOM_ABOVE_BASELINE_DP) * d
        val bubbleW = BUBBLE_ROW_WIDTH_DP * d

        val marginStartPx = if (isLeft) {
            TEXT_MARGIN_DP * d
        } else {
            val textLeft = containerWidthPx - TEXT_MARGIN_DP * d - upcomingTextWidthPx
            val leftTextRight = TEXT_MARGIN_DP * d + leftTextWidthPx
            val rightAligned = containerWidthPx - TEXT_MARGIN_DP * d - bubbleW
            when {
                // 首选：气泡左缘精确对齐目标句（右下句）首字左缘，前提是水平方向不蹭到左上句尾部
                textLeft >= leftTextRight + 10f * d -> textLeft
                // 次选：左句较长占住了目标句首字上方时，右对齐到目标句末尾上方
                leftTextRight + 10f * d <= rightAligned -> rightAligned
                else -> textLeft
            }.coerceAtLeast(16f * d)
        }
        return Placement(targetIndex, slot, marginStartPx, bottomMarginPx)
    }

    /** 与 LyricsView.fitText 完全同参数的文本像素宽（46dp 起，超宽缩放到最小 24dp）。 */
    fun fittedTextWidth(
        text: String,
        containerWidthPx: Float,
        density: Float,
        measure: (String, Float) -> Float
    ): Float {
        val d = density.coerceAtLeast(0.5f)
        var size = TEXT_BASE_SIZE_DP * d
        var measured = measure(text, size)
        val avail = containerWidthPx - 2f * TEXT_MARGIN_DP * d
        if (avail > 0f && measured > avail) {
            size = (size * avail / measured).coerceAtLeast(TEXT_MIN_SIZE_DP * d)
            measured = measure(text, size)
        }
        return measured
    }
}
