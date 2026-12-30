package com.ld.ktv

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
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
import com.ld.ktv.ui.PlayerActivity
import com.ld.ktv.ui.SearchActivity
import com.ld.ktv.ui.SongListActivity
import com.ld.ktv.ui.TvKeyboard
import com.ld.ktv.util.Prefs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * 第三批验收：搜索结果的"选中直接演唱"与列表页行点击演唱。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class FeatureAcceptance3Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /**
     * 本类走同步异步管线：Async 全局池只有 4 个线程，全量套件里前序测试类
     * （PlayerActivity 等）退出后遗留的真实网络任务会把本类搜索任务饿死在队列里，
     * 导致搜索结果永远为 0。同步执行与本类要验证的 UI 流程无关，确定性优先。
     */
    @org.junit.Before
    fun useDirectAsync() {
        com.ld.ktv.net.Async.directForTest = true
    }

    @org.junit.After
    fun resetGlobalTestFlags() {
        com.ld.ktv.net.Async.directForTest = false
    }

    private class FixedSource(private val results: List<Song>) : MusicSource {
        override val id = "fivesing"
        override val label = "5sing"
        override fun cookie(): String? = null
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> = results
        override fun lyric(song: Song): Lyric? = null
        override fun coverUrl(song: Song): String? = null
        override fun original(song: Song): Track? = null
        override fun accompaniment(song: Song): Track? = null
        override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
        override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(QrState.WAITING)
    }

    private fun layoutList(list: RecyclerView) {
        list.measure(
            View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)
        )
        list.layout(0, 0, 1280, 720)
    }

    @Test
    fun searchResultClickStartsPlayerWithThatSong() {
        Prefs.init(context)
        SourceManager.init(context)
        SourceManager.register(
            FixedSource(listOf(Song("fivesing", "srch-1", "搜索命中", "歌手甲", durationMs = 200_000)))
        )
        SourceManager.setCurrent("fivesing")

        val activity = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        activity.findViewById<View>(R.id.inputBox).performClick()

        val list = activity.findViewById<RecyclerView>(R.id.resultList)
        val deadline = System.currentTimeMillis() + 12_000
        // 云端 Robolectric 时序抖动兜底：键盘/搜索回调偶发晚到，超时后重敲一次按键再等，
        // 直到搜索结果恰好 1 条（默认页会先加载热门列表 12 条，提前退出会撞上它）
        var lastClickAt = 0L
        while (System.currentTimeMillis() < deadline && (list.adapter?.itemCount ?: 0) != 1) {
            val keyboard = (activity.findViewById<View>(R.id.keyboardHost) as android.widget.FrameLayout)
                .getChildAt(0) as? TvKeyboard
            if (keyboard != null && System.currentTimeMillis() - lastClickAt > 2_500) {
                lastClickAt = System.currentTimeMillis()
                (keyboard.getChildAt(0) as LinearLayout).getChildAt(0).performClick() // 输入字符
                // 直接点「搜索」动作键（第 4 行第 3 键）：onSearch 立即触发搜索，
                // 不依赖 320ms 防抖时钟在 Robolectric 假时钟下是否推进
                (keyboard.getChildAt(3) as LinearLayout).getChildAt(2).performClick()
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            Thread.sleep(50)
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
        assertEquals(1, list.adapter?.itemCount)
        layoutList(list)

        val holder = list.findViewHolderForAdapterPosition(0)
        assertNotNull("搜索结果应有可见行", holder)
        holder!!.itemView.performClick()

        val intent = shadowOf(activity).nextStartedActivity
        assertEquals(PlayerActivity::class.java.name, intent?.component?.className)
        val json = JSONObject(intent?.getStringExtra("song_json") ?: "{}")
        assertEquals("srch-1", json.getString("id"))
        assertEquals("搜索命中", json.getString("name"))
    }

    @Test
    fun listRowClickStartsPlayerWithThatSong() {
        Prefs.init(context)
        SourceManager.init(context)
        SourceManager.setCurrent("fivesing")
        val song = Song("fivesing", "list-1", "列表点播", "歌手乙", durationMs = 210_000)
        SongStore.clearRecents("fivesing")
        SongStore.addRecent(song)

        val intent = android.content.Intent(context, SongListActivity::class.java)
            .putExtra(SongListActivity.EXTRA_MODE, SongListActivity.MODE_RECENT)
        val activity = Robolectric.buildActivity(SongListActivity::class.java, intent).setup().get()
        val list = activity.findViewById<RecyclerView>(R.id.list)
        layoutList(list)

        val holder = list.findViewHolderForAdapterPosition(0)
        assertNotNull(holder)
        holder!!.itemView.performClick()

        val next = shadowOf(activity).nextStartedActivity
        assertEquals(PlayerActivity::class.java.name, next?.component?.className)
        val json = JSONObject(next?.getStringExtra("song_json") ?: "{}")
        assertEquals("list-1", json.getString("id"))
    }

    @Test
    fun homeRecentCardShowsCountOfStoredSongs() {
        Prefs.init(context)
        SourceManager.init(context)
        SourceManager.setCurrent("fivesing")
        SongStore.clearRecents("fivesing")
        repeat(6) { SongStore.addRecent(Song("fivesing", "h$it", "首页$it", "歌手")) }
        val activity = Robolectric.buildActivity(com.ld.ktv.ui.MainActivity::class.java).setup().get()
        val sub = activity.findViewById<android.widget.TextView>(com.ld.ktv.R.id.tvCardRecentSub)
        assertEquals("6 首", sub.text.toString())
    }
}
