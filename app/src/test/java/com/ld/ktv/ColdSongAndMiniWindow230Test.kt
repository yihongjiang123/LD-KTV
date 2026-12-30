package com.ld.ktv

import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.player.ColdSongRematchGate
import com.ld.ktv.player.LyricAudioAligner
import com.ld.ktv.player.OfficialKrcTimeline
import com.ld.ktv.player.VocalReferenceCalibrator
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ColdSongAndMiniWindow230Test {

    private fun res(
        offsetMs: Double,
        scale: Double = 1.0001,
        supp: Double = 0.95,
        mad: Double = 8.0,
        cos: Double = 0.34,
        inliers: Int = 15
    ) = LyricAudioAligner.AlignResult(offsetMs, scale, supp, mad, mad, cos, inliers, 16)

    @Test
    fun coldGateAcceptsOnlyExtremeVerifiedConstantShift() {
        // 实测《有多少爱可以重来》邓紫棋：原曲轴→伴奏轴偏移约 +8225ms，2.2.23 首声探测误给 +1332ms
        val shift = ColdSongRematchGate.decideConstantShift(
            res(8229.0, supp = 1.0, mad = 9.4, cos = 0.342, inliers = 16),
            res(8225.0, supp = 0.95, mad = 7.4, cos = 0.350, inliers = 19)
        )
        assertNotNull(shift)
        assertTrue("实测偏移应接近 8225~8230ms，实际=$shift", shift!! in 8215L..8235L)
    }

    @Test
    fun coldGateNeverTouchesNormalSongsLikeWeiyiOrWoHuainiande() {
        // 《唯一》真实色度偏移 -2046ms（2.2.23 首声探测 -2000ms 已够准）：因绝对值 < 2.5s 不重配
        assertNull(ColdSongRematchGate.decideConstantShift(res(-2046.0, mad = 3.5, cos = 0.68), res(-2045.0, mad = 3.5, cos = 0.68)))
        // 《我怀念的》带和声伴奏真实色度 supp=0.13：窗口一致性极低直接拒绝
        assertNull(ColdSongRematchGate.decideConstantShift(res(8000.0, supp = 0.13, inliers = 2), res(8010.0, supp = 0.15, inliers = 3)))
        // 普通 0.5s~2s 级偏差一律交给 2.2.23 原首声逻辑
        assertNull(ColdSongRematchGate.decideConstantShift(res(500.0), res(502.0)))
        assertNull(ColdSongRematchGate.decideConstantShift(res(1999.0), res(2001.0)))
        // 两组独立窗口结果不一致（撞到同旋律假峰）拒绝
        assertNull(ColdSongRematchGate.decideConstantShift(res(8000.0), res(8600.0)))
        // 变速拉伸 / 拟合残差大 / 余弦过低 / 超大越界偏移均拒绝
        assertNull(ColdSongRematchGate.decideConstantShift(res(8000.0, scale = 1.02), res(8000.0)))
        assertNull(ColdSongRematchGate.decideConstantShift(res(8000.0, mad = 60.0), res(8000.0)))
        assertNull(ColdSongRematchGate.decideConstantShift(res(8000.0, cos = 0.18), res(8000.0)))
        assertNull(ColdSongRematchGate.decideConstantShift(res(45_000.0), res(45_000.0)))
        assertNull(ColdSongRematchGate.decideConstantShift(null, res(8000.0)))
    }

    @Test
    fun boundLyricTagsNeverEnterColdRematchAndConstantsPreserved() {
        assertFalse(ColdSongRematchGate.isEligibleLyricTag("kugou_hash_lrc:abc123"))
        assertFalse(ColdSongRematchGate.isEligibleLyricTag("ne_accomp_lrc:123"))
        assertFalse(ColdSongRematchGate.isEligibleLyricTag("vocal_cal_cache"))
        assertFalse(ColdSongRematchGate.isEligibleLyricTag("cache_aligned"))
        assertTrue(ColdSongRematchGate.isEligibleLyricTag("kugou_lrc"))

        // 2.2.23 官方绑定判断与 ±2s 首声钳制原样保留
        assertTrue(VocalReferenceCalibrator.isBoundToAccompAxis("kugou_hash_lrc:abc"))
        assertFalse(VocalReferenceCalibrator.isBoundToAccompAxis("kugou_lrc"))
        val ly = Lyric(listOf(LyricLine(20_000L, "测试句", 23_000L, longArrayOf((20_000L shl 32) or 0L, (21_000L shl 32) or 1000L))))
        assertEquals(22_000L, OfficialKrcTimeline.applyGlobalOffset(ly, 8_000L).lines[0].timeMs)
        val cold = LyricAudioAligner.shiftLyric(ly, 1.0, 8_230.0)
        assertEquals(28_230L, cold.lines[0].timeMs)
        val c = cold.lines[0].krcCurve!!
        assertEquals("逐字间隔必须保持不变", 1_000L, (c[1] ushr 32) - (c[0] ushr 32))

        // 干净缓存命名空间：不读 2.2.22~2.2.29 可能污染的缓存
        val tr = Track("https://example.com/a.mp3", TrackKind.PLATFORM_ACCOMP)
        assertTrue(com.ld.ktv.player.AccompanimentAudioAligner.alignedCacheScope(tr).startsWith("v2230_offkrc_"))
        assertTrue(VocalReferenceCalibrator.vocalCalCacheScope(tr).startsWith("v2230_vocalcal_"))
    }

    @Test
    fun twoIconPlacesUseNewBluePurpleSpectrumIcon() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        // 第一处：桌面/系统图标 = 新 mipmap ic_launcher
        val appInfo = ctx.packageManager.getApplicationInfo(ctx.packageName, 0)
        assertEquals("Manifest 桌面图标应为新图标", R.mipmap.ic_launcher, appInfo.icon)
        assertTrue(R.drawable.app_icon != 0)
        // 第二处：首页左上角 42dp 标志为 ImageView 且引用 app_icon
        val root = LayoutInflater.from(ctx).inflate(R.layout.activity_main, null, false)
        fun findLogo(v: View): ImageView? {
            if (v is ImageView && v.layoutParams.width > 0 && v.layoutParams.width == (42 * ctx.resources.displayMetrics.density).toInt()) return v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) findLogo(v.getChildAt(i))?.let { return it }
            return null
        }
        assertNotNull("首页顶栏左上角应换成新版 ImageView 图标，不再是 LD 文字", findLogo(root))
    }

    @Test
    fun homeCardHasMiniPreviewBinderWithCompactLyricsInsideClippedFrame() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = LayoutInflater.from(ctx).inflate(R.layout.activity_main, null, false) as FrameLayout
        val card = root.findViewById<FrameLayout>(R.id.cardNowPlaying)
        assertNotNull(card)
        val mq = card.findViewById<View>(R.id.tvHomeMarquee)
        val binder = com.ld.ktv.ui.MiniPlayerBinder.attach(card, mq)
        binder.bind()
        assertTrue(binder.lyricViewForTest().compactCardMode)
        assertTrue(binder.contentFrameForTest().clipToOutline)
        assertTrue(card.indexOfChild(binder.contentFrameForTest()) == 0)
        binder.unbind()
    }
}
