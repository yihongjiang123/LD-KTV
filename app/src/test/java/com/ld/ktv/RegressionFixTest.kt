package com.ld.ktv

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.player.LyricsView
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.source.QrState
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.ui.BottomSheets
import com.ld.ktv.ui.PlayerActivity
import com.ld.ktv.ui.SearchActivity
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
import java.io.File
import java.time.Duration

/**
 * 针对开发过程中定位到的 5 个真实缺陷的回归测试。
 * 每个用例对应一个缺陷：若缺陷被重新引入，这里必须失败。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class RegressionFixTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class StubSource(
        override val id: String,
        override val label: String,
        private val results: List<Song>
    ) : MusicSource {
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

    // ---------- 缺陷 1：CacheManager 未初始化导致进播放页崩 ----------
    // 修复点：KtvApp.onCreate 调用 CacheManager.init(this)。若漏掉，totalSize/readLyric 会抛
    // UninitializedPropertyAccessException，播放页读歌词缓存即崩。

    @Test
    fun cacheManagerIsInitializedOnAppStartAndPlayerReadsCachedLyric() {
        // 不手动调用 CacheManager.init：走 KtvApp.onCreate 的真实路径
        CacheManager.totalSize() // 未初始化会抛 UninitializedPropertyAccessException

        val song = Song("fivesing", "reg-cache-1", "缓存歌词", "歌手")
        CacheManager.writeLyric(song, "[00:01.00]第一句\n[00:05.50]第二句\n")
        assertEquals(
            "[00:01.00]第一句\n[00:05.50]第二句\n",
            CacheManager.readLyric(song)
        )

        val activity = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(context, song)
        ).setup().get()

        val view = activity.findViewById<LyricsView>(R.id.lyricsView)
        val field = LyricsView::class.java.getDeclaredField("lyric")
        field.isAccessible = true
        val lyric = field.get(view) as Lyric
        assertFalse("播放页应读到缓存歌词而不是崩溃", lyric.isEmpty)
        assertEquals(2, lyric.lines.size)
        assertEquals("第一句", lyric.lines[0].text)
    }

    // ---------- 缺陷 2：BottomSheets.confirm 参数顺序错位 ----------
    // 修复点：onConfirm 必须放在最后一个参数，尾随 lambda 才绑到确认而非取消。

    @Test
    fun confirmSheetTrailingLambdaBindsToConfirmNotCancel() {
        var confirmed = 0
        var cancelled = 0

        // 关键：尾随 lambda 写法，正是这里曾绑到 onCancel
        BottomSheets.confirm(context, "退出", "确定退出吗？") { confirmed++ }
        var dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        assertTrue(dialog.isShowing)
        dialog.findViewById<TextView>(R.id.btnConfirm).performClick()
        assertEquals("尾随 lambda 必须绑定到确认分支", 1, confirmed)
        assertEquals(0, cancelled)

        // 取消按钮走 onCancel
        BottomSheets.confirm(context, "退出", "确定退出吗？", onCancel = { cancelled++ }, onConfirm = { confirmed++ })
        dialog = ShadowDialog.getLatestDialog()
        dialog.findViewById<TextView>(R.id.btnCancel).performClick()
        assertEquals(1, cancelled)
        assertEquals("取消不应触发确认", 1, confirmed)

        // 返回键取消（setOnCancelListener）也应走 onCancel
        BottomSheets.confirm(context, "退出", "确定退出吗？", onCancel = { cancelled++ }, onConfirm = { confirmed++ })
        dialog = ShadowDialog.getLatestDialog()
        dialog.cancel()
        // OnCancelListener 通过 Handler 派发，需要驱动主线程循环
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, cancelled)
        assertEquals(1, confirmed)
    }

    // ---------- 缺陷 3：搜索结果返回时抢焦点 ----------
    // 修复点：结果到达后不主动 requestFocus，否则用户正在输入就被踢到列表。

    @Test
    fun searchResultsDoNotStealFocusFromInputBox() {
        Prefs.init(context)
        SourceManager.init(context)
        SourceManager.register(StubSource("fivesing", "5sing", listOf(Song("fivesing", "k1", "结果一", "歌手"))))
        SourceManager.setCurrent("fivesing")

        val activity = Robolectric.buildActivity(SearchActivity::class.java).setup().get()
        val inputBox = activity.findViewById<View>(R.id.inputBox)
        inputBox.performClick() // 展开键盘并获得焦点

        val keyboard = (activity.findViewById<View>(R.id.keyboardHost) as android.widget.FrameLayout)
            .getChildAt(0) as com.ld.ktv.ui.TvKeyboard
        ((keyboard.getChildAt(0)) as android.widget.LinearLayout).getChildAt(0).performClick()

        val deadline = System.currentTimeMillis() + 15_000
        val list = activity.findViewById<View>(R.id.resultList)
        while (System.currentTimeMillis() < deadline && list.visibility != View.VISIBLE) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            Thread.sleep(50)
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))

        assertEquals("搜索结果应已展示", View.VISIBLE, list.visibility)
        assertFalse("结果列表不应抢焦点", list.hasFocus())
        val focused = activity.currentFocus
        assertFalse(
            "焦点不应落在结果行上（当前焦点：${focused?.javaClass?.simpleName}）",
            focused != null && isDescendantOf(focused, list)
        )
    }

    private fun isDescendantOf(child: View, parent: View): Boolean {
        var p: android.view.ViewParent? = child.parent
        while (p is View) {
            if (p === parent) return true
            p = (p as View).getParent()
        }
        return false
    }

    // ---------- 缺陷 4：Handler.hasCallbacks 是 API 29+，minSdk 24 会崩 ----------
    // 修复点：改用自维护的 ticking 布尔状态。这里同时做字节码级静态检查，
    // 防止有人再把 hasCallbacks 写回去。

    @Test
    fun playerNeverCallsApi29HasCallbacks() {
        val bytes = PlayerActivity::class.java
            .getResourceAsStream("PlayerActivity.class")
            ?.readBytes()
            ?: error("读不到 PlayerActivity.class")
        val text = String(bytes, Charsets.ISO_8859_1)
        assertFalse(
            "PlayerActivity 不得调用 Handler.hasCallbacks（API 29+，minSdk 24 会 NoSuchMethodError）",
            text.contains("hasCallbacks")
        )

        val tickingField = PlayerActivity::class.java.getDeclaredField("ticking")
        assertEquals("滚动状态应为布尔字段", Boolean::class.javaPrimitiveType, tickingField.type)

        // 进入/离开播放页不应因 ticker 状态而抛异常
        val song = Song("fivesing", "reg-tick-1", "状态机", "歌手")
        val controller = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(context, song)
        ).setup()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        controller.pause().stop().destroy()
    }

    // ---------- 缺陷 5：shape drawable 缺 xmlns:android ----------
    // 修复点：所有 drawable XML 根节点必须声明 android 命名空间，否则
    // mergeDebugResources 报 AttributePrefixUnbound。

    @Test
    fun everyDrawableXmlDeclaresAndroidNamespace() {
        val dir = File("src/main/res/drawable")
        assertTrue("drawable 目录应存在：${dir.absolutePath}", dir.isDirectory)
        val files = dir.listFiles { f -> f.name.endsWith(".xml") }?.toList().orEmpty()
        assertTrue("应至少有一个 drawable xml", files.isNotEmpty())
        files.forEach { f ->
            val head = f.readText().take(600)
            assertTrue(
                "${f.name} 的根节点缺少 xmlns:android，会导致资源编译失败",
                head.contains("xmlns:android=\"http://schemas.android.com/apk/res/android\"")
            )
        }
    }
}
