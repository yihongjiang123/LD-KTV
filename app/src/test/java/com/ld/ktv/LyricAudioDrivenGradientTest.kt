package com.ld.ktv

import android.app.Application
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.player.LyricsFlow
import com.ld.ktv.player.LyricsView
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 歌词渐变只跟随伴奏音频时间与 LRC 相邻句首时间戳，与字数匀速估算无关。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LyricAudioDrivenGradientTest {

    @Test
    fun progressDependsOnlyOnAudioPositionAndLrcTimestampsNotCharacterCount() {
        // 第一句 3 个字（拖腔长），第二句 18 个字（唱得密），区间刻意相同 12 秒
        val lines = listOf(
            LyricLine(10_000L, "爱"),
            LyricLine(22_000L, "圈圈圆圆圈圈天天年年天天的我深深看你的脸"),
            LyricLine(34_000L, "第三句")
        )
        val fShortA = LyricsFlow.frame(lines, 13_000L)
        val fLongA = LyricsFlow.frame(listOf(lines[1], lines[2]), 22_000L + 3_000L)
        assertEquals(0.25f, fShortA.left!!.progress, 0.0001f)
        assertEquals(0.25f, fLongA.left!!.progress, 0.0001f)

        // 短句拖腔到 6 秒（占 12 秒区间一半）时进度才 50%，不再按字数 2 秒提前全紫
        val mid = LyricsFlow.frame(lines, 16_000L)
        assertEquals(0.5f, mid.left!!.progress, 0.0001f)
        // 到下一句开唱前 1ms，渐变刚好接近 100%，切换时刻仍是下一句 LRC start（槽位翻转规则不动）
        val beforeNext = LyricsFlow.frame(lines, 21_999L)
        assertTrue(beforeNext.left!!.progress > 0.99f)
        val atNext = LyricsFlow.frame(lines, 22_000L)
        assertEquals(1, atNext.currentIndex)
        assertEquals(LyricsFlow.Slot.RIGHT_BOTTOM, atNext.activeSlot)
        assertEquals("圈圈圆圆圈圈天天年年天天的我深深看你的脸", atNext.right!!.text)
        assertEquals(0f, atNext.right!!.progress, 0.0001f)
    }

    @Test
    fun lyricsViewProgressPausesWhenAudioPositionStopsAndSyncsOnResume() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val view = LyricsView(app)
        val lp = FrameLayout.LayoutParams(1280, 720)
        view.layoutParams = lp
        view.layout(0, 0, 1280, 720)
        val lyric = Lyric(listOf(LyricLine(5_000L, "第一句歌词"), LyricLine(15_000L, "第二句歌词")))
        view.setLyric(lyric)

        // 伴奏播到 10s：进度恰好 50%
        view.updatePosition(10_000L)
        assertEquals(0.5f, view.currentFrameForTest().left!!.progress, 0.001f)
        // 暂停（调用方停止推进 positionMs）：无论墙钟过多久，歌词渐变保持不动
        val frozen = view.currentFrameForTest().left!!.progress
        Thread.sleep(120L)
        assertEquals(frozen, view.currentFrameForTest().left!!.progress, 0f)
        // 伴奏恢复播到 12.5s：进度直接对齐到 75%，不靠本地累加漂移
        view.updatePosition(12_500L)
        assertEquals(0.75f, view.currentFrameForTest().left!!.progress, 0.001f)
        // seek 回 6s：立即回落到 10%
        view.updatePosition(6_000L)
        assertEquals(0.1f, view.currentFrameForTest().left!!.progress, 0.001f)
    }
}
