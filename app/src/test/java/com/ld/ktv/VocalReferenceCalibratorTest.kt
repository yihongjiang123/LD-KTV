package com.ld.ktv

import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.player.AccompanimentAudioAligner
import com.ld.ktv.player.LyricAudioAligner
import com.ld.ktv.player.VocalReferenceAligner
import com.ld.ktv.player.VocalReferenceCalibrator
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.math.sin

/** 2.2.23 开原唱再关作为一次校准：时间映射、歌词跟原唱轴、慢拉快快拉回闭环。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VocalReferenceCalibratorTest {

    @Test
    fun timeMapConvertsBetweenOriginalAndAccompanimentPositions() {
        // 伴奏同一音乐事件比原唱晚 520ms（例如片头前导多 0.52s）→ t_acc = t_orig + 520
        val map = VocalReferenceCalibrator.TimeMap.constant(520L)
        assertEquals(60_520L, map.origToAcc(60_000L))
        assertEquals(60_000L, map.accToOrig(60_520L))
        assertEquals(520L, map.offsetAtOrig(123_456L))
        // 若按旧逻辑原样毫秒跳转，伴奏会落在 60000 比原唱音乐位置慢 520ms；映射后正好到 60520
        assertTrue("原样跳 60000 比目标慢", 60_000L < map.origToAcc(60_000L))
    }

    @Test
    fun catchUpSlowSpeedsUpFastPullsBackAndNearZeroRestoresNormal() {
        val expected = 60_000L
        // 伴奏慢 500ms → 拉快一点（1.0 < speed <= 1.14）
        val slow = VocalReferenceCalibrator.catchUpActionForLag(expected, expected - 500L)
        assertTrue(slow is VocalReferenceCalibrator.CatchUpAction.Speed)
        val slowSpeed = (slow as VocalReferenceCalibrator.CatchUpAction.Speed).speed
        assertTrue("慢 0.5s 应拉快一点而非猛冲 speed=$slowSpeed", slowSpeed in 1.10f..1.14f)
        // 伴奏快（超前）500ms → 直接拉回去一点（seek 回期望位置）
        val fast = VocalReferenceCalibrator.catchUpActionForLag(expected, expected + 500L)
        assertEquals(VocalReferenceCalibrator.CatchUpAction.Seek(expected), fast)
        // 轻微超前 70ms → 轻缓减速拉回，不硬 seek 产生卡顿
        val slightFast = VocalReferenceCalibrator.catchUpActionForLag(expected, expected + 70L)
        assertEquals(VocalReferenceCalibrator.CatchUpAction.Speed(0.95f), slightFast)
        // 误差在 45ms 内 → 恢复常速
        assertEquals(VocalReferenceCalibrator.CatchUpAction.HoldNormal, VocalReferenceCalibrator.catchUpActionForLag(expected, expected + 40L))
        // 异常大落后 >3s → 直接对齐而非长时间变速
        assertEquals(VocalReferenceCalibrator.CatchUpAction.Seek(expected), VocalReferenceCalibrator.catchUpActionForLag(expected, expected - 4_000L))
    }

    @Test
    fun trackerIntegratesRealPlaybackSpeedAndConvergesWhenAudioCatchesUp() {
        val tracker = VocalReferenceCalibrator.CatchUpTracker(10_000L)
        var now = 1_000L
        // 首拍建立时钟 + 250ms 宽限
        assertNull(tracker.onTick(now, true, 9_600L))
        now += 300L
        // 宽限后仍慢 400ms → 给出拉快速度
        val a1 = tracker.onTick(now, true, 9_600L)
        assertTrue(a1 is VocalReferenceCalibrator.CatchUpAction.Speed)
        val boost = (a1 as VocalReferenceCalibrator.CatchUpAction.Speed).speed
        assertTrue(boost > 1.05f)

        // 闭环模拟：原唱参考轴按墙钟 1.0x 前进，伴奏按播放器真实倍速前进；拉快后偏差应逐步收敛并恢复 1.0x
        var actual = 9_600.0
        var curSpeed = boost
        var loops = 0
        while (!tracker.finished && loops < 120) {
            val dt = 120L
            now += dt
            actual += dt * curSpeed
            val act = tracker.onTick(now, true, actual.toLong())
            when (act) {
                is VocalReferenceCalibrator.CatchUpAction.Speed -> curSpeed = act.speed
                is VocalReferenceCalibrator.CatchUpAction.HoldNormal -> curSpeed = 1.0f
                is VocalReferenceCalibrator.CatchUpAction.Seek -> {
                    actual = act.targetMs.toDouble()
                    curSpeed = 1.0f
                }
                null -> Unit
            }
            loops++
        }
        assertTrue("追赶应在限定拍数内收敛到 1.0x 完成 finished=${tracker.finished}", tracker.finished)
        assertEquals(1.0f, curSpeed)
        assertTrue("收敛时伴奏位置残差应在阈值内 actual=${actual.toLong()} expected=${tracker.expectedAccMs.toLong()}",
            abs(tracker.expectedAccMs - actual) <= VocalReferenceCalibrator.TOLERANCE_MS)
    }

    @Test
    fun trackerFreezesExpectedWhilePausedOrBuffering() {
        val tracker = VocalReferenceCalibrator.CatchUpTracker(50_000L)
        var now = 10_000L
        tracker.onTick(now, true, 50_000L)
        now += 1_000L
        tracker.onTick(now, false, 50_000L)
        now += 3_000L // 暂停/缓冲 3 秒
        tracker.onTick(now, true, 50_000L) // 恢复播放首拍
        // 恢复后 300ms 内播放器按常速也前进了约 300ms，到宽限期后位置应基本贴合
        val act = tracker.onTick(now + 300L, true, 50_300L)
        assertEquals(VocalReferenceCalibrator.CatchUpAction.HoldNormal, act)
    }

    @Test
    fun lyricMappingShiftsWholeCurveUniformlyAndKeepsWordIntervals() {
        val lyric = Lyric(listOf(
            LyricLine(13_000L, "第一句", 15_000L, longArrayOf((13_000L shl 32) or 0L, (14_000L shl 32) or 500L, (15_000L shl 32) or 1000L)),
            LyricLine(20_000L, "第二句", 22_000L, longArrayOf((20_000L shl 32) or 0L, (21_500L shl 32) or 1000L))
        ))
        val map = VocalReferenceCalibrator.TimeMap.constant(520L)
        val out = VocalReferenceCalibrator.mapOrigLyricToAccomp(lyric, map, anchorOrigMs = 60_000L)
        assertEquals(13_520L, out.lines[0].timeMs)
        assertEquals(15_520L, out.lines[0].endMs)
        assertEquals(20_520L, out.lines[1].timeMs)
        val c0 = out.lines[0].krcCurve!!
        assertEquals(13_520L, c0[0] ushr 32)
        assertEquals(14_520L, c0[1] ushr 32)
        assertEquals("逐字间隔不变", 1_000L, (c0[1] ushr 32) - (c0[0] ushr 32))
        assertEquals(500, (c0[1] and 0xFFFFFFFFL).toInt())
    }

    @Test
    fun alignGatesRejectLowConfidenceAndAcceptGoodFit() {
        val bad = LyricAudioAligner.AlignResult(500.0, 1.0, supportRatio = 0.3, fitMadMs = 500.0, madMs = 500.0, meanCosine = 0.05, inlierCount = 2, evaluatedCount = 10)
        assertNull(VocalReferenceCalibrator.timeMapFromAlign(bad))
        val good = LyricAudioAligner.AlignResult(480.0, 1.0002, supportRatio = 0.9, fitMadMs = 25.0, madMs = 25.0, meanCosine = 0.35, inlierCount = 11, evaluatedCount = 12)
        val map = VocalReferenceCalibrator.timeMapFromAlign(good)
        assertNotNull(map)
        assertEquals(480L, map!!.offsetAtOrig(0L))
    }

    @Test
    fun chromaAlignmentRecoversFiveHundredMsOffsetOnSyntheticChordAudio() {
        // 纯 JVM 合成 90s 多和弦音频：伴奏相对原唱晚 520ms（t_acc = t_orig + 520 → 原唱片段出现在伴奏 t+520 处）
        val sr = LyricAudioAligner.TARGET_SR
        val sec = 90
        val orig = FloatArray(sr * sec)
        val chords = arrayOf(
            intArrayOf(261, 329, 392), intArrayOf(220, 261, 329),
            intArrayOf(174, 220, 261), intArrayOf(196, 246, 392)
        )
        for (i in orig.indices) {
            val t = i.toDouble() / sr
            val chord = chords[(t.toInt() / 2) % chords.size]
            val beatEnv = if (t % 0.5 < 0.08) 1.0 else 0.35
            var v = 0.0
            for (f in chord) v += sin(2.0 * Math.PI * f * t) * 0.12
            orig[i] = (v * beatEnv).toFloat()
        }
        val shiftSamples = (0.52 * sr).toInt()
        val acc = FloatArray(sr * sec)
        for (i in shiftSamples until acc.size) acc[i] = orig[i - shiftSamples]

        val of = LyricAudioAligner.extractFeatures(orig, sr)!!
        val af = LyricAudioAligner.extractFeatures(acc, sr)!!
        val res = LyricAudioAligner.align(of, af, loLagS = -5.0, hiLagS = 5.0, windowCount = 10, windowDurS = 20.0)
        val map = VocalReferenceCalibrator.timeMapFromAlign(res)
        assertNotNull("合成音频色度映射应通过置信门槛 res=$res", map)
        assertTrue("测得伴奏相对原唱偏移应接近 +520ms got=${map!!.interceptMs}", abs(map.interceptMs - 520.0) < 60.0)
    }

    @Test
    fun mapCacheAndLyricScopeRoundTripAndIsolatePerTrack() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val t1 = Track("https://example.com/a.m4a", TrackKind.PLATFORM_ACCOMP, sourceId = "fivesing",
            lyricHint = null)
        val map = VocalReferenceCalibrator.TimeMap(1.0, 530.0)
        VocalReferenceAligner.writeCachedMap(ctx, t1, map)
        val read = VocalReferenceAligner.readCachedMap(ctx, t1)
        assertNotNull(read)
        assertEquals(530L, read!!.interceptMs.toLong())

        assertNotEquals(AccompanimentAudioAligner.alignedCacheScope(t1), VocalReferenceCalibrator.vocalCalCacheScope(t1))
        assertTrue(VocalReferenceCalibrator.isBoundToAccompAxis("vocal_cal_cache"))
        assertTrue(VocalReferenceCalibrator.isBoundToAccompAxis("kugou_hash_lrc:abcd"))
        assertFalse(VocalReferenceCalibrator.isBoundToAccompAxis("kugou_lrc"))
    }
}
