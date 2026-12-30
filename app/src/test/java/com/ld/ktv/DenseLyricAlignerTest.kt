package com.ld.ktv

import com.ld.ktv.player.DenseLyricAligner
import com.ld.ktv.player.LyricAudioAligner
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * 2.2.19 稠密整曲 DTW 逐字映射离线单测（纯 JVM，零联网，精确构造真值 G(t)）。
 */
class DenseLyricAlignerTest {

    /** 生成非周期和弦进行 + 伪随机重音瞬态的合成音频，避免周期整数倍假峰干扰互相关。 */
    private fun synthAudio(seconds: Double, seed: Int): FloatArray {
        val sr = 12_000
        val n = (seconds * sr).toInt()
        val rnd = Random(seed)
        val out = FloatArray(n)
        val segSec = 0.85
        val segCount = (seconds / segSec).toInt() + 1
        val chordFreqs = Array(segCount) {
            DoubleArray(3) { 130.0 + rnd.nextDouble() * 760.0 }
        }
        for (i in 0 until n) {
            val t = i / sr.toDouble()
            val seg = (t / segSec).toInt().coerceIn(0, segCount - 1)
            val localT = t - seg * segSec
            val env = if (localT < 0.04) (localT / 0.04).coerceIn(0.05, 1.0) else 1.0
            var v = 0.0
            for (f in chordFreqs[seg]) v += sin(2.0 * PI * f * t)
            out[i] = (v * 0.14 * env).toFloat()
        }
        // 叠加非均匀间隔的打击瞬态，使谱通量起音特征具有唯一性
        var clickAt = 0.25
        while (clickAt < seconds - 0.2) {
            val s0 = (clickAt * sr).toInt()
            val amp = 0.35 + rnd.nextDouble() * 0.4
            for (k in 0 until 260) {
                val decay = kotlin.math.exp(-k / 55.0)
                out[s0 + k] += (sin(2.0 * PI * 220.0 * k / sr) * amp * decay).toFloat()
            }
            clickAt += 0.37 + rnd.nextDouble() * 0.71
        }
        return out
    }

    private class Seg(val t0: Double, val t1: Double, val y0: Double, val y1: Double)

    private fun buildEditedAudio(
        src: FloatArray,
        segs: List<Seg>,
        insSegments: List<Triple<Double, Double, Double>> // (目标起ms, 目标止ms, 源起ms)
    ): FloatArray {
        var maxY = 0.0
        for (s in segs) if (s.y1 > maxY) maxY = s.y1
        val out = FloatArray((maxY * 12.0).toInt() + 2400)
        for (s in segs) {
            val yStart = (s.y0 * 12.0).toInt().coerceAtLeast(0)
            val yEnd = minOf(out.size, (s.y1 * 12.0).toInt())
            val m = (s.y1 - s.y0) / (s.t1 - s.t0)
            for (n in yStart until yEnd) {
                val yMs = n / 12.0
                val tMs = s.t0 + (yMs - s.y0) / m
                val srcF = tMs * 12.0
                val idx = srcF.toInt()
                val frac = (srcF - idx).toFloat()
                if (idx in 0 until src.size - 1) {
                    out[n] = src[idx] * (1f - frac) + src[idx + 1] * frac
                }
            }
        }
        for ((yA, yB, srcAMs) in insSegments) {
            val nStart = (yA * 12.0).toInt()
            val nEnd = (yB * 12.0).toInt()
            for (n in nStart until nEnd) {
                val srcIdx = ((srcAMs + (n - nStart) / 12.0) * 12.0).toInt()
                if (n in out.indices && srcIdx in src.indices) out[n] = src[srcIdx]
            }
        }
        return out
    }

    @Test
    fun denseDtwMapsEveryCurvePointWithinTensOfMsUnderCutsInsertionsAndIntroPad() {
        val srcDurMs = 136_000L
        val orig = synthAudio(srcDurMs / 1000.0, seed = 42)
        // 真值映射：前奏加 3.7s 静音；删 [34s,40.2s) 6.2s；在 76s 处插 4.4s 额外器乐；[96s,130s) 1.008 倍变速
        val segs = listOf(
            Seg(0.0, 34_000.0, 3_700.0, 37_700.0),
            Seg(40_200.0, 76_000.0, 37_700.0, 73_500.0),
            Seg(76_000.0, 96_000.0, 77_900.0, 97_900.0),
            Seg(96_000.0, 130_000.0, 97_900.0, 131_168.0),
            Seg(130_000.0, srcDurMs.toDouble(), 131_168.0, 131_168.0 + (srcDurMs - 130_000L))
        )
        fun g(tMs: Double): Double {
            for (s in segs) if (tMs < s.t1 || s == segs.last()) {
                val f = ((tMs - s.t0) / (s.t1 - s.t0)).coerceIn(0.0, 1.0)
                return s.y0 + f * (s.y1 - s.y0)
            }
            return tMs
        }
        val target = buildEditedAudio(orig, segs, listOf(Triple(73_500.0, 77_900.0, 10_000.0)))
        val fo = LyricAudioAligner.extractFeatures(orig, 12_000)!!
        val fa = LyricAudioAligner.extractFeatures(target, 12_000)!!

        val res = DenseLyricAligner.alignDense(fo, fa)
        assertNotNull(res)
        val r = res!!
        assertTrue("稠密对齐应过置信闸 mad=${r.fitMadMs} supp=${r.supportRatio} cos=${r.meanCosine}", r.isAcceptable())

        val errs = ArrayList<Double>()
        val interiorErrs = ArrayList<Double>()
        var t = 0L
        while (t <= srcDurMs - 1_000L) {
            val err = kotlin.math.abs(r.mapping.mapTime(t).toDouble() - g(t.toDouble()))
            errs.add(err)
            val inTransition = (t in 30_000L..44_000L) || (t in 72_000L..81_000L)
            if (!inTransition && t >= 3_000L) interiorErrs.add(err)
            t += 23L
        }
        errs.sort(); interiorErrs.sort()
        val p50 = interiorErrs[interiorErrs.size / 2]
        val p90 = interiorErrs[(interiorErrs.size * 0.9).toInt()]
        assertTrue("非接缝内部映射 P50 应 <=25ms，实测 ${p50}ms", p50 <= 25.0)
        assertTrue("非接缝内部映射 P90 应 <=60ms，实测 ${p90}ms", p90 <= 60.0)

        // 验证 mapLyric 对 krcCurve 每个点同步变换且保持 permille 不回退
        val baseCurves = ArrayList<Pair<Long, Int>>()
        for (k in 0 until 20) baseCurves.add((5_000L + k * 180L) to (k * 50))
        val packed = com.ld.ktv.source.KugouKrc.packCurve(baseCurves)
        val lyric = Lyric(listOf(LyricLine(5_000L, "测试逐字曲线同步映射歌词", 8_600L, packed)))
        val mapped = LyricAudioAligner.mapLyric(lyric, r.mapping)
        assertEquals(1, mapped.lines.size)
        assertEquals(lyric.lines[0].krcCurve!!.size, mapped.lines[0].krcCurve!!.size)
        var lastT = -1L
        var lastP = -1
        for (cp in mapped.lines[0].krcCurve!!) {
            val ct = cp ushr 32
            val cpPerm = (cp and 0xFFFFFFFFL).toInt()
            assertTrue(ct >= lastT)
            assertTrue(cpPerm >= lastP)
            lastT = ct; lastP = cpPerm
        }
        assertEquals(5_000L, lyric.lines[0].krcCurve!!.first() ushr 32)
    }

    @Test
    fun denseDtwConstantOffsetAndCancellationBehave() {
        val orig = synthAudio(60.0, seed = 99)
        // 伴奏整体多 2.3s 前奏静音 + 正常乐句
        val target = FloatArray(orig.size + 27_600) // +2.3s at 12kHz
        System.arraycopy(orig, 0, target, 27_600, orig.size)
        val fo = LyricAudioAligner.extractFeatures(orig, 12_000)!!
        val fa = LyricAudioAligner.extractFeatures(target, 12_000)!!
        val r = DenseLyricAligner.alignDense(fo, fa)
        assertNotNull(r)
        assertTrue(r!!.isAcceptable())
        val err = kotlin.math.abs(r.mapping.mapTime(25_000L) - 27_300L)
        assertTrue("纯常量偏移 2.3s 映射 25s 误差应 <50ms，实测 err=$err map=${r.mapping.mapTime(25_000L)}", err <= 50L)

        // 立即取消必须返回 null
        assertNull(DenseLyricAligner.alignDense(fo, fa, shouldStop = { true }))
    }
}
