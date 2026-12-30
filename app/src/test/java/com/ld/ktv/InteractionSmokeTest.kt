package com.ld.ktv

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.ld.ktv.data.Song
import com.ld.ktv.source.SourceManager
import com.ld.ktv.ui.EndingVideoActivity
import com.ld.ktv.ui.MainActivity
import com.ld.ktv.ui.PlayerActivity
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

/**
 * 关键交互路径冒烟：退出确认弹窗、播放页加载失败停留、结束视频只响应返回键。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class InteractionSmokeTest {

    @Test
    fun backOnHomeShowsBottomSheetConfirm() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.onBackPressed()
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("退出确认应为弹窗", dialog)
        assertTrue(dialog.isShowing)
        // 取消后应用不退出
        dialog.findViewById<TextView>(R.id.btnCancel).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(activity.isFinishing)
    }

    @Test
    fun playerStaysOnPageWhenTrackCannotBeResolved() {
        // 未登录的5sing音源不会返回播放地址，可确定性地走到"加载失败"分支
        SourceManager.setCurrent("fivesing")
        val song = Song("fivesing", "deadbeef", "不存在的歌", "测试歌手")
        val controller = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(
                org.robolectric.RuntimeEnvironment.getApplication(),
                song
            )
        ).setup()
        val activity = controller.get()
        val status = activity.findViewById<TextView>(R.id.tvStatus)

        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val text = status.text.toString()
            if (text.contains("失败") || text.contains("断开")) break
            Thread.sleep(80)
        }
        val text = status.text.toString()
        assertTrue("应提示加载失败，实际：$text", text.contains("失败") || text.contains("断开"))
        assertEquals(View.VISIBLE, status.visibility)
        // 失败后仍停留在播放页，未自动退出
        assertFalse(activity.isFinishing)
        // 失败时控制条不显示，避免误操作
        assertEquals(View.GONE, activity.findViewById<View>(R.id.controlBar).visibility)
    }

    @Test
    fun endingVideoConsumesAllKeysExceptBack() {
        val activity = Robolectric.buildActivity(EndingVideoActivity::class.java).setup().get()
        val consumedUp = activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        val consumedCenter = activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
        val consumedDown = activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue(consumedUp)
        assertTrue(consumedCenter)
        assertTrue(consumedDown)
        assertFalse("播放结束视频时不应退出", activity.isFinishing)
    }

    @Test
    fun homeGridCardsAreFocusable() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val card = activity.findViewById<View>(R.id.cardName)
        assertNotNull(card)
        assertTrue("首页入口卡片必须可获得遥控器焦点", card.isFocusable)
    }
}
