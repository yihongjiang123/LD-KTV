package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.data.Song
import com.ld.ktv.play.MiniPlaybackService
import com.ld.ktv.play.MiniPlayerEngine
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.ui.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ExitStopsAudio229Test {
    private fun writeLocalWav(): File {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val f = File(ctx.cacheDir, "exit_stop_${System.nanoTime()}.wav")
        val sr = 44100
        val sec = 3
        val dataLen = sr * sec * 2
        val bytes = ByteArray(44 + dataLen)
        fun putStr(off: Int, s: String) { for (i in s.indices) bytes[off + i] = s[i].code.toByte() }
        putStr(0, "RIFF")
        val total = dataLen + 36
        bytes[4] = total.toByte(); bytes[5] = (total shr 8).toByte(); bytes[6] = (total shr 16).toByte(); bytes[7] = (total shr 24).toByte()
        putStr(8, "WAVEfmt ")
        bytes[16] = 16
        bytes[20] = 1; bytes[22] = 1
        bytes[24] = sr.toByte(); bytes[25] = (sr shr 8).toByte(); bytes[26] = (sr shr 16).toByte(); bytes[27] = (sr shr 24).toByte()
        bytes[28] = (sr * 2).toByte(); bytes[29] = ((sr * 2) shr 8).toByte()
        bytes[32] = 2; bytes[34] = 16
        putStr(36, "data")
        bytes[40] = (dataLen and 255).toByte(); bytes[41] = ((dataLen shr 8) and 255).toByte()
        bytes[42] = ((dataLen shr 16) and 255).toByte(); bytes[43] = ((dataLen shr 24) and 255).toByte()
        for (i in 0 until dataLen step 2) {
            val s = (kotlin.math.sin(2 * Math.PI * 330 * i / sr / 2.0) * 9000).toInt()
            bytes[44 + i] = s.toByte()
            if (45 + i < bytes.size) bytes[45 + i] = (s shr 8).toByte()
        }
        f.writeBytes(bytes)
        return f
    }

    @Test
    fun mainActivityCompleteExitStopsMiniPlayerAndResetsHub() {
        PlaybackHub.reset()
        PlaybackHub.clearQueue()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val wav = writeLocalWav()
        val song = Song("kugou", "exit-song-1", "退出测试", "歌手")
        val tr = Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, sourceId = "kugou")
        try {
            MiniPlayerEngine.startFromPlayerSnapshot(ctx, song, tr, 0L, true, true, emptyList(), null, 0)
            assertTrue(MiniPlayerEngine.isActive)

            val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            val m = act.javaClass.getDeclaredMethod("exitAppCompletely").apply { isAccessible = true }
            m.invoke(act)
            shadowOf(android.os.Looper.getMainLooper()).idle()

            assertFalse("确认退出软件后后台小窗播放器必须停止释放", MiniPlayerEngine.isActive)
            assertNull("退出软件后不应残留播放中枢宿主", PlaybackHub.host)
            assertTrue(act.isFinishing)
        } finally {
            MiniPlayerEngine.stopForFullPlayer()
            PlaybackHub.reset()
            wav.delete()
        }
    }

    @Test
    fun serviceDestroyAndTaskRemovedAlsoStopPlayback() {
        PlaybackHub.reset()
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val wav = writeLocalWav()
        val song = Song("kugou", "exit-song-2", "服务销毁测试", "歌手")
        val tr = Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, sourceId = "kugou")
        try {
            MiniPlayerEngine.startFromPlayerSnapshot(ctx, song, tr, 0L, true, true, emptyList(), null, 0)
            assertTrue(MiniPlayerEngine.isActive)
            val svc = Robolectric.buildService(MiniPlaybackService::class.java).create().get()
            svc.onTaskRemoved(android.content.Intent("dummy"))
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertFalse("任务被移除时服务必须停掉后台续播", MiniPlayerEngine.isActive)
            svc.onDestroy()
            assertFalse(MiniPlayerEngine.isActive)
        } finally {
            MiniPlayerEngine.stopForFullPlayer()
            PlaybackHub.reset()
            wav.delete()
        }
    }

    @Test
    fun appManifestDeclaresStopWithTaskForMiniPlaybackService() {
        val ctx = RuntimeEnvironment.getApplication()
        val info = ctx.packageManager.getServiceInfo(
            android.content.ComponentName(ctx, MiniPlaybackService::class.java), 0
        )
        assertTrue("MiniPlaybackService 必须配置 stopWithTask=true", info.flags and android.content.pm.ServiceInfo.FLAG_STOP_WITH_TASK != 0)
    }
}
