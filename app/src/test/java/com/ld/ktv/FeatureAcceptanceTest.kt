package com.ld.ktv

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.data.SongStore
import com.ld.ktv.player.LyricsView
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.SourceManager
import com.ld.ktv.ui.LoginActivity
import com.ld.ktv.ui.MainActivity
import com.ld.ktv.ui.SearchActivity
import com.ld.ktv.ui.SettingsActivity
import com.ld.ktv.ui.SongListActivity
import com.ld.ktv.ui.SongRowAdapter
import com.ld.ktv.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * 功能验收（不涉及登录的部分）：页面跳转、设置项生效、数字快捷键作用范围、
 * 歌词视图渲染、列表行格式、空状态、权限收敛、内置视频资源。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class FeatureAcceptanceTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    // ---------- 1. 首页入口跳转 ----------

    @Test
    fun homeEntriesNavigateToRightScreens() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()

        activity.findViewById<View>(R.id.cardName).performClick()
        assertEquals(
            SearchActivity::class.java.name,
            shadowOf(activity).nextStartedActivity?.component?.className
        )

        activity.findViewById<View>(R.id.btnSettings).performClick()
        assertEquals(
            SettingsActivity::class.java.name,
            shadowOf(activity).nextStartedActivity?.component?.className
        )

        activity.findViewById<View>(R.id.cardRecent).performClick()
        val recentIntent = shadowOf(activity).nextStartedActivity
        assertEquals(SongListActivity::class.java.name, recentIntent?.component?.className)
        assertEquals(
            SongListActivity.MODE_RECENT,
            recentIntent?.getStringExtra(SongListActivity.EXTRA_MODE)
        )

        activity.findViewById<View>(R.id.cardFav).performClick()
        val favIntent = shadowOf(activity).nextStartedActivity
        assertEquals(SongListActivity::class.java.name, favIntent?.component?.className)
        assertEquals(
            SongListActivity.MODE_FAVORITE,
            favIntent?.getStringExtra(SongListActivity.EXTRA_MODE)
        )
    }

    // ---------- 2. 设置项生效 ----------

    @Test
    fun cacheLimitRowCyclesAndPersists() {
        Prefs.init(context)
        Prefs.setCacheLimitMb(500)
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val label = activity.findViewById<TextView>(R.id.tvCacheLimit)
        assertEquals("500 MB", label.text.toString())

        activity.findViewById<View>(R.id.rowCacheLimit).performClick()
        assertEquals(1024, Prefs.cacheLimitMb())
        assertEquals("1 GB", label.text.toString())

        activity.findViewById<View>(R.id.rowCacheLimit).performClick()
        assertEquals(2048, Prefs.cacheLimitMb())
        assertEquals("2 GB", label.text.toString())
        Prefs.setCacheLimitMb(500)
    }

    @Test
    fun wifiOnlyRowTogglesAndPersists() {
        Prefs.init(context)
        Prefs.setWifiOnlyCache(true)
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val label = activity.findViewById<TextView>(R.id.tvWifiOnly)
        assertEquals("开启", label.text.toString())

        activity.findViewById<View>(R.id.rowWifiOnly).performClick()
        assertFalse(Prefs.wifiOnlyCache())
        assertEquals("关闭", label.text.toString())

        activity.findViewById<View>(R.id.rowWifiOnly).performClick()
        assertTrue(Prefs.wifiOnlyCache())
        assertEquals("开启", label.text.toString())
    }

    @Test
    fun clearCacheRowAsksThenReallyClears() {
        CacheManager.init(context)
        CacheManager.writeLyric(Song("netease", "clear-1", "清理", "歌手"), "[00:01.00]x")
        assertTrue(CacheManager.totalSize() > 0)

        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        activity.findViewById<View>(R.id.rowClearCache).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("清理缓存应弹底部抽屉确认", dialog)
        dialog.findViewById<TextView>(R.id.btnConfirm).performClick()

        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && CacheManager.totalSize() > 0) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(30)
        }
        assertEquals(0L, CacheManager.totalSize())
    }

    @Test
    fun cookieRowsOpenLoginWithRightSource() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        activity.findViewById<View>(R.id.btnKugouWeb).performClick()
        var intent: Intent? = shadowOf(activity).nextStartedActivity
        assertEquals(LoginActivity::class.java.name, intent?.component?.className)
        assertEquals("kugou", intent?.getStringExtra(LoginActivity.EXTRA_SOURCE))

        activity.findViewById<View>(R.id.btnNeteaseWeb).performClick()
        intent = shadowOf(activity).nextStartedActivity
        assertEquals("netease", intent?.getStringExtra(LoginActivity.EXTRA_SOURCE))
    }

    // ---------- 3. 数字快捷键作用范围 ----------

    @Test
    fun digitsJumpOnlyInListScreens() {
        val song = Song(SourceManager.current().id, "num-1", "数字", "歌手")
        SongStore.addRecent(song)
        val listIntent = Intent(context, SongListActivity::class.java)
            .putExtra(SongListActivity.EXTRA_MODE, SongListActivity.MODE_RECENT)
        val list = Robolectric.buildActivity(SongListActivity::class.java, listIntent).setup().get()
        assertTrue(
            "列表页的数字键应被当作跳号消费",
            list.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_1))
        )

        val home = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertFalse(
            "首页不应响应数字跳号",
            home.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_1))
        )
    }

    // ---------- 4. 列表行格式 ----------

    @Test
    fun songRowShowsNameAndSinger() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val adapter = SongRowAdapter(onPlay = {})
        val parent = FrameLayout(activity)
        val holder = adapter.onCreateViewHolder(parent, 0)
        adapter.submit(listOf(Song("netease", "row-1", "夜空中最亮的星", "逃跑计划")))
        adapter.onBindViewHolder(holder, 0)

        assertEquals("夜空中最亮的星", holder.itemView.findViewById<TextView>(R.id.tvTitle).text.toString())
        assertEquals("逃跑计划", holder.itemView.findViewById<TextView>(R.id.tvSinger).text.toString())
    }

    // ---------- 5. 空状态 ----------

    @Test
    fun emptyStatesUseHintText() {
        val search = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        Thread.sleep(300)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        // 歌名页默认从网易云拉热门歌；离线/加载未完成时显示加载提示，拉空后回落到提示语
        val marqueeHint = search.findViewById<TextView>(R.id.emptyText).text.toString()
        assert(marqueeHint == "输入关键词开始搜索" || marqueeHint == "热门歌曲加载中…") {
            "空状态提示不符：$marqueeHint"
        }

        SongStore.clearRecents(SourceManager.current().id)
        val listIntent = Intent(context, SongListActivity::class.java)
            .putExtra(SongListActivity.EXTRA_MODE, SongListActivity.MODE_RECENT)
        val list = Robolectric.buildActivity(SongListActivity::class.java, listIntent).setup().get()
        assertEquals(
            context.getString(R.string.empty_recent),
            list.findViewById<TextView>(R.id.emptyText).text.toString()
        )
        assertEquals(View.VISIBLE, list.findViewById<View>(R.id.emptyState).visibility)
    }

    // ---------- 6. 歌词视图 ----------

    @Test
    fun lyricsAdvanceWithPlaybackTimeAndDrawDoesNotCrash() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val view = LyricsView(activity)
        view.setLyric(
            Lyric(
                listOf(
                    LyricLine(1_000, "第一句歌词"),
                    LyricLine(6_000, "第二句歌词"),
                    LyricLine(11_000, "第三句歌词")
                )
            )
        )
        val width = 1280
        val height = 720
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)

        // 播放时间 → 当前歌词行 的映射
        assertEquals(-1, currentLineIndex(view, 500L))
        assertEquals(0, currentLineIndex(view, 1_000L))
        assertEquals(0, currentLineIndex(view, 5_999L))
        assertEquals(1, currentLineIndex(view, 6_000L))
        assertEquals(2, currentLineIndex(view, 99_000L))

        // 全局偏移（默认 0）叠加在音频进度上，不改写时间数组：负偏移延后亮句，正偏移提前亮句
        view.globalOffsetMs = -500
        assertEquals(-1, currentLineIndex(view, 1_000L))
        view.globalOffsetMs = 500
        assertEquals(0, currentLineIndex(view, 1_000L))
        view.globalOffsetMs = 0

        // 绘制在任何进度下都不应抛异常（含未到第一句、句子之间、最后一句之后）
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(android.graphics.Color.BLACK)
        listOf(0L, 500L, 1_000L, 3_000L, 7_000L, 12_000L).forEach { position ->
            view.updatePosition(position)
            view.draw(canvas)
        }
    }

    private fun currentLineIndex(view: LyricsView, positionMs: Long): Int {
        view.updatePosition(positionMs)
        val field = LyricsView::class.java.getDeclaredField("currentIndex")
        field.isAccessible = true
        return field.getInt(view)
    }

    // ---------- 7. 权限收敛 ----------

    @Test
    fun onlyNetworkPermissionsAreRequested() {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val requested = info.requestedPermissions?.toSet() ?: emptySet()
        assertTrue(requested.contains(android.Manifest.permission.INTERNET))
        assertTrue(requested.contains(android.Manifest.permission.ACCESS_NETWORK_STATE))
        val forbidden = listOf(
            android.Manifest.permission.READ_EXTERNAL_STORAGE,
            android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
            android.Manifest.permission.MANAGE_EXTERNAL_STORAGE,
            android.Manifest.permission.RECORD_AUDIO,
            android.Manifest.permission.READ_MEDIA_AUDIO
        )
        forbidden.forEach {
            assertFalse("不应申请 $it", requested.contains(it))
        }
    }

    // ---------- 8. 内置视频资源 ----------

    @Test
    fun bundledEndingVideoIsRealMp4InAssets() {
        val assets = context.assets
        val names = assets.list("")?.toList() ?: emptyList()
        assertTrue("assets 里应打包结束视频", names.contains("ending_video.mp4"))
        assets.open("ending_video.mp4").use { input ->
            val header = ByteArray(16)
            val read = input.read(header)
            assertEquals(16, read)
            // ISO BMFF: 前 4 字节为 box size，紧接着是 'ftyp'
            assertEquals("ftyp", String(header, 4, 4, Charsets.US_ASCII))
        }
        var length = 0L
        assets.open("ending_video.mp4").use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                length += n
            }
        }
        assertTrue("内置视频应大于 10MB，实际 $length", length > 10L * 1024 * 1024)
    }

    // ---------- 9. 收藏按钮联动列表 ----------

    @Test
    fun favoriteButtonInRowTogglesStore() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val song = Song("netease", "row-fav", "收藏测试", "歌手")
        val adapter = SongRowAdapter(onPlay = {})
        val holder = adapter.onCreateViewHolder(FrameLayout(activity), 0)
        adapter.submit(listOf(song))
        adapter.onBindViewHolder(holder, 0)
        val fav = holder.itemView.findViewById<TextView>(R.id.btnFav)
        assertEquals("收藏", fav.text.toString())
        fav.performClick()
        assertTrue(SongStore.isFavorite(song))
        assertEquals("已收藏", fav.text.toString())
        fav.performClick()
        assertFalse(SongStore.isFavorite(song))
    }
}
