package com.ld.ktv

import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.data.Song
import com.ld.ktv.source.Artist
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.SourceManager
import com.ld.ktv.ui.ArtistActivity
import com.ld.ktv.ui.BaseActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 分类栏：OK 键立即触发选中且只触发一次、选中态与纯焦点态区分、歌手分类真实筛选结果。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CategoryRealFilterTest {

    @After
    fun tearDown() {
        SourceManager.init(ApplicationProvider.getApplicationContext())
    }

    @Test
    fun buttonAOrcenterKeyTriggersClickOnceOnFocusedCategoryItem() {
        val controller = Robolectric.buildActivity(BaseActivity::class.java).setup()
        val activity = controller.get()
        val box = android.widget.LinearLayout(activity)
        val btn = TextView(activity).apply {
            text = "分类项"
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
        }
        box.addView(btn)
        activity.setContentView(box)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val reqOk = btn.requestFocus()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        println("DEBUG_FOCUS reqOk=$reqOk currentFocus=${activity.currentFocus} isShown=${btn.isShown} clickable=${btn.isClickable} touchMode=${activity.window.decorView.isInTouchMode}")
        var clicks = 0
        btn.setOnClickListener { clicks++ }

        // 杂牌盒 BUTTON_A 键码 OK
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_A))
        assertEquals("BUTTON_A 按下应触发一次 click 且不重复", 1, clicks)

        // 标准 DPAD_CENTER 同样只触发一次
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals(2, clicks)
    }

    private class ArtistStub(
        val byCat: (Int, Int) -> List<Artist>
    ) : MusicSource {
        override val id: String = "netease"
        override val label: String = "stub-ne"
        override fun cookie(): String? = null
        override fun isLoggedIn(): Boolean = true
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> = emptyList()
        override fun original(song: Song) = null
        override fun accompaniment(song: Song) = null
        override fun lyric(song: Song) = null
        override fun coverUrl(song: Song): String? = null
        override fun qrCreate(): com.ld.ktv.source.QrHandle = throw IllegalStateException("stub")
        override fun qrPoll(handle: com.ld.ktv.source.QrHandle): com.ld.ktv.source.QrPollResult = throw IllegalStateException("stub")
        override fun artists(page: Int): List<Artist> = byCat(0, page)
        override fun artistsByCategory(categoryIndex: Int, page: Int): List<Artist> = byCat(categoryIndex, page)
    }

    @Test
    fun artistCategoryClickFiltersResultsForEveryTabNotJustAll() {
        val catsRequested = mutableListOf<Int>()
        SourceManager.register(ArtistStub { cat, _ ->
            catsRequested.add(cat)
            listOf(
                Artist("a$cat", when (cat) {
                    1 -> "华语男甲"
                    2 -> "华语女乙"
                    3 -> "欧美丙"
                    4 -> "日韩丁"
                    5 -> "五月天组合"
                    else -> "全部戊"
                }, "")
            )
        })
        val controller = Robolectric.buildActivity(ArtistActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        Thread.sleep(150L)
        shadowOf(android.os.Looper.getMainLooper()).idle()

        val content = activity.findViewById<View>(R.id.shellContent)
        val tabRow = content.findViewById<LinearLayout>(R.id.tabRow)
        assertEquals(6, tabRow.childCount)

        for (i in 1..5) {
            val pill = tabRow.getChildAt(i) as TextView
            pill.performClick()
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(120L)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue("点击第 $i 个分类胶囊后应标记为选中态", pill.isSelected)
            assertEquals("选中后 activeTab 应立即更新", i, activity.getPrivateField("activeTab"))
        }
        assertTrue("所有非“全部”分类都必须真实调用分类筛选接口，不能只弹不可用", catsRequested.containsAll(listOf(1, 2, 3, 4, 5)))
    }

    private fun Any.getPrivateField(name: String): Any? {
        var c: Class<*>? = this.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(this)
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return null
    }
}
