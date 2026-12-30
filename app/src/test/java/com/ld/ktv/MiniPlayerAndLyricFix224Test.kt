package com.ld.ktv

import android.app.Activity
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.data.Song
import com.ld.ktv.play.MiniPlayerEngine
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.player.LyricAudioAligner
import com.ld.ktv.player.VocalReferenceCalibrator
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.ui.EndingVideoActivity
import com.ld.ktv.ui.MarqueeTextView
import com.ld.ktv.ui.MiniPlayerBinder
import com.ld.ktv.ui.PlayerActivity
import com.ld.ktv.ui.ShellController
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class MiniPlayerAndLyricFix224Test {

    private fun localWav(): File {
        val pcm = ByteArray(44 + 16_000 * 2)
        "RIFF".toByteArray().copyInto(pcm, 0)
        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).putInt(36 + 16_000 * 2)
        "WAVEfmt ".toByteArray().copyInto(pcm, 8)
        "data".toByteArray().copyInto(pcm, 36)
        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).apply {
            position(16); putInt(16); putShort(1); putShort(1); putInt(8_000); putInt(16_000); putShort(2); putShort(16)
            position(40); putInt(16_000)
        }
        val f = File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "mini_test_${System.nanoTime()}.wav")
        f.writeBytes(pcm)
        return f
    }

    @After
    fun tearDown() {
        MiniPlayerEngine.stopForFullPlayer()
        PlaybackHub.reset()
        ShadowDialog.reset()
    }

    @Test
    fun backOnPlayingPlayerHandsOffToMiniWithoutDialogAndKeepsSong() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val wav = localWav()
        val song = Song("fivesing", "mini-song-1", "后台续播测试歌", "测试歌手")
        val tr = Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, sourceId = "fivesing")
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intentOf(ctx, song)).setup()
        val activity = controller.get()
        try {
            val field = PlayerActivity::class.java.getDeclaredField("currentTrack").apply { isAccessible = true }
            field.set(activity, tr)
            val accField = PlayerActivity::class.java.getDeclaredField("accompanimentMode").apply { isAccessible = true }
            accField.setBoolean(activity, true)
            val playerField = PlayerActivity::class.java.getDeclaredField("player").apply { isAccessible = true }
            val exo = playerField.get(activity) as androidx.media3.exoplayer.ExoPlayer
            exo.setMediaItem(MediaItem.fromUri(Uri.fromFile(wav)))
            exo.prepare()
            exo.playWhenReady = true
            ShadowLooper_runIdle()

            ShadowDialog.reset()
            activity.onBackPressed()
            ShadowLooper_runIdle()

            assertNull("返回不应弹任何确认选项", ShadowDialog.getLatestDialog())
            assertTrue("返回应退出播放页", activity.isFinishing)
            assertNull("退出不播结束视频", shadowOf(activity).nextStartedActivity)
            assertTrue("退出后小播放引擎应接管后台播放", MiniPlayerEngine.isActive)
            assertNotNull("后台仍有 Host", PlaybackHub.host)
            assertTrue("Hub host 不应再是已退出的播放页", PlaybackHub.host !== activity)
            assertEquals("后台歌曲保持同一首", song.id, PlaybackHub.state.song?.id)
            assertEquals(PlaybackHub.Phase.READY, PlaybackHub.state.phase)

            // 从首页小窗/点歌回到完整播放页：新播放页接管后小播放引擎自动停止，不双声叠音
            val c2 = Robolectric.buildActivity(
                PlayerActivity::class.java,
                PlayerActivity.intentOf(ctx, song, 500L, true)
            ).setup()
            try {
                assertFalse("新播放页启动后小播放引擎应停止", MiniPlayerEngine.isActive)
            } finally {
                c2.destroy()
            }
        } finally {
            runCatching { controller.destroy() }
            wav.delete()
        }
    }

    @Test
    fun binderStacksVideoAndLyricBelowMarqueeOnSubpageShell() {
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        act.setContentView(R.layout.shell_subpage)
        ShellController.attach(act, "测试子页")
        val win = act.findViewById<FrameLayout>(R.id.shellMvWindow)
        assertNotNull(win)
        assertTrue("子页面小播放窗可点击回完整播放页", win.isClickable)
        val marquee = act.findViewById<TextView>(R.id.shellStatus)
        val binder = MiniPlayerBinder.attach(win, marquee)
        binder.bind()
        val inner = binder.contentFrameForTest()
        assertEquals("内层裁剪框必须在最底层", 0, win.indexOfChild(inner))
        assertTrue("内层框开启圆角裁剪，画面/歌词不会溢出卡片边框", inner.clipToOutline)
        assertEquals(FrameLayout.LayoutParams.MATCH_PARENT, inner.layoutParams.width)
        assertEquals(FrameLayout.LayoutParams.MATCH_PARENT, inner.layoutParams.height)
        assertTrue(inner.getChildAt(0) is android.view.TextureView)
        assertEquals(inner.getChildAt(1), binder.lyricViewForTest())
        assertEquals("小窗歌词与播放页同一 LyricsView 且按父框 MATCH_PARENT 铺满", binder.lyricViewForTest().layoutParams.width, FrameLayout.LayoutParams.MATCH_PARENT)
        assertEquals(1f, binder.lyricViewForTest().scaleX, 0.001f)
        assertEquals(1f, binder.lyricViewForTest().scaleY, 0.001f)
        assertEquals("跑马灯仍在小窗最顶层不被画面盖住", marquee, win.getChildAt(win.childCount - 1))
        assertTrue("小窗不再额外添加两行纯文字歌词 TextView", (0 until win.childCount).none {
            val v = win.getChildAt(it)
            v is TextView && v !is MarqueeTextView
        })
        binder.unbind()
        assertEquals(View.VISIBLE, marquee.visibility)
    }

    @Test
    fun backgroundMiniQueueEmptySwitchesToPsaOnSongEnd() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        PlaybackHub.reset()
        PlaybackHub.clearQueue()
        val wav = localWav()
        val song = Song("kugou", "mini-psa-1", "播完进公益测试", "歌手")
        val tr = Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, sourceId = "kugou")
        try {
            MiniPlayerEngine.startFromPlayerSnapshot(ctx, song, tr, 0L, true, true, emptyList(), null, 0)
            assertTrue(MiniPlayerEngine.isActive)
            val m = MiniPlayerEngine::class.java.getDeclaredMethod("playNextOrHold").apply { isAccessible = true }
            m.invoke(MiniPlayerEngine)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("后台唱完且无待唱队列应结束小播放引擎", MiniPlayerEngine.isActive)
            val app = ctx as android.app.Application
            val next = shadowOf(app).nextStartedActivity
            assertNotNull("后台唱完应自动打开公益广告页", next)
            assertEquals(EndingVideoActivity::class.java.name, next!!.component?.className)
        } finally {
            wav.delete()
        }
    }

    @Test
    fun lyricPolicyRestoredTo223OfficialKrcAndClampedFirstSound() {
        val ly = Lyric(listOf(
            LyricLine(12_000L, "第一句", 14_000L, longArrayOf((12_000L shl 32) or 0L, (13_500L shl 32) or 1000L)),
            LyricLine(16_000L, "第二句", 18_000L, longArrayOf((16_000L shl 32) or 0L))
        ))
        // 恢复 2.2.23 政策：自动整体平移只走首声差且钳在 ±2s，不再做 ±20s 色度强推或首声不封顶兜底
        val shifted = com.ld.ktv.player.OfficialKrcTimeline.applyGlobalOffset(ly, 4_800L)
        assertEquals(14_000L, shifted.lines[0].timeMs)
        assertEquals(18_000L, shifted.lines[1].timeMs)
        val c = shifted.lines[0].krcCurve!!
        assertEquals(1_500L, (c[1] ushr 32) - (c[0] ushr 32))
        assertTrue(com.ld.ktv.player.VocalReferenceCalibrator.isBoundToAccompAxis("kugou_hash_lrc:abc123"))
        assertFalse(com.ld.ktv.player.VocalReferenceCalibrator.isBoundToAccompAxis("kugou_lrc"))
        val tr = com.ld.ktv.source.Track("https://example.com/a.mp3", com.ld.ktv.source.TrackKind.PLATFORM_ACCOMP)
        assertTrue(com.ld.ktv.player.AccompanimentAudioAligner.alignedCacheScope(tr).startsWith("v2230_offkrc_"))
    }

    @Test
    fun endingPsaMarqueeMatchesPlayerMarqueeWidthAndTopOffset() {
        val act = Robolectric.buildActivity(EndingVideoActivity::class.java).setup().get()
        val root = act.window.decorView as FrameLayout
        fun find(v: android.view.View): MarqueeTextView? {
            if (v is MarqueeTextView) return v
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))?.let { return it }
            return null
        }
        val mq = find(root)!!
        val d = act.resources.displayMetrics.density
        val lp = mq.layoutParams as FrameLayout.LayoutParams
        assertEquals((440 * d).toInt(), lp.width)
        assertEquals((12 * d).toInt(), lp.topMargin)
    }

    private fun ShadowLooper_runIdle() = shadowOf(Looper.getMainLooper()).idle()
}
