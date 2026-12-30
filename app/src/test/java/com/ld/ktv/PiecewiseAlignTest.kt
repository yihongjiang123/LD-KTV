package com.ld.ktv

import com.ld.ktv.player.LyricAudioAligner
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class PiecewiseAlignTest {

    private fun synth(seconds: Double, seed: Int): FloatArray {
        val sr = LyricAudioAligner.TARGET_SR
        val n = (seconds * sr).toInt()
        val out = FloatArray(n)
        val rnd = Random(seed)
        val roots = listOf(130.81, 110.00, 87.31, 98.00, 146.83, 164.81, 123.47, 116.54, 138.59, 92.50, 155.56, 185.0)
        val bars = (seconds / 1.7).toInt() + 3
        val rootSeq = DoubleArray(bars) { roots[rnd.nextInt(roots.size)] * (1.0 + 0.001 * rnd.nextInt(-2, 3)) }
        val melSeq = DoubleArray(bars) { 2.0 + rnd.nextInt(4) }
        for (i in 0 until n) {
            val t = i.toDouble() / sr
            val bar = (t / 1.7).toInt().coerceIn(0, bars - 1)
            val localT = t % 1.7
            val f0 = rootSeq[bar]
            val f1 = if ((bar + (localT * 2).toInt()) % 2 == 0) f0 * 1.5 else f0 * 1.25
            val f2 = f0 * melSeq[bar] / 2.0
            val s1 = sin(2.0 * PI * f0 * t) + 0.5 * sin(2.0 * PI * f1 * t) + 0.4 * sin(2.0 * PI * f2 * t)
            val beat = t % 0.425
            val kick = if (beat < 0.03) sin(2.0 * PI * 60.0 * beat) * (1.0 - beat / 0.03) * 1.6 else 0.0
            val noise = (rnd.nextDouble() * 2.0 - 1.0) * 0.02
            out[i] = ((s1 * 0.35 + kick) * 0.45 + noise).toFloat()
        }
        return out
    }

    @Test
    fun piecewiseMappingHandlesExtendedIntroAndCutInterlude() {
        val sr = LyricAudioAligner.TARGET_SR
        val orig = synth(220.0, 42)
        val introAddS = 5.4
        val cutStartRefS = 96.0
        val cutLenS = 12.0
        // Build edited accompaniment: [0..96s] shifted by +5.4s, [108s..end] placed right after 96s segment
        val segAEnd = (cutStartRefS * sr).toInt()
        val segBStart = ((cutStartRefS + cutLenS) * sr).toInt()
        val introSamples = (introAddS * sr).toInt()
        val totalSamples = introSamples + segAEnd + (orig.size - segBStart)
        val acc = FloatArray(totalSamples)
        System.arraycopy(orig, 0, acc, introSamples, segAEnd)
        System.arraycopy(orig, segBStart, acc, introSamples + segAEnd, orig.size - segBStart)

        val fo = LyricAudioAligner.extractFeatures(orig, sr)!!
        val fa = LyricAudioAligner.extractFeatures(acc, sr)!!
        val res = LyricAudioAligner.alignPiecewise(fo, fa)
        assertNotNull("分段映射应识别出结果", res)
        println("PW_RESULT support=${res!!.supportRatio} mad=${res.fitMadMs}ms cos=${res.meanCosine} anchors=${res.anchorCount}/${res.evaluatedCount}")
        assertTrue("分段映射应通过高置信闸 support=${res.supportRatio} mad=${res.fitMadMs} cos=${res.meanCosine}", res.isAcceptable())

        // Ground-truth expected mapping for reference time tMs (seconds -> acc seconds)
        fun expectedAccMs(refMs: Long): Long {
            val tS = refMs / 1000.0
            return when {
                tS < cutStartRefS -> ((tS + introAddS) * 1000.0).toLong()
                tS > cutStartRefS + cutLenS -> ((tS - cutLenS + introAddS) * 1000.0).toLong()
                else -> -1L // inside cut region (removed from acc)
            }
        }

        // Build synthetic KRC lyric on reference timeline: lines every 2.5s, curve with per-char points
        val lines = ArrayList<LyricLine>()
        var idx = 0
        var t = 8_000L
        while (t < 205_000L) {
            val tS = t / 1000.0
            if (tS in (cutStartRefS - 4.0)..(cutStartRefS + cutLenS + 4.0)) { t += 2500; continue } // skip transition zone lines
            val curve = longArrayOf(
                packForTest(t, 0),
                packForTest(t + 600, 500),
                packForTest(t + 1_200, 1000)
            )
            lines.add(LyricLine(t, "测试歌词第${idx}句", t + 2000, curve))
            idx++
            t += 2_500L
        }
        val mapped = LyricAudioAligner.mapLyric(Lyric(lines), res.mapping)
        assertEquals(lines.size, mapped.lines.size)
        val errs = ArrayList<Long>()
        var curveChecked = 0
        for (i in lines.indices) {
            val exp = expectedAccMs(lines[i].timeMs)
            val got = mapped.lines[i].timeMs
            errs.add(kotlin.math.abs(exp - got))
            val cOrig = lines[i].krcCurve!!
            val cNew = mapped.lines[i].krcCurve!!
            assertEquals(cOrig.size, cNew.size)
            for (k in cOrig.indices) {
                val ct = cOrig[k] ushr 32
                val nt = cNew[k] ushr 32
                errs.add(kotlin.math.abs(expectedAccMs(ct) - nt))
                curveChecked++
            }
        }
        errs.sort()
        val medErr = errs[errs.size / 2]
        val p90Err = errs[(errs.size * 0.9).toInt()]
        println("PW_ERR median=${medErr}ms p90=${p90Err}ms max=${errs.last()}ms checkedPoints=${errs.size} curvePts=$curveChecked")
        assertTrue("分段映射中位误差应 <120ms，实际 ${medErr}ms", medErr < 120)
        assertTrue("分段映射 P90 误差应 <250ms，实际 ${p90Err}ms", p90Err < 250)
    }

    @Test
    fun piecewiseRejectsUnrelatedNoise() {
        val sr = LyricAudioAligner.TARGET_SR
        val a = synth(200.0, 101)
        val b = synth(200.0, 777)
        val res = LyricAudioAligner.alignPiecewise(LyricAudioAligner.extractFeatures(a, sr)!!, LyricAudioAligner.extractFeatures(b, sr)!!)
        if (res != null) assertFalse("异曲不应通过分段置信闸: $res", res.isAcceptable())
    }

    private fun packForTest(t: Long, p: Int): Long = (t shl 32) or (p.toLong() and 0xFFFFFFFFL)
}
