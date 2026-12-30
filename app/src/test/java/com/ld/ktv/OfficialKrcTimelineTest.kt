package com.ld.ktv

import com.ld.ktv.player.OfficialKrcTimeline
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 官方 KRC 基准轴 + ±2s 内整体平移规律测试（2.2.22）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OfficialKrcTimelineTest {

    private fun sample(): Lyric = Lyric(listOf(
        LyricLine(13_208L, "第一句", 16_000L, longArrayOf((13_208L shl 32) or 0L, (14_000L shl 32) or 500L, (15_000L shl 32) or 1000L)),
        LyricLine(20_160L, "第二句", 22_000L, longArrayOf((20_160L shl 32) or 0L, (21_000L shl 32) or 1000L))
    ))

    @Test
    fun zeroOffsetKeepsOfficialTimelineUnchanged() {
        val out = OfficialKrcTimeline.applyGlobalOffset(sample(), 0L)
        assertEquals(13_208L, out.lines[0].timeMs)
        assertEquals(20_160L, out.lines[1].timeMs)
        assertTrue(OfficialKrcTimeline.isKrc(out))
    }

    @Test
    fun offsetWithinTwoSecondsShiftsUniformlyWithoutChangingWordSpacing() {
        val src = sample()
        // 伴奏比原唱早 1.2 秒开唱 → 整体前移 1200ms
        val off = OfficialKrcTimeline.estimateOffsetMs(13_208L, 12_008L)
        assertEquals(-1_200L, off)
        val out = OfficialKrcTimeline.applyGlobalOffset(src, off)
        assertEquals(12_008L, out.lines[0].timeMs)
        assertEquals(18_960L, out.lines[1].timeMs)
        val c0 = out.lines[0].krcCurve!!
        val d01 = (c0[1] ushr 32) - (c0[0] ushr 32)
        assertEquals("逐字间隔必须不变", 792L, d01)
    }

    @Test
    fun mismatchReferenceBeyondTwoSecondsIsRejected() {
        assertEquals(0L, OfficialKrcTimeline.estimateOffsetMs(13_000L, 25_000L))
        assertEquals(0L, OfficialKrcTimeline.estimateOffsetMs(13_000L, 5_000L))
        // 超出 ±2s 的非法输入平移也会被硬钳制在 ±2s 内
        val out = OfficialKrcTimeline.applyGlobalOffset(sample(), 30_000L)
        assertEquals(15_208L, out.lines[0].timeMs)
    }

    @Test
    fun detectFirstSoundFromMp3MatchesDelayAndComputesUniformShift() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val cls = javaClass.classLoader!!
        val f1500 = java.io.File(ctx.cacheDir, "probe_1500_test.mp3")
        val f200 = java.io.File(ctx.cacheDir, "probe_200_test.mp3")
        f1500.writeBytes(cls.getResourceAsStream("probe_1500ms.mp3")!!.readBytes())
        f200.writeBytes(cls.getResourceAsStream("probe_200ms.mp3")!!.readBytes())
        val accMs = OfficialKrcTimeline.detectFirstSoundMp3(f1500)
        val origMs = OfficialKrcTimeline.detectFirstSoundMp3(f200)
        assertTrue("acc first sound ~1500ms got=$accMs", accMs in 1_400L..1_750L)
        assertTrue("orig first sound ~200ms got=$origMs", origMs in 120L..450L)
        val off = OfficialKrcTimeline.estimateOffsetFromOnset(accMs, origMs)
        assertTrue("伴奏比原唱晚 ~1.3s 响起则歌词整体后移 ~1.3s off=$off", off in 1_000L..1_600L)
        f1500.delete(); f200.delete()
    }
}
