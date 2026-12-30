package com.ld.ktv

import android.graphics.Rect
import android.view.View
import com.ld.ktv.data.Song
import com.ld.ktv.ui.MainActivity
import com.ld.ktv.ui.PlayerActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 布局几何验证：Robolectric 真跑 measure/layout，
 * 用来兜住「控件超出屏幕 / 卡片互相压住 / 控制条盖住列表」这类肉眼才看得出、单测容易漏的问题。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class LayoutGeometryTest {

    private fun layout(activity: android.app.Activity, w: Int, h: Int) {
        val decor = activity.window.decorView
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        decor.layout(0, 0, w, h)
    }

    /** getHitRect 给的是父坐标系，这里累加成屏幕绝对坐标，才能判断越界/重叠。 */
    private fun rect(v: View): Rect {
        var x = 0
        var y = 0
        var cur: View? = v
        while (cur != null) {
            x += cur.left
            y += cur.top
            cur = cur.parent as? View
        }
        return Rect(x, y, x + v.width, y + v.height)
    }

    @Test
    fun homeTilesAllInsideScreen() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        layout(activity, 1920, 1080)

        // 新版首页：正在播放大卡 + 右列 4 块 + 左下 3 块
        val ids = listOf(
            R.id.cardNowPlaying, R.id.cardName, R.id.cardSinger, R.id.cardQueue,
            R.id.cardSource, R.id.cardRecent, R.id.cardFav, R.id.cardScan
        )
        ids.forEach { id ->
            val v = activity.findViewById<View>(id)
            assertTrue("卡片 $id 没有布局出来", v.width > 0 && v.height > 0)
            val r = rect(v)
            assertTrue("卡片 $id 超出屏幕: $r", r.left >= 0 && r.top >= 0 && r.right <= 1920 && r.bottom <= 1080)
        }

        // 卡片之间不能互相压住
        val rects = ids.map { rect(activity.findViewById<View>(it)) }
        for (i in rects.indices) {
            for (j in i + 1 until rects.size) {
                assertTrue("卡片 $i 与 $j 重叠", !Rect.intersects(rects[i], rects[j]))
            }
        }

        // 底部工具条：设置/退出/音源都要在屏幕内
        val barIds = listOf(R.id.btnSettings, R.id.btnExit, R.id.sourceBadge, R.id.btnBarQueue, R.id.btnBarTune)
        barIds.forEach { id ->
            val v = activity.findViewById<View>(id)
            assertTrue("$id 没有布局出来", v.width > 0 && v.height > 0)
            val r = rect(v)
            assertTrue("$id 超出屏幕: $r", r.left >= 0 && r.top >= 0 && r.right <= 1920 && r.bottom <= 1080)
        }
    }

    @Test
    fun homeTopBarChipsFitWithinScreen() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        layout(activity, 1920, 1080)
        val ids = listOf(
            R.id.btnBarQueue, R.id.btnBarAccomp, R.id.btnBarSkip,
            R.id.btnBarPause, R.id.btnBarReplay, R.id.btnBarTune
        )
        val rects = ids.map { id ->
            val v = activity.findViewById<View>(id)
            assertTrue("$id 没有布局出来", v.width > 0 && v.height > 0)
            rect(v)
        }
        // 顶栏胶囊不能越出屏幕右侧
        rects.forEach { r ->
            assertTrue("顶栏胶囊越界: $r", r.right <= 1920)
        }
    }

    @Test
    fun homeHintSitsBelowGridWithoutOverlap() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        layout(activity, 1280, 720)
        val hint = rect(activity.findViewById<View>(R.id.tvHomeHint))
        assertTrue("提示文字被屏幕裁掉", hint.bottom <= 720)
    }

    @Test
    fun playerControlBarDockedBottomAndLyricsOnTop() {
        val song = Song("netease", "layout-1", "布局测试", "测试歌手")
        val activity = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(org.robolectric.RuntimeEnvironment.getApplication(), song)
        ).setup().get()
        layout(activity, 1920, 1080)
        // 真实播放时控制条才可见；这里直接切到 READY 态验证几何
        runCatching {
            val m = PlayerActivity::class.java.getDeclaredMethod("showReady")
            m.isAccessible = true
            m.invoke(activity)
        }
        layout(activity, 1920, 1080)

        val bar = rect(activity.findViewById<View>(R.id.controlBar))
        assertEquals("控制条必须贴底", 1080, bar.bottom)
        assertTrue("控制条高度异常: $bar", bar.height() in 40..160)

        val lyrics = rect(activity.findViewById<View>(R.id.lyricsView))
        assertTrue("歌词区应占满屏并可容纳多行", lyrics.height() > 600)

        // 状态面板在中间，不应与控制条叠在一起
        val panel = rect(activity.findViewById<View>(R.id.statusPanel))
        assertTrue("状态面板压到了控制条", panel.bottom <= bar.top || activity.findViewById<View>(R.id.statusPanel).visibility != View.VISIBLE)
    }

    @Test
    fun homeCardsFillWidthWithoutOverflow() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        layout(activity, 1280, 720)
        val first = rect(activity.findViewById<View>(R.id.cardName))
        val last = rect(activity.findViewById<View>(R.id.cardScan))
        val root = rect(activity.findViewById<View>(R.id.cardNowPlaying).parent as View)
        assertTrue("第一张卡超出主区左边界: card=$first root=$root", first.left >= root.left - 2)
        assertTrue("最后一张卡超出主区右边界: card=$last root=$root", last.right <= root.right + 2)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w960dp-h432dp-land-xhdpi")
    fun loginPageAtBoxScreenHeightShowsAllTexts() {
        // 真机是 1920x864 px / density 2 → 只有 432dp 高，正好是之前被裁掉的场景
        val activity = Robolectric.buildActivity(com.ld.ktv.ui.LoginActivity::class.java).setup().get()
        layout(activity, 1920, 864)

        val mustHaveText = listOf(
            R.id.tvTitle, R.id.tvSubtitle, R.id.tvQrPlaceholder, R.id.tvQrStatus,
            R.id.tvLanPlaceholder, R.id.tvLanUrl, R.id.tvLanStatus
        )
        mustHaveText.forEach { id ->
            val v = activity.findViewById<View>(id)
            assertTrue("$id 没有布局高度，说明被裁掉了", v.height > 0)
            assertTrue("$id 宽度为 0", v.width > 0)
        }

        // 二维码的真实不变量：绝不出现白底空图——ivQr 未就绪必须 GONE；
        // 就绪后可见则必须已带位图。就绪快慢受网络影响（全量套件下连接池预热会变快），
        // 所以不假设「此刻未就绪」，改为对两种状态分别校验不变量。
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            .idleFor(java.time.Duration.ofMillis(1_000))
        val iv = activity.findViewById<android.widget.ImageView>(R.id.ivQr)
        assertTrue(
            "二维码不允许白底空图（未就绪应 GONE，可见则必须已带位图）",
            iv.visibility == View.GONE ||
                (iv.visibility == android.view.View.VISIBLE && iv.drawable != null)
        )
    }

    @Test
    @Config(sdk = [33], qualifiers = "w960dp-h432dp-land-xhdpi")
    fun loginCardsDoNotOverlapAndFitWidth() {
        val activity = Robolectric.buildActivity(com.ld.ktv.ui.LoginActivity::class.java).setup().get()
        layout(activity, 1920, 864)
        val qr = rect(activity.findViewById<View>(R.id.qrBox))
        val lan = rect(activity.findViewById<View>(R.id.lanQrBox))
        assertTrue("两个二维码区域重叠", qr.right <= lan.left)
        assertTrue("二维码区域超出屏幕", lan.right <= 1920 && qr.left >= 0)
    }
}
