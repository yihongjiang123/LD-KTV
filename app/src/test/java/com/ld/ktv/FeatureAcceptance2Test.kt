package com.ld.ktv

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.data.Song
import com.ld.ktv.data.SongStore
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.source.QrState
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.ui.MainActivity
import com.ld.ktv.ui.PlayerActivity
import com.ld.ktv.ui.SearchActivity
import com.ld.ktv.ui.SongListActivity
import com.ld.ktv.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

/**
 * 第二批功能验收：音源切换与"只查当前音源"、播放页各控件（升降调边界、音量、收藏）、
 * 进入播放页写最近演唱、退出确认"确定"分支、页面返回。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class FeatureAcceptance2Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** 可观测的假音源：记录搜索次数，返回固定结果。 */
    private class SpySource(
        override val id: String,
        override val label: String,
        private val results: List<Song>
    ) : MusicSource {
        var searchCalls = 0
        var lastKeyword: String? = null
        override fun cookie(): String? = null
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> {
            searchCalls++
            lastKeyword = keyword
            return results
        }
        override fun lyric(song: Song): Lyric? = null
        override fun coverUrl(song: Song): String? = null
        override fun original(song: Song): Track? = null
        override fun accompaniment(song: Song): Track? = null
        override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
        override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(QrState.WAITING)
    }

    // ---------- 1. 音源切换：记住上次 + 首页徽标 ----------

    @Test
    fun sourceChipSwitchesPersistentlyAndBadgeFollows() {
        Prefs.init(context)
        SourceManager.init(context)
        SourceManager.setCurrent("fivesing")

        val search = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        search.findViewById<View>(R.id.chipNetease).performClick()
        assertEquals("netease", Prefs.currentSource())
        assertEquals("netease", SourceManager.current().id)

        search.findViewById<View>(R.id.chipKugou).performClick()
        assertEquals("kugou", Prefs.currentSource())

        val home = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertEquals(
            SourceManager.get("kugou").label,
            home.findViewById<TextView>(R.id.sourceBadge).text.toString()
        )
    }

    // ---------- 2. 搜索只查当前音源（不聚合） ----------

    @Test
    fun searchOnlyQueriesCurrentSource() {
        Prefs.init(context)
        SourceManager.init(context)
        val kugouSpy = SpySource("kugou", "酷狗", listOf(Song("kugou", "k1", "酷狗结果", "歌手")))
        val neteaseSpy = SpySource("netease", "网易云", listOf(Song("netease", "n1", "网易云结果", "歌手")))
        SourceManager.register(kugouSpy)
        SourceManager.register(neteaseSpy)
        SourceManager.setCurrent("kugou")

        val activity = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        // 用自绘键盘输入一个字母触发搜索
        activity.findViewById<View>(R.id.inputBox).performClick()
        val keyboard = (activity.findViewById<View>(R.id.keyboardHost) as android.widget.FrameLayout)
            .getChildAt(0) as com.ld.ktv.ui.TvKeyboard
        ((keyboard.getChildAt(0)) as android.widget.LinearLayout).getChildAt(0).performClick() // 字母 q

        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && kugouSpy.searchCalls == 0) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            Thread.sleep(50)
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertEquals("应只搜当前音源一次", 1, kugouSpy.searchCalls)
        assertEquals(0, neteaseSpy.searchCalls)
        assertEquals("q", kugouSpy.lastKeyword)
    }

    // ---------- 3. 播放页：升降调 ±12 边界 ----------

    @Test
    fun pitchKeysClampToPlusMinusTwelve() {
        val song = Song("fivesing", "pitch-1", "升降调", "歌手")
        val activity = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(context, song)
        ).setup().get()
        val keyLabel = activity.findViewById<TextView>(R.id.tvKey)
        assertEquals("0", keyLabel.text.toString())

        val up = activity.findViewById<View>(R.id.btnKeyUp)
        val down = activity.findViewById<View>(R.id.btnKeyDown)
        repeat(13) { up.performClick() }
        assertEquals("+12", keyLabel.text.toString())
        up.performClick()
        assertEquals("上限不应被突破", "+12", keyLabel.text.toString())

        repeat(24) { down.performClick() }
        assertEquals("-12", keyLabel.text.toString())
        down.performClick()
        assertEquals("下限不应被突破", "-12", keyLabel.text.toString())
    }

    // ---------- 4. 播放页：音量滑块写入播放器 ----------

    @Test
    fun volumeSliderDrivesPlayerVolume() {
        val song = Song("fivesing", "vol-1", "音量", "歌手")
        val activity = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(context, song)
        ).setup().get()
        val bar = activity.findViewById<SeekBar>(R.id.volumeBar)
        bar.progress = 35
        val playerField = PlayerActivity::class.java.getDeclaredField("player")
        playerField.isAccessible = true
        val player = playerField.get(activity) as androidx.media3.exoplayer.ExoPlayer
        assertEquals(0.35f, player.volume, 0.01f)
        bar.progress = 100
        assertEquals(1f, player.volume, 0.01f)
    }

    // ---------- 5. 播放页：顶部跑马灯（1.7.3 起收藏/缓存按钮已移除，改为欢迎跑马灯） ----------

    @Test
    fun playerMarqueeShowsWelcomeAndSongName() {
        val song = Song("fivesing", "fav-p1", "收藏播放页", "歌手")
        val activity = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(context, song)
        ).setup().get()
        val marquee = activity.findViewById<TextView>(R.id.tvMarquee)
        val text = marquee.text.toString()
        assertTrue("跑马灯要带欢迎语", text.contains("欢迎来到 LD KTV"))
        assertTrue("跑马灯要带歌名", text.contains("收藏播放页"))
        assertTrue("跑马灯要带下一首占位", text.contains("下一首"))
        // 顶部信息条不再显示歌手/平台/缓存字样
        val player = activity.findViewById<View>(R.id.playerRoot)
        assertNotNull(player)
    }

    // ---------- 6. 进入播放页即写入最近演唱 ----------

    @Test
    fun openingPlayerRecordsRecentImmediately() {
        SourceManager.init(context)
        SongStore.clearRecents("fivesing")
        val song = Song("fivesing", "recent-1", "最近记录", "歌手")
        Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(context, song)
        ).setup()
        val recents = SongStore.recents("fivesing")
        assertTrue(recents.any { it.id == "recent-1" })
    }

    // ---------- 7. 退出确认的"确定"分支 ----------

    @Test
    fun exitConfirmOkFinishesApp() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.onBackPressed()
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        dialog.findViewById<TextView>(R.id.btnConfirm).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(activity.isFinishing)
    }

    // ---------- 8. 普通页面返回 ----------

    @Test
    fun backFromSearchAndListJustFinishes() {
        val search = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        search.onBackPressed()
        assertTrue(search.isFinishing)

        val intent = android.content.Intent(context, SongListActivity::class.java)
            .putExtra(SongListActivity.EXTRA_MODE, SongListActivity.MODE_FAVORITE)
        val list = Robolectric.buildActivity(SongListActivity::class.java, intent).setup().get()
        list.onBackPressed()
        assertTrue(list.isFinishing)
    }
}
