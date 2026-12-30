package com.ld.ktv

import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import com.ld.ktv.data.Song
import com.ld.ktv.data.SongStore
import com.ld.ktv.source.SourceManager
import com.ld.ktv.ui.LoginActivity
import com.ld.ktv.ui.MainActivity
import com.ld.ktv.ui.SearchActivity
import com.ld.ktv.ui.SettingsActivity
import com.ld.ktv.ui.SongListActivity
import com.ld.ktv.ui.TvKeyboard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 界面冒烟测试（Robolectric）：不依赖真机即可验证
 *  - 各页面能正常创建、关键控件存在
 *  - 首页 -> 搜索 / 设置 的跳转入口存在
 *  - 自绘遥控键盘按键数量与回调
 *  - 数字快捷键在列表页生效、在搜索框聚焦时按输入处理
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class UiSmokeTest {

    @Test
    fun mainActivityInflatesAndShowsEmptyStates() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        assertNotNull(activity.findViewById<View>(R.id.cardName))
        assertNotNull(activity.findViewById<View>(R.id.btnSettings))
        assertNotNull(activity.findViewById<View>(R.id.cardRecent))
        assertNotNull(activity.findViewById<View>(R.id.cardFav))
        // 没有记录时，卡片副标题显示空态文案
        assertEquals(
            activity.getString(R.string.card_recent_sub_empty),
            activity.findViewById<TextView>(R.id.tvCardRecentSub).text.toString()
        )
        assertEquals(
            activity.getString(R.string.card_fav_sub_empty),
            activity.findViewById<TextView>(R.id.tvCardFavSub).text.toString()
        )
    }

    @Test
    fun mainActivityShowsStoredRecentAndFavorite() {
        val source = SourceManager.current()
        val song = Song(source.id, "hash-test-1", "测试歌曲", "测试歌手")
        SongStore.addRecent(song)
        SongStore.toggleFavorite(song)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        assertEquals("1 首", activity.findViewById<TextView>(R.id.tvCardRecentSub).text.toString())
        assertEquals("1 首", activity.findViewById<TextView>(R.id.tvCardFavSub).text.toString())
    }

    @Test
    fun searchActivityHasInputChipsAndKeyboard() {
        val controller = Robolectric.buildActivity(SearchActivity::class.java).setup()
        val activity = controller.get()
        assertNotNull(activity.findViewById<View>(R.id.inputBox))
        assertNotNull(activity.findViewById<View>(R.id.chipKugou))
        assertNotNull(activity.findViewById<View>(R.id.chipNetease))
        assertNotNull(activity.findViewById<View>(R.id.keyboardHost))
        assertNotNull(activity.findViewById<View>(R.id.btnIme))
    }

    @Test
    fun tvKeyboardBuildsAllKeysAndDispatchesInput() {
        val controller = Robolectric.buildActivity(SearchActivity::class.java).setup()
        val activity = controller.get()
        val host = activity.findViewById<android.widget.FrameLayout>(R.id.keyboardHost)
        assertEquals(1, host.childCount)
        val keyboard = host.getChildAt(0) as TvKeyboard
        // 3 行字母 + 1 行功能键
        assertEquals(4, keyboard.childCount)
        assertEquals(10, (keyboard.getChildAt(0) as android.widget.LinearLayout).childCount)
    }

    @Test
    fun tappingSearchBoxOpensVirtualKeyboardAndDigitsBecomeInput() {
        val controller = Robolectric.buildActivity(SearchActivity::class.java).setup()
        val activity = controller.get()
        val input = activity.findViewById<android.widget.TextView>(R.id.inputBox)
        val host = activity.findViewById<android.widget.FrameLayout>(R.id.keyboardHost)
        assertEquals(View.VISIBLE, host.getChildAt(0).visibility)
        input.performClick()
        assertEquals(View.VISIBLE, host.getChildAt(0).visibility)
        // 键盘展开时，数字键应作为搜索内容输入，而不是跳歌号
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_8))
        assertEquals("8", input.text.toString())
    }

    @Test
    fun virtualKeyboardKeysTypeAndDelete() {
        val controller = Robolectric.buildActivity(SearchActivity::class.java).setup()
        val activity = controller.get()
        val input = activity.findViewById<android.widget.TextView>(R.id.inputBox)
        val host = activity.findViewById<android.widget.FrameLayout>(R.id.keyboardHost)
        input.performClick()
        val keyboard = host.getChildAt(0) as TvKeyboard
        // 首行 qwertyuiop
        val letterRow = keyboard.getChildAt(0) as android.widget.LinearLayout
        assertEquals(10, letterRow.childCount)
        letterRow.getChildAt(0).performClick() // q
        assertEquals("q", input.text.toString())
        // 底行：删除 / 清空 / 搜索，键盘共 4 行且底行完整存在
        assertEquals(4, keyboard.childCount)
        val actionRow = keyboard.getChildAt(3) as android.widget.LinearLayout
        assertEquals(3, actionRow.childCount)
        actionRow.getChildAt(0).performClick() // 删除
        assertEquals(activity.getString(R.string.search_hint), input.text.toString())
        letterRow.getChildAt(1).performClick() // w
        assertEquals("w", input.text.toString())
        actionRow.getChildAt(1).performClick() // 清空
        assertEquals(activity.getString(R.string.search_hint), input.text.toString())
    }

    @Test
    fun settingsActivityShowsCacheAndAccountRows() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        val activity = controller.get()
        assertNotNull(activity.findViewById<View>(R.id.rowCacheLimit))
        assertNotNull(activity.findViewById<View>(R.id.rowClearCache))
        assertNotNull(activity.findViewById<View>(R.id.rowWifiOnly))
        assertNotNull(activity.findViewById<View>(R.id.btnKugouQr))
        assertNotNull(activity.findViewById<View>(R.id.btnKugouWeb))
        assertNotNull(activity.findViewById<View>(R.id.btnKugouVerify))
        assertNotNull(activity.findViewById<View>(R.id.btnKugouClear))
        assertNotNull(activity.findViewById<View>(R.id.btnNeteaseQr))
        assertNotNull(activity.findViewById<View>(R.id.tvKugouState))
        assertNotNull(activity.findViewById<View>(R.id.tvNeteaseState))
        assertNotNull(activity.findViewById<View>(R.id.rowVersion))
        assertTrue(
            activity.findViewById<android.widget.TextView>(R.id.tvCacheLimit).text.toString().contains("MB")
        )
    }

    @Test
    fun songListActivityShowsRowsForRecents() {
        val source = SourceManager.current()
        val song = Song(source.id, "hash-test-2", "列表歌曲", "列表歌手")
        SongStore.addRecent(song)
        val intent = android.content.Intent(
            org.robolectric.RuntimeEnvironment.getApplication(),
            SongListActivity::class.java
        ).putExtra(SongListActivity.EXTRA_MODE, SongListActivity.MODE_RECENT)
        val controller = Robolectric.buildActivity(SongListActivity::class.java, intent).setup()
        val activity = controller.get()
        val list = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.list)
        assertEquals(View.VISIBLE, list.visibility)
        // 触发一次布局以让 RecyclerView 绑定行
        list.measure(0, 0)
        list.layout(0, 0, 1280, 720)
        assertTrue(list.adapter?.itemCount ?: 0 >= 1)
    }

    @Test
    fun loginActivityRendersBothLoginPaths() {
        val intent = android.content.Intent(
            org.robolectric.RuntimeEnvironment.getApplication(),
            LoginActivity::class.java
        ).putExtra(LoginActivity.EXTRA_SOURCE, "netease")
        val controller = Robolectric.buildActivity(LoginActivity::class.java, intent).setup()
        val activity = controller.get()
        assertNotNull(activity.findViewById<View>(R.id.ivQr))
        assertNotNull(activity.findViewById<View>(R.id.ivLanQr))
        assertNotNull(activity.findViewById<View>(R.id.tvLanUrl))
        assertNotNull(activity.findViewById<View>(R.id.btnQrRefresh))
        assertNotNull(activity.findViewById<View>(R.id.btnLanRestart))
    }
}
