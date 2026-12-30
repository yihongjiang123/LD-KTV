package com.ld.ktv

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.data.Song
import com.ld.ktv.ui.EndingVideoActivity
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

/**
 * 播放链路验收：正常结束后跳内置视频、内置视频全屏/原声/无限循环/只响应返回键。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class PlaybackFlowTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun normalEndStartsBuiltInVideoAndLeavesPlayer() {
        val song = Song("fivesing", "end-1", "结束测试", "歌手")
        val activity = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(context, song)
        ).setup().get()

        activity.startEndingVideo()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()

        val next = shadowOf(activity).nextStartedActivity
        assertNotNull("正常结束应打开内置视频页", next)
        assertEquals(EndingVideoActivity::class.java.name, next.component?.className)
        assertTrue("播放页应退出，返回时回到进入前的页面", activity.isFinishing)
    }

    @Test
    fun endingVideoIsFullscreenMutedByThemeAndLoopsWithSound() {
        val activity = Robolectric.buildActivity(EndingVideoActivity::class.java).setup().get()
        // 全屏：主题 windowFullscreen
        val flags = activity.window.attributes.flags
        assertTrue(
            "结束视频应全屏",
            (flags and WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0
        )
        val player = activity.player
        assertNotNull("结束视频播放器应已创建", player)
        // 原声 + 无限循环
        assertEquals(1f, player!!.volume, 0.0001f)
        assertEquals(Player.REPEAT_MODE_ONE, player.repeatMode)
        // 媒体项指向打包进 APK 的本地资源
        assertEquals(1, player.mediaItemCount)
        assertTrue(
            player.getMediaItemAt(0).localConfiguration?.uri.toString()
                ?.contains("ending_video.mp4") == true
        )
    }

    @Test
    fun endingVideoSwallowsEveryKeyExceptBack() {
        val activity = Robolectric.buildActivity(EndingVideoActivity::class.java).setup().get()
        val blocked = listOf(
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_A
        )
        blocked.forEach { code ->
            assertTrue(
                "按键 $code 应被吞掉",
                activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            )
        }
        // 返回键必须仍然有效：Activity 收到 BACK 后会走 onBackPressed 结束视频
        assertFalse(activity.isFinishing)
        // 遥控器按键是 DOWN + UP 一对；返回键的退出动作在 UP 时触发
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        assertTrue("返回键应能退出视频", activity.isFinishing)
    }

    @Test
    fun endingVideoPausesWhenBackgroundedAndReleasesOnDestroy() {
        val controller = Robolectric.buildActivity(EndingVideoActivity::class.java).setup()
        val activity = controller.get()
        val player = activity.player
        assertNotNull(player)
        controller.pause()
        assertFalse(player!!.isPlaying)
        controller.destroy()
        assertEquals(null, activity.player)
    }

    @Test
    fun backDuringPlaybackConfirmsThenExitsWithoutVideo() {
        val song = Song("fivesing", "back-1", "中途返回", "歌手")
        val activity = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(context, song)
        ).setup().get()

        val ready = activity.javaClass.declaredMethods.first { it.name == "showReady" }
        ready.isAccessible = true
        ready.invoke(activity)

        org.robolectric.shadows.ShadowDialog.reset()
        activity.onBackPressed()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()

        // 2.2.24 新契约：返回不弹确认选项直接退出播放页，且不跳内置结束视频
        org.junit.Assert.assertNull("播放页返回不应再弹任何确认选项", org.robolectric.shadows.ShadowDialog.getLatestDialog())
        assertTrue(activity.isFinishing)
        org.junit.Assert.assertNull(
            "退出播放页不应播放内置结束视频",
            shadowOf(activity).nextStartedActivity
        )
        com.ld.ktv.play.MiniPlayerEngine.stopForFullPlayer()
    }

    @Test
    fun playerPageHidesControlBarBeforeTrackIsReady() {
        val song = Song("fivesing", "prep-1", "准备中", "歌手")
        val activity = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(context, song)
        ).setup().get()
        // 进入即尝试加载，未就绪时控制条不应出现
        val bar = activity.findViewById<View>(R.id.controlBar)
        assertEquals(View.GONE, bar.visibility)
        // 无账号时控制条不会出现，页面上给出状态提示
        assertNotNull(activity.findViewById<View>(R.id.tvStatus))
    }

    @Test
    fun downKeyMovesFocusIntoControlBarWhenVisible() {
        val song = Song("fivesing", "prep-2", "控制条", "歌手")
        val activity = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(context, song)
        ).setup().get()
        // 手动显示控制条，模拟 STATE_READY 后的状态
        activity.findViewById<View>(R.id.controlBar).visibility = View.VISIBLE
        activity.findViewById<View>(R.id.playerRoot).requestFocus()
        val consumed = activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        assertTrue("方向下键应被控制条接管", consumed)
    }
}
