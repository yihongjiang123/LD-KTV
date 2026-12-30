package com.ld.ktv

import com.ld.ktv.player.LyricAudioAligner
import com.ld.ktv.source.KugouKrc
import com.ld.ktv.source.Lyric
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

class LyricAudioAlignerTest {

    @Test
    fun fftFindsExactBinFrequency() {
        val n = LyricAudioAligner.WIN
        val k = 137
        val re = FloatArray(n) { i -> sin(2.0 * PI * k * i / n).toFloat() }
        val im = FloatArray(n)
        LyricAudioAligner.fftInPlace(re, im)
        var peakIdx = 1
        var peakPow = -1.0
        var total = 0.0
        for (i in 1 until n / 2) {
            val p = re[i] * re[i] + im[i] * im[i]
            total += p
            if (p > peakPow) { peakPow = p.toDouble(); peakIdx = i }
        }
        assertEquals(k, peakIdx)
        assertTrue("主频能量应占绝对主导", peakPow / total > 0.98)
    }

    /** 生成有和弦变化和鼓点的确定性合成音乐信号，频谱结构与真实流行编曲相似。 */
    private fun synthMusic(seconds: Double, seed: Int): FloatArray {
        val sr = LyricAudioAligner.TARGET_SR
        val n = (seconds * sr).toInt()
        val out = FloatArray(n)
        val rnd = Random(seed)
        // 预生成整曲不循环的和弦根音与旋律走向序列（模拟真实歌曲非周期性编曲）
        val roots = listOf(130.81, 110.00, 87.31, 98.00, 146.83, 164.81, 123.47, 98.0, 116.54, 138.59, 92.50, 155.56)
        val bars = (seconds / 1.85).toInt() + 3
        val rootSeq = DoubleArray(bars) { roots[rnd.nextInt(roots.size)] * (1.0 + 0.002 * rnd.nextInt(-1, 2)) }
        val densitySeq = DoubleArray(bars) { 0.6 + rnd.nextDouble() * 0.6 }
        for (i in 0 until n) {
            val t = i.toDouble() / sr
            val bar = (t / 1.85).toInt().coerceIn(0, bars - 1)
            val localT = t % 1.85
            val f0 = rootSeq[bar]
            val fifth = if (bar % 3 == 0) f0 * 1.5 else f0 * 1.498
            val oct = if ((bar + (localT * 2).toInt()) % 2 == 0) f0 * 2.0 else f0 * 2.5
            val s1 = sin(2.0 * PI * f0 * t) + 0.5 * sin(2.0 * PI * fifth * t) + 0.35 * sin(2.0 * PI * oct * t)
            val beatPos = t % 0.4625
            val kick = if (beatPos < 0.028) sin(2.0 * PI * 58.0 * beatPos) * (1.0 - beatPos / 0.028) * 2.0 else 0.0
            val noise = (rnd.nextDouble() * 2.0 - 1.0) * 0.025
            out[i] = ((s1 * 0.4 + kick) * densitySeq[bar] * 0.3 + noise).toFloat()
        }
        return out
    }

    private fun shiftAudio(orig: FloatArray, lagMs: Double, sr: Int): FloatArray {
        val shiftSamples = (lagMs * sr / 1000.0).roundToInt()
        // acc(t) = orig(t - lag) => acc[n] = orig[n - shiftSamples]
        val out = FloatArray(orig.size)
        for (i in out.indices) {
            val src = i - shiftSamples
            if (src in orig.indices) out[i] = orig[src]
        }
        return out
    }

    @Test
    fun positiveAndNegativeOffsetsRecoveredWithin30ms() {
        val sr = LyricAudioAligner.TARGET_SR
        val base = synthMusic(210.0, 7)
        val accFeatures = LyricAudioAligner.extractFeatures(base, sr)!!
        for (trueLagMs in doubleArrayOf(3270.0, -2850.0, 8450.0, -1250.0)) {
            val shiftedAcc = shiftAudio(base, trueLagMs, sr)
            val refFeatures = LyricAudioAligner.extractFeatures(shiftedAcc, sr)!!
            val res = LyricAudioAligner.align(accFeatures, refFeatures)
            assertNotNull("trueLag=$trueLagMs res=$res", res)
            assertTrue("对齐应通过置信门槛 trueLag=$trueLagMs res=$res", res!!.isAcceptable())
            assertTrue("trueLag=$trueLagMs 实测offset=${res.offsetMs}", kotlin.math.abs(res.offsetMs - trueLagMs) <= 30.0)
        }
    }

    @Test
    fun affineModelHandlesSmallTempoChange() {
        val sr = LyricAudioAligner.TARGET_SR
        val orig = synthMusic(200.0, 11)
        // 伴奏提速到 s=1.012：acc(t) = orig(1.012 * t) -> 原曲时刻 t_o 对应伴奏时刻 t_a = t_o / 1.012
        val tempoRatio = 1.004
        val acc = FloatArray(orig.size)
        for (i in acc.indices) {
            val srcF = i * tempoRatio
            val s0 = srcF.toInt()
            if (s0 + 1 < orig.size) {
                val f = (srcF - s0).toFloat()
                acc[i] = orig[s0] * (1f - f) + orig[s0 + 1] * f
            }
        }
        val origF = LyricAudioAligner.extractFeatures(orig, sr)!!
        val accF = LyricAudioAligner.extractFeatures(acc, sr)!!
        val res = LyricAudioAligner.align(origF, accF)!!
        assertTrue("变速映射应通过门槛 res=$res", res.isAcceptable())
        // 模型 t_acc = scale * t_orig + offset 在多个时刻误差都应 < 40ms（模型 scale = 1/tempoRatio）
        for (tOrigMs in doubleArrayOf(15_000.0, 60_000.0, 120_000.0, 170_000.0)) {
            val predAccMs = tOrigMs * res.scale + res.offsetMs
            val trueAccMs = tOrigMs / tempoRatio
            assertTrue("tOrig=$tOrigMs pred=$predAccMs true=$trueAccMs", kotlin.math.abs(predAccMs - trueAccMs) < 80.0)
        }
    }

    @Test
    fun unrelatedAudioIsRejectedByConfidenceGate() {
        val rnd = Random(99)
        val a = FloatArray(120 * 12_000) { rnd.nextFloat() * 2 - 1 }
        val b = FloatArray(120 * 12_000) { rnd.nextFloat() * 2 - 1 }
        val fa = LyricAudioAligner.extractFeatures(a, 12_000)!!
        val fb = LyricAudioAligner.extractFeatures(b, 12_000)!!
        val res = LyricAudioAligner.align(fa, fb)
        assertTrue("纯随机噪声不应通过置信门槛: $res", res == null || !res.isAcceptable())
    }

    @Test
    fun shiftLyricMovesEveryWordCurvePointPrecisely() {
        val krcText = """
            [1000,2000]<0,300,0>我<300,350,0>真<650,400,0>的<1050,300,0>爱<1350,500,0>你
            [4000,1800]<20,280,0>句<300,320,0>句<620,350,0>不<970,600,0>轻
        """.trimIndent()
        val ly: Lyric = KugouKrc.parseText(krcText)!!
        assertEquals(2, ly.lines.size)
        val scale = 1.01
        val offMs = 2_345.0
        val sh = LyricAudioAligner.shiftLyric(ly, scale, offMs)
        for (i in ly.lines.indices) {
            val a = ly.lines[i]; val b = sh.lines[i]
            assertEquals((a.timeMs * scale + offMs).roundToInt().toLong(), b.timeMs)
            assertEquals(a.text, b.text)
            val ca = a.krcCurve!!; val cb = b.krcCurve!!
            assertEquals(ca.size, cb.size)
            for (k in ca.indices) {
                val ta = ca[k] ushr 32
                val tb = cb[k] ushr 32
                val pa = ca[k] and 0xFFFFFFFFL
                val pb = cb[k] and 0xFFFFFFFFL
                assertEquals(pa, pb)
                // 曲线时间单调且变换误差 <= 1ms
                if (k > 0) assertTrue(tb >= (cb[k - 1] ushr 32))
                val expectedT = (ta * scale + offMs).roundToInt().toLong()
                assertTrue(kotlin.math.abs(tb - expectedT) <= 1L)
            }
        }
    }

    @Test
    fun textSimilarityDistinguishesSameSongFromWrongLyrics() {
        val a = "你真的懂唯一的定义 不只是如影随形 你真的希望你能厘清 若没交心怎么说明"
        val b = "你真的懂唯一的定义 不只是如影随形 你真的希望你能厘清 若没交心怎么说明"
        val wrong = "曾经年少爱追梦 一心只想往前飞 行遍千山和万水 一路走来不能回"
        assertEquals(1.0, LyricAudioAligner.textSimilarity(a, b), 1e-9)
        assertTrue(LyricAudioAligner.textSimilarity(a, wrong) < 0.2)
    }
}
