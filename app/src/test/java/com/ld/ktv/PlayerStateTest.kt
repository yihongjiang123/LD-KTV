package com.ld.ktv

import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.data.Song
import com.ld.ktv.net.HttpError
import com.ld.ktv.play.PlaybackError
import com.ld.ktv.play.PlaybackErrors
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.source.SourceManager
import com.ld.ktv.ui.PlayerActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 播放页四态互斥：loading / error / no-lyrics / normal 不能叠字。
 * 这里直接用反射驱动私有状态切换，不依赖网络。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class PlayerStateTest {

    private var controller: org.robolectric.android.controller.ActivityController<PlayerActivity>? = null

    @org.junit.Before
    fun resetHub() {
        PlaybackHub.reset()
    }

    @After
    fun detach() {
        // 必须销毁，否则异步加载会在别的测试里继续往中枢写状态
        controller?.pause()?.stop()?.destroy()
        controller = null
        PlaybackHub.reset()
    }

    private fun newPlayer(): PlayerActivity {
        val song = Song("fivesing", "state-1", "状态测试", "歌手")
        val c = Robolectric.buildActivity(
            PlayerActivity::class.java,
            PlayerActivity.intentOf(ApplicationProvider.getApplicationContext(), song)
        ).setup()
        controller = c
        return c.get()
    }

    private fun invoke(activity: PlayerActivity, name: String, vararg args: Any?) {
        val method = activity.javaClass.declaredMethods
            .first { it.name == name && it.parameterCount == args.size }
        method.isAccessible = true
        method.invoke(activity, *args)
    }

    @Test
    fun loadingStateKeepsLyricsVisibleAndHidesControlBar() {
        val activity = newPlayer()
        invoke(activity, "showLoading", "正在准备伴奏…")

        val lyrics = activity.findViewById<View>(R.id.lyricsView)
        val status = activity.findViewById<View>(R.id.statusPanel)
        val control = activity.findViewById<View>(R.id.controlBar)
        val detail = activity.findViewById<View>(R.id.tvStatusDetail)
        val actions = activity.findViewById<View>(R.id.statusActions)

        assertEquals("三路同启同屏：加载态歌词层保持可见，与 MV/伴奏同步呈现", View.VISIBLE, lyrics.visibility)
        assertEquals(View.VISIBLE, status.visibility)
        assertEquals(View.GONE, control.visibility)
        assertEquals("加载态不显示错误详情", View.GONE, detail.visibility)
        assertEquals("加载态不显示失败操作", View.GONE, actions.visibility)
        assertEquals(
            "正在准备伴奏…",
            activity.findViewById<TextView>(R.id.tvStatus).text.toString()
        )
    }

    @Test
    fun errorStateShowsDetailAndActionsWithoutLyrics() {
        val activity = newPlayer()
        val error = PlaybackError.NOT_LOGGED_IN
        invoke(activity, "fail", error, null)

        val lyrics = activity.findViewById<View>(R.id.lyricsView)
        val status = activity.findViewById<View>(R.id.statusPanel)
        val control = activity.findViewById<View>(R.id.controlBar)
        val detail = activity.findViewById<View>(R.id.tvStatusDetail)
        val actions = activity.findViewById<View>(R.id.statusActions)
        val login = activity.findViewById<View>(R.id.btnLogin)
        val bubble = activity.findViewById<View>(R.id.welcomeBubble)
        val queuePanel = activity.findViewById<View>(R.id.queuePanel)

        assertEquals(View.INVISIBLE, lyrics.visibility)
        assertEquals(View.VISIBLE, status.visibility)
        assertEquals(View.GONE, control.visibility)
        assertEquals(View.VISIBLE, detail.visibility)
        assertEquals(View.VISIBLE, actions.visibility)
        assertEquals("未登录/失效要引导登录", View.VISIBLE, login.visibility)
        assertEquals("失败态不显示开场气泡", View.GONE, bubble.visibility)
        assertEquals("失败态不显示待唱队列浮层", View.GONE, queuePanel.visibility)
        assertEquals(error.title, activity.findViewById<TextView>(R.id.tvStatus).text.toString())
        assertEquals(error.detail, activity.findViewById<TextView>(R.id.tvStatusDetail).text.toString())

        // 失败也要同步到中枢，网页端能看到原因
        assertEquals(PlaybackHub.Phase.ERROR, PlaybackHub.state.phase)
        assertNotNull(PlaybackHub.state.error)
        assertTrue(PlaybackHub.state.error!!.needLogin)
    }

    @Test
    fun readyStateShowsLyricsAndControlBarOnly() {
        val activity = newPlayer()
        invoke(activity, "showReady")

        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.lyricsView).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.controlBar).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.statusPanel).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.tvMarquee).visibility)
    }

    @Test
    fun errorKindsAreDistinct() {
        SourceManager.get("netease").clearLogin()

        val notLogged = PlaybackErrors.classify(true, "netease", HttpError(401))
        val offline = PlaybackErrors.classify(false, "netease", null)
        val risk = PlaybackErrors.classify(true, "netease", HttpError(429))
        val serverError = PlaybackErrors.classify(true, "netease", HttpError(503))
        val parse = PlaybackErrors.classify(true, "netease", IllegalStateException("no url"))

        assertEquals(PlaybackError.NOT_LOGGED_IN, notLogged)
        assertTrue(notLogged.title.contains("登录"))
        assertEquals(PlaybackError.NETWORK, offline)
        assertEquals(PlaybackError.RISK_CONTROL, risk)
        assertEquals(PlaybackError.RISK_CONTROL, serverError)
        assertEquals(PlaybackError.PARSE_FAILED, parse)

        val titles = listOf(notLogged, offline, risk, parse).map { it.title }
        assertEquals("四类失败提示必须各自不同", titles.size, titles.toSet().size)

        assertFalse("网络/风控/解析失败不该引导登录", risk.needLogin || parse.needLogin || offline.needLogin)
    }
}
