package com.ld.ktv

import com.ld.ktv.player.BubblePlacement
import com.ld.ktv.player.BubbleTiming
import com.ld.ktv.player.LyricsFlow
import com.ld.ktv.source.LrcParser
import org.junit.Assert.*
import org.junit.Test

/** 验证：每一首歌都有前奏/间奏第 1 句歌词的辅助进唱气泡，且气泡贴在该句正上方、上下只留一点点间距。 */
class BubbleEverySong210Test {

    @Test
    fun allTrackSourcesWithLyricsEnableBubbleBranch() {
        assertTrue(LyricsFlow.bubbleBranchEnabled("netease", "netease"))
        assertTrue(LyricsFlow.bubbleBranchEnabled("fivesing", "netease"))
        assertTrue(LyricsFlow.bubbleBranchEnabled("bili", "netease"))
        assertTrue(LyricsFlow.bubbleBranchEnabled("", "netease"))
        assertTrue(LyricsFlow.bubbleBranchEnabled("local", ""))
        assertTrue(LyricsFlow.bubbleBranchEnabled("kugou", "kugou"))
        assertTrue(LyricsFlow.bubbleBranchEnabled("kugou", "netease"))
        assertTrue(LyricsFlow.bubbleBranchEnabled("netease", "kugou"))
        assertFalse(LyricsFlow.bubbleBranchEnabled("", ""))
    }

    @Test
    fun realisticSongsWithPeriodsLongLinesAndBookTitleCreditsAllGetIntroAndInterludeBubbles() {
        val raw = """
            [00:00.50]专辑《幻想》
            [00:01.00]作词：某人
            [00:18.00]风到这里就是粘。
            [00:23.00]粘住过客的思念。
            [00:28.00]雨到了这里缠成线缠住我们留恋人世间那一点点的时间与誓言
            [00:58.00]相信爱一天抵过永远
            [01:16.00]在这一刹那冻结了时间。
            [01:32.00]后来的我们又遇见
        """.trimIndent()
        val cleaned = LrcParser.cleanForSong(LrcParser.parse(raw).lines, "江南", "林俊杰")
        assertEquals(6, cleaned.size) // 《幻想》与作词行被屏蔽，第一句落在真正开唱句
        assertEquals(18_000L, cleaned[0].timeMs)

        val starts = LongArray(cleaned.size) { cleaned[it].timeMs }
        val texts = cleaned.map { it.text }
        val ends = BubbleTiming.estimateEndTimes(starts, texts)

        // 每首歌前奏：首句前 8.5s 亮 5 个气泡，演唱时段隐藏
        val introD = BubbleTiming.evaluate(9_500L, starts, ends, texts)
        assertTrue(introD.inIntro)
        assertEquals(5, introD.visibleCount)
        assertEquals(0, BubbleTiming.evaluate(19_000L, starts, ends, texts).visibleCount)

        // 长 30 字唱句后的 30s 间奏：也必须有 5 泡窗口，不被字数估算吞掉；目标句为间奏第 1 句 lines[3]（右下槽）
        val inter5Pos = run {
            var x = starts[2]
            while (x < starts[3]) {
                if (BubbleTiming.evaluate(x, starts, ends, texts).visibleCount == 5) return@run x
                x += 100L
            }
            -1L
        }
        assertTrue("长句后的间奏必须出现 5 泡窗口", inter5Pos > 0)
        assertEquals(3, BubblePlacement.targetIndexAt(starts, inter5Pos))

        // idx=3（奇数）后的间奏，间奏第 1 句为 lines[4]（偶数，左上槽）
        val interEvenPos = run {
            var x = starts[3]
            while (x < starts[4]) {
                if (BubbleTiming.evaluate(x, starts, ends, texts).inInterlude &&
                    BubbleTiming.evaluate(x, starts, ends, texts).visibleCount == 5
                ) return@run x
                x += 100L
            }
            -1L
        }
        assertTrue(interEvenPos > 0)
        assertEquals(4, BubblePlacement.targetIndexAt(starts, interEvenPos))
    }

    @Test
    fun bubblePlacementSitsSnuglyAboveExactTargetSlot() {
        val density = 1f
        val w = 1280f
        // 前奏目标句 0 -> 左槽，bottomMargin = 176dp（较旧 195 下移 19dp），基线 h-132dp，气泡底在基线上 44dp
        val pIntro = BubblePlacement.compute(0, w, density, 322f, 322f)
        assertEquals(0, pIntro.targetIndex)
        assertEquals(LyricsFlow.Slot.LEFT_TOP, pIntro.slot)
        assertEquals(176f, pIntro.bottomMarginPx, 0.01f)
        assertEquals(88f, pIntro.marginStartPx, 0.01f)
        // 可见字顶约基线上方 36dp：间距 = 44 - 36 = 8dp，落在「一点点」4~14dp 内且不压字
        val gapDp = BubblePlacement.BUBBLE_BOTTOM_ABOVE_BASELINE_DP - 36f
        assertTrue(gapDp in 4f..14f)

        // 间奏目标句为奇数（lines[1]）-> 右下槽：bottomMargin = 106dp，位于右下基线 h-62dp 上方 44dp
        val pRight = BubblePlacement.compute(1, w, density, 300f, 600f)
        assertEquals(LyricsFlow.Slot.RIGHT_BOTTOM, pRight.slot)
        assertEquals(106f, pRight.bottomMarginPx, 0.01f)
        // textLeft = 1280 - 88 - 300 = 892；leftTextRight = 88 + 600 = 688，892 >= 698 -> 直接对齐目标句首字左缘 892
        assertEquals(892f, pRight.marginStartPx, 0.01f)
        // 左句较长占住目标首字上方（leftTextRight=988，988+10=998 <= rightAligned=1018）时退到右对齐 1018
        val pRightLongLeft = BubblePlacement.compute(1, w, density, 300f, 900f)
        assertEquals(1018f, pRightLongLeft.marginStartPx, 0.01f)
    }
}
