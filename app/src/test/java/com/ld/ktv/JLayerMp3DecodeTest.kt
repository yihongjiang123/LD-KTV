package com.ld.ktv

import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.player.AudioPcmDecoder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** 验证进程内 JLayer MP3 解码与超时截断 MP3 前缀解码（第 4 轮：替代慢速 MediaCodec 乒乓）。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class JLayerMp3DecodeTest {

    @Test
    fun fullMp3DecodesTo12kMonoWithCompleteFlag() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val bytes = javaClass.classLoader!!.getResourceAsStream("test_mp3_tone.mp3")!!.readBytes()
        val f = File(ctx.cacheDir, "jl_full_test.audio").apply { writeBytes(bytes); deleteOnExit() }
        assertTrue(AudioPcmDecoder.looksLikeMp3(f))
        val r = AudioPcmDecoder.decodeMono12k(f, 30)
        assertNotNull(r)
        assertTrue("durMs=${r!!.durationMs}", r.durationMs in 13_500L..16_500L)
        assertTrue(r.isComplete)
        var energy = 0.0
        for (i in 0 until r.pcm.size step 10) energy += r.pcm[i].toDouble() * r.pcm[i].toDouble()
        assertTrue("PCM 能量过低", energy / (r.pcm.size / 10) > 0.002)
        f.delete()
    }

    @Test
    fun truncatedMp3StillDecodesCompletePrefixFrames() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val bytes = javaClass.classLoader!!.getResourceAsStream("test_mp3_tone.mp3")!!.readBytes()
        val cut = (bytes.size * 0.42).toInt()
        val f = File(ctx.cacheDir, "jl_cut_test.audio").apply { writeBytes(bytes.copyOf(cut)); deleteOnExit() }
        assertTrue(AudioPcmDecoder.looksLikeMp3(f))
        val r = AudioPcmDecoder.decodeMono12k(f, 30)
        assertNotNull(r)
        assertTrue("截断前缀解码时长异常 durMs=${r!!.durationMs}", r.durationMs in 3_500L..9_000L)
        f.delete()
    }

    @Test
    fun aacAdtsSyncIsNotMisclassifiedAsMp3() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val aac = File(ctx.cacheDir, "aac_adts.audio")
        aac.writeBytes(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte(), 0, 0, 0, 0, 0, 0) + ByteArray(200))
        assertFalse(AudioPcmDecoder.looksLikeMp3(aac))
        val mp3 = File(ctx.cacheDir, "mp3_hdr.audio")
        mp3.writeBytes(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0, 0, 0, 0, 0, 0, 0) + ByteArray(200))
        assertTrue(AudioPcmDecoder.looksLikeMp3(mp3))
        aac.delete(); mp3.delete()
    }
}
