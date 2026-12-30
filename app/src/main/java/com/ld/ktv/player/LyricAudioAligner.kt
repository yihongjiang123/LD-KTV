package com.ld.ktv.player

import com.ld.ktv.source.KugouKrc
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 原曲-伴奏声学对齐与逐字歌词校正纯算法层（零 Android 依赖，便于离线毫秒级精度单测）。
 *
 * 原理：
 * 1. 对原曲参照音频与实际伴奏音频分别提取 12 维色度特征（Chroma，65~1800Hz，50ms 帧移），
 *    做逐帧能量归一与局部均值消除（消除音色/音量偏置，突出和弦进行与编曲走向）。
 * 2. 在整曲均匀取 10 个 24s 时间窗，各自在偏移搜索区间内做能量加权多窗互相关（亚帧抛物线插值），
 *    再用模态聚类找出主偏移簇，取中位数并做最小二乘线性拟合得到 t_acc = scale * t_orig + offset。
 * 3. 高置信门槛：有效窗口占比 >= 65%、线性拟合残差 MAD <= 阈值、加权余弦均值 >= 阈值、速度比在合理范围。
 *    任一不达标宁可不动（调用方保留原歌词）。
 * 4. 校正直接平移/缩放 KRC 逐字进度曲线的每一个时间戳（曲线内每个字的起止点同步变换），
 *    因此歌词行、逐字渐变与进唱气泡共享同一被校准的时间轴。
 */
object LyricAudioAligner {

    const val TARGET_SR = 12_000
    const val HOP = 600          // 50 ms 帧移
    const val WIN = 2_048        // ~170.7 ms 分析窗
    const val FPS = TARGET_SR.toDouble() / HOP   // 20.0 帧/秒
    private const val BINS = 12

    // 置信门槛（经真实音频基准调校）
    const val MIN_SUPPORT_RATIO = 0.65
    const val MAX_FIT_MAD_MS = 60.0
    const val MIN_MEAN_COSINE = 0.22
    const val MIN_SCALE = 0.95
    const val MAX_SCALE = 1.05
    const val MAX_ABS_OFFSET_MS = 35_000.0
    const val MIN_TEXT_SIMILARITY = 0.70

    class Features(
        val frames: Int,
        val chroma: FloatArray,      // frames * 12，行向量 L2 归一
        val weights: FloatArray,     // frames，能量权重
        val onset: FloatArray = FloatArray(frames) // frames，局部均值消除后的正谱通量起音强度（典型打击/节拍点 ~1.0）
    ) {
        val durationSec: Double get() = frames / FPS
    }

    data class AlignResult(
        val offsetMs: Double,        // b：t_acc = scale * t_orig + offsetMs（b 为原曲 0 秒处的偏移截距）
        val scale: Double,           // 1 + slope
        val supportRatio: Double,    // 落在主簇内的时间窗占比
        val fitMadMs: Double,        // 主簇内窗口偏移相对线性拟合的残差 MAD（毫秒）
        val madMs: Double,           // 主簇内窗口偏移相对中位数的 MAD（毫秒）
        val meanCosine: Double,      // 主簇内窗口的加权逐帧余弦均值
        val inlierCount: Int,
        val evaluatedCount: Int
    ) {
        fun isAcceptable(): Boolean =
            inlierCount >= 4 &&
                supportRatio >= MIN_SUPPORT_RATIO &&
                fitMadMs <= MAX_FIT_MAD_MS &&
                meanCosine >= MIN_MEAN_COSINE &&
                scale in MIN_SCALE..MAX_SCALE &&
                abs(offsetMs) <= MAX_ABS_OFFSET_MS
    }

    private val hann: FloatArray by lazy {
        FloatArray(WIN) { i -> (0.5 - 0.5 * cos(2.0 * Math.PI * i / (WIN - 1))).toFloat() }
    }
    private val bitRev: IntArray by lazy {
        val out = IntArray(WIN)
        val bits = 11 // 2^11 = 2048
        for (i in 0 until WIN) {
            var r = 0
            for (b in 0 until bits) if (i and (1 shl b) != 0) r = r or (1 shl (bits - 1 - b))
            out[i] = r
        }
        out
    }
    private val fftCos: FloatArray by lazy {
        FloatArray(WIN / 2) { k -> cos(2.0 * Math.PI * k / WIN).toFloat() }
    }
    private val fftSin: FloatArray by lazy {
        FloatArray(WIN / 2) { k -> (-sin(2.0 * Math.PI * k / WIN)).toFloat() }
    }
    private val binPitchClass: IntArray by lazy {
        val out = IntArray(WIN / 2) { -1 }
        val binHz = TARGET_SR.toDouble() / WIN
        for (k in 1 until WIN / 2) {
            val f = k * binHz
            if (f in 65.0..1800.0) {
                val midi = round(69.0 + 12.0 * ln(f / 440.0) / ln(2.0)).toInt()
                out[k] = ((midi % 12) + 12) % 12
            }
        }
        out
    }

    /** 原地复数 FFT（基-2 迭代，查表无三角函数开销，无对象分配）。 */
    internal fun fftInPlace(re: FloatArray, im: FloatArray) {
        val n = re.size
        for (i in 0 until n) {
            val j = bitRev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val step = n / len
            for (i in 0 until n step len) {
                var k = 0
                for (j in i until i + half) {
                    val wr = fftCos[k]
                    val wi = fftSin[k]
                    val xr = re[j + half] * wr - im[j + half] * wi
                    val xi = re[j + half] * wi + im[j + half] * wr
                    re[j + half] = re[j] - xr
                    im[j + half] = im[j] - xi
                    re[j] += xr
                    im[j] += xi
                    k += step
                }
            }
            len = len shl 1
        }
    }

    /** 将任意采样率单声道 PCM 重采样到 12kHz（箱形低通抽取，抑制混叠）。 */
    fun resampleToTarget(pcm: FloatArray, srcSampleRate: Int): FloatArray {
        if (srcSampleRate <= 0 || srcSampleRate == TARGET_SR) return pcm
        val outLen = (pcm.size.toLong() * TARGET_SR / srcSampleRate).toInt()
        if (outLen <= 0) return FloatArray(0)
        val out = FloatArray(outLen)
        for (o in 0 until outLen) {
            val s0 = (o.toLong() * srcSampleRate / TARGET_SR).toInt()
            val s1 = (((o + 1).toLong() * srcSampleRate / TARGET_SR).toInt()).coerceAtLeast(s0 + 1).coerceAtMost(pcm.size)
            if (s0 >= pcm.size) { out[o] = pcm[pcm.size - 1]; continue }
            var acc = 0f
            for (i in s0 until s1) acc += pcm[i]
            out[o] = acc / (s1 - s0)
        }
        return out
    }

    /** 从 PCM 提取 12 维局部均值消除色度序列与能量权重；音频过短返回 null。 */
    fun extractFeatures(pcmIn: FloatArray, sampleRate: Int): Features? {
        val pcm = if (sampleRate == TARGET_SR) pcmIn else resampleToTarget(pcmIn, sampleRate)
        val n = (pcm.size - WIN) / HOP
        if (n < 60) return null
        val maxFrames = min(n, 7_000) // 最多分析前 350 秒，限制内存
        val chromaRaw = FloatArray(maxFrames * BINS)
        val energy = FloatArray(maxFrames)
        val re = FloatArray(WIN)
        val im = FloatArray(WIN)
        val pcPow = DoubleArray(BINS)
        val prevMag = FloatArray(WIN / 2)
        val curMag = FloatArray(WIN / 2)
        val rawFlux = FloatArray(maxFrames)
        val fluxBinLo = (45.0 / (TARGET_SR.toDouble() / WIN)).roundToInt().coerceIn(1, WIN / 2 - 1)
        val fluxBinHi = (4_500.0 / (TARGET_SR.toDouble() / WIN)).roundToInt().coerceIn(fluxBinLo + 1, WIN / 2 - 1)
        for (f in 0 until maxFrames) {
            val base = f * HOP
            for (i in 0 until WIN) {
                re[i] = pcm[base + i] * hann[i]
                im[i] = 0f
            }
            fftInPlace(re, im)
            java.util.Arrays.fill(pcPow, 0.0)
            var eSum = 0.0
            var flux = 0.0
            for (k in 1 until WIN / 2) {
                val mag = sqrt(re[k].toDouble() * re[k] + im[k].toDouble() * im[k])
                curMag[k] = mag.toFloat()
                if (k in fluxBinLo..fluxBinHi) {
                    val diff = mag - prevMag[k]
                    if (diff > 0.0) flux += diff
                }
                val pc = binPitchClass[k]
                if (pc >= 0) {
                    pcPow[pc] += mag * mag
                    eSum += mag * mag
                }
            }
            System.arraycopy(curMag, 0, prevMag, 0, WIN / 2)
            rawFlux[f] = flux.toFloat()
            var rowSq = 0.0
            for (b in 0 until BINS) {
                val v = sqrt(pcPow[b])
                chromaRaw[f * BINS + b] = v.toFloat()
                rowSq += v * v
            }
            val rowNorm = sqrt(rowSq).toFloat()
            if (rowNorm > 1e-6f) {
                for (b in 0 until BINS) chromaRaw[f * BINS + b] = (chromaRaw[f * BINS + b] / rowNorm)
            }
            energy[f] = sqrt(eSum).toFloat()
        }

        // 局部均值消除（前后 ±12 帧 ≈ ±0.6s）并重新归一
        val cs = FloatArray((maxFrames + 1) * BINS)
        for (f in 0 until maxFrames) {
            for (b in 0 until BINS) {
                cs[(f + 1) * BINS + b] = cs[f * BINS + b] + chromaRaw[f * BINS + b]
            }
        }
        val out = FloatArray(maxFrames * BINS)
        val W = 12
        for (f in 0 until maxFrames) {
            val a = max(0, f - W)
            val bEnd = min(maxFrames, f + W + 1)
            val invLen = 1.0 / (bEnd - a)
            var sq = 0.0
            for (b in 0 until BINS) {
                val m = (cs[bEnd * BINS + b] - cs[a * BINS + b]) * invLen
                val v = (chromaRaw[f * BINS + b] - m).toFloat()
                out[f * BINS + b] = v
                sq += v.toDouble() * v
            }
            val norm = sqrt(sq).toFloat()
            if (norm > 1e-6f) {
                for (b in 0 until BINS) out[f * BINS + b] = out[f * BINS + b] / norm
            }
        }

        val positives = energy.filter { it > 1e-5f }.sorted()
        val medE = if (positives.isNotEmpty()) positives[positives.size / 2] else 1f
        val weights = FloatArray(maxFrames) { i ->
            sqrt((energy[i] / max(medE, 1e-6f)).coerceAtLeast(0f)).coerceIn(0.05f, 2.0f)
        }

        // 谱通量局部均值消除（±0.5s）并归一：突出鼓点/拨弦/起音瞬态，抑制持续音与整体响度差异
        val fcs = DoubleArray(maxFrames + 1)
        for (i in 0 until maxFrames) fcs[i + 1] = fcs[i] + rawFlux[i]
        val onset = FloatArray(maxFrames)
        for (f in 0 until maxFrames) {
            val a = max(0, f - 10)
            val bEnd = min(maxFrames, f + 11)
            val m = (fcs[bEnd] - fcs[a]) / (bEnd - a)
            onset[f] = ((rawFlux[f] - m * 0.75) / max(m, 1e-6)).toFloat().coerceIn(-1f, 5f)
        }
        return Features(maxFrames, out, weights, onset)
    }

    /**
     * 计算原曲特征与伴奏特征之间的映射：t_acc = scale * t_orig + offsetMs。
     * 注意 offsetMs 是线性拟合截距 b（在 t_orig=0 处的值），lag(t) = offsetMs/1000 + (scale-1)*t。
     */
    fun align(
        orig: Features,
        acc: Features,
        loLagS: Double = -35.0,
        hiLagS: Double = 40.0,
        windowCount: Int = 10,
        windowDurS: Double = 24.0
    ): AlignResult? {
        val oDurS = orig.durationSec
        val w = (windowDurS * FPS).toInt().coerceAtLeast(40)
        if (orig.frames < w + 40 || acc.frames < w + 40) return null
        val maxPos = ((hiLagS - loLagS) * FPS / 4.0 + 16).toInt().coerceAtLeast(16)
        val coarseScores = FloatArray(maxPos)
        val segW = FloatArray(w * BINS)

        val lags = ArrayList<Double>(windowCount)
        val scores = ArrayList<Double>(windowCount)
        val ts = ArrayList<Double>(windowCount)

        for (i in 0 until windowCount) {
            val fracW = 0.06 + 0.74 * i / (windowCount - 1).coerceAtLeast(1)
            val maxStart = (oDurS - windowDurS - 2.0).coerceAtLeast(4.0)
            val tS = (oDurS * fracW).coerceIn(4.0, maxStart)
            if (tS + windowDurS > oDurS - 1.0) continue
            val i0 = (tS * FPS).roundToInt()
            if (i0 < 0 || i0 + w > orig.frames) continue
            var wSum = 0.0
            for (k in 0 until w) {
                val wt = orig.weights[i0 + k]
                wSum += wt
                val srcOff = (i0 + k) * BINS
                val dstOff = k * BINS
                for (b in 0 until BINS) segW[dstOff + b] = orig.chroma[srcOff + b] * wt
            }
            val invWSum = 1.0 / max(1e-6, wSum)

            val pLo = max(0, round((tS + loLagS) * FPS).toInt())
            val pHi = min(acc.frames - w, round((tS + hiLagS) * FPS).toInt())
            if (pHi <= pLo) continue

            var bestCoarseScore = -1.0
            var bestCoarseP = pLo
            var idx = 0
            var p = pLo
            while (p <= pHi && idx < maxPos) {
                var dot = 0.0
                val aBase = p * BINS
                for (j in 0 until w * BINS) dot += aAccDot(acc.chroma, aBase + j, segW, j)
                val sc = (dot * invWSum).toFloat()
                coarseScores[idx] = sc
                if (sc > bestCoarseScore) { bestCoarseScore = sc.toDouble(); bestCoarseP = p }
                p += 4
                idx++
            }
            if (idx < 3) continue
            val r0 = max(pLo, bestCoarseP - 5)
            val r1 = min(pHi, bestCoarseP + 5)
            val refineVals = ArrayList<Double>()
            var bestVal = -1.0
            var bestIdx = 0
            var rp = r0
            while (rp <= r1) {
                var dot = 0.0
                val aBase = rp * BINS
                for (j in 0 until w * BINS) dot += aAccDot(acc.chroma, aBase + j, segW, j)
                val v = dot * invWSum
                refineVals.add(v)
                if (v > bestVal) { bestVal = v; bestIdx = refineVals.size - 1 }
                rp++
            }
            var subFrac = 0.0
            if (bestIdx > 0 && bestIdx < refineVals.size - 1) {
                val ym = refineVals[bestIdx - 1]
                val y0 = refineVals[bestIdx]
                val yp = refineVals[bestIdx + 1]
                val den = ym - 2.0 * y0 + yp
                if (abs(den) > 1e-9) subFrac = (0.5 * (ym - yp) / den).coerceIn(-0.5, 0.5)
            }
            val lag = ((r0 + bestIdx + subFrac) - i0) / FPS
            lags.add(lag)
            scores.add(bestVal)
            ts.add(tS)
        }
        val nEval = lags.size
        if (nEval == 0) return AlignResult(0.0, 1.0, 0.0, 9_999.0, 9_999.0, 0.0, 0, 0)

        val sortedLags = lags.sorted()
        val globalMedian = median(sortedLags)
        var bestClusterCount = 0
        var bestCenter = globalMedian
        for (cand in lags) {
            var cnt = 0
            for (l in lags) if (abs(l - cand) <= 0.35) cnt++
            if (cnt > bestClusterCount || (cnt == bestClusterCount && abs(cand - globalMedian) < abs(bestCenter - globalMedian))) {
                bestClusterCount = cnt
                bestCenter = cand
            }
        }

        val inTs = ArrayList<Double>()
        val inLags = ArrayList<Double>()
        val inScores = ArrayList<Double>()
        for (k in 0 until nEval) {
            if (abs(lags[k] - bestCenter) <= 0.25) {
                inTs.add(ts[k]); inLags.add(lags[k]); inScores.add(scores[k])
            }
        }
        val supp = inLags.size.toDouble() / nEval
        if (inLags.size < 4) {
            return AlignResult(bestCenter * 1000.0, 1.0, supp, 9_999.0, 9_999.0, 0.0, inLags.size, nEval)
        }
        val sortedInLags = inLags.sorted()
        val med = median(sortedInLags)

        val meanT = inTs.average()
        val meanL = inLags.average()
        var cov = 0.0
        var varT = 0.0
        for (k in inTs.indices) {
            cov += (inTs[k] - meanT) * (inLags[k] - meanL)
            val dt = inTs[k] - meanT
            varT += dt * dt
        }
        val slope = if (varT > 1e-6) (cov / varT).coerceIn(-0.06, 0.06) else 0.0
        val b = meanL - slope * meanT
        val resids = ArrayList<Double>(inLags.size)
        val devs = ArrayList<Double>(inLags.size)
        for (k in inLags.indices) {
            resids.add(abs(inLags[k] - (b + slope * inTs[k])))
            devs.add(abs(inLags[k] - med))
        }
        val fitMadMs = median(resids.sorted()) * 1000.0
        val madMs = median(devs.sorted()) * 1000.0
        val meanCos = inScores.average()
        return AlignResult(
            offsetMs = b * 1000.0,
            scale = 1.0 + slope,
            supportRatio = supp,
            fitMadMs = fitMadMs,
            madMs = madMs,
            meanCosine = meanCos,
            inlierCount = inLags.size,
            evaluatedCount = nEval
        )
    }

    private fun aAccDot(arr: FloatArray, idxA: Int, seg: FloatArray, idxB: Int): Float = arr[idxA] * seg[idxB]

    private fun median(sorted: List<Double>): Double {
        if (sorted.isEmpty()) return 0.0
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) * 0.5
    }

    /**
     * 按 t_acc = scale * t_orig + offsetMs 整体变换整首歌词（含每一行 timeMs/endMs 和 krcCurve 每个逐字点的时间戳）。
     * 平移后小于 0 的时间点截到 0，并用 KugouKrc.packCurve 保持曲线时间单调与进度不回退。
     */
    fun shiftLyric(lyric: Lyric, scale: Double, offsetMs: Double): Lyric {
        if (lyric.isEmpty) return lyric
        if (abs(scale - 1.0) < 1e-9 && abs(offsetMs) < 0.5) return lyric
        val out = ArrayList<LyricLine>(lyric.lines.size)
        for (ln in lyric.lines) {
            val newTime = max(0L, round(ln.timeMs * scale + offsetMs).toLong())
            val newEnd = if (ln.endMs > ln.timeMs) max(newTime, round(ln.endMs * scale + offsetMs).toLong()) else -1L
            val c = ln.krcCurve
            val newCurve: LongArray? = if (c != null && c.isNotEmpty()) {
                val pts = ArrayList<Pair<Long, Int>>(c.size)
                for (packed in c) {
                    val t = packed ushr 32
                    val p = (packed and 0xFFFFFFFFL).toInt()
                    val nt = round(t * scale + offsetMs).toLong()
                    pts.add(Pair(max(0L, nt), p.coerceIn(0, 1_000)))
                }
                val packedCurve = KugouKrc.packCurve(pts)
                packedCurve
            } else null
            out.add(LyricLine(newTime, ln.text, newEnd, newCurve, ln.role))
        }
        out.sortBy { it.timeMs }
        return Lyric(out)
    }

    // ---------------- 分段锚点映射（适配前奏加长/间奏删减等异版伴奏） ----------------

    /**
     * 单调分段线性时间映射：把参照音频时间轴 t_ref(ms) 映射到当前伴奏时间轴 t_acc(ms)。
     * - 锚点之间线性插值；首锚点之前与末锚点之后按斜率 1.0 等距外推（保持整体前导偏移不变）。
     */
    class PiecewiseMapping(val xs: LongArray, val ys: LongArray) {
        fun mapTime(tMs: Long): Long {
            val n = xs.size
            if (n == 0) return max(0L, tMs)
            if (n == 1) return max(0L, ys[0] + (tMs - xs[0]))
            val idx = xs.binarySearch(tMs)
            if (idx >= 0) return max(0L, ys[idx])
            val ins = -(idx + 1)
            if (ins == 0) return max(0L, ys[0] + (tMs - xs[0]))
            if (ins >= n) return max(0L, ys[n - 1] + (tMs - xs[n - 1]))
            val i = ins - 1
            val j = ins
            val dx = xs[j] - xs[i]
            if (dx <= 0L) return max(0L, ys[i])
            val dy = ys[j] - ys[i]
            val v = ys[i] + ((tMs - xs[i]).toDouble() * dy.toDouble() / dx.toDouble()).roundToLong()
            return max(0L, v)
        }
    }

    data class PiecewiseAlignResult(
        val mapping: PiecewiseMapping,
        val supportRatio: Double,
        val fitMadMs: Double,
        val meanCosine: Double,
        val anchorCount: Int,
        val evaluatedCount: Int,
        val meanOffsetMs: Double
    ) {
        fun isAcceptable(): Boolean =
            anchorCount >= 4 &&
                supportRatio >= 0.50 &&
                fitMadMs <= 85.0 &&
                meanCosine >= MIN_MEAN_COSINE
    }

    /** 按分段映射变换整首歌词的每一行起止时间与每一个逐字曲线点的时间戳。 */
    fun mapLyric(lyric: Lyric, mapping: PiecewiseMapping): Lyric {
        if (lyric.isEmpty) return lyric
        val out = ArrayList<LyricLine>(lyric.lines.size)
        for (ln in lyric.lines) {
            val newTime = mapping.mapTime(ln.timeMs)
            val newEnd = if (ln.endMs > ln.timeMs) max(newTime, mapping.mapTime(ln.endMs)) else -1L
            val c = ln.krcCurve
            val newCurve: LongArray? = if (c != null && c.isNotEmpty()) {
                val pts = ArrayList<Pair<Long, Int>>(c.size)
                for (packed in c) {
                    val t = packed ushr 32
                    val p = (packed and 0xFFFFFFFFL).toInt()
                    pts.add(Pair(mapping.mapTime(t.toLong()), p.coerceIn(0, 1_000)))
                }
                KugouKrc.packCurve(pts)
            } else null
            out.add(LyricLine(newTime, ln.text, newEnd, newCurve, ln.role))
        }
        out.sortBy { it.timeMs }
        return Lyric(out)
    }

    /** 单窗口在指定帧搜索区间内的最佳加权色度偏移（秒）与余弦值。 */
    private fun bestWindowLag(
        acc: Features,
        i0: Int,
        w: Int,
        segW: FloatArray,
        invWSum: Double,
        pLoIn: Int,
        pHiIn: Int
    ): Pair<Double, Double>? {
        val pLo = max(0, pLoIn)
        val pHi = min(acc.frames - w, pHiIn)
        if (pHi <= pLo || pHi - pLo > 3_000) return null
        var bestCoarseScore = -1.0
        var bestCoarseP = pLo
        var p = pLo
        while (p <= pHi) {
            var dot = 0.0
            val aBase = p * BINS
            for (j in 0 until w * BINS) dot += acc.chroma[aBase + j] * segW[j]
            val sc = dot * invWSum
            if (sc > bestCoarseScore) { bestCoarseScore = sc; bestCoarseP = p }
            p += 4
        }
        val r0 = max(pLo, bestCoarseP - 5)
        val r1 = min(pHi, bestCoarseP + 5)
        val vals = ArrayList<Double>(16)
        var bestVal = -1.0
        var bestIdx = 0
        var rp = r0
        while (rp <= r1) {
            var dot = 0.0
            val aBase = rp * BINS
            for (j in 0 until w * BINS) dot += acc.chroma[aBase + j] * segW[j]
            val v = dot * invWSum
            vals.add(v)
            if (v > bestVal) { bestVal = v; bestIdx = vals.size - 1 }
            rp++
        }
        var subFrac = 0.0
        if (bestIdx > 0 && bestIdx < vals.size - 1) {
            val ym = vals[bestIdx - 1]; val y0 = vals[bestIdx]; val yp = vals[bestIdx + 1]
            val den = ym - 2.0 * y0 + yp
            if (abs(den) > 1e-9) subFrac = (0.5 * (ym - yp) / den).coerceIn(-0.5, 0.5)
        }
        val lagS = ((r0 + bestIdx + subFrac) - i0) / FPS
        return Pair(lagS, bestVal)
    }

    /**
     * 分段声学校准（区间偏移模型）：14 个 16s 局部窗各自搜局部偏移，
     * 按时间顺序把偏移相近（±0.6s 内）的连续窗口归为一个偏移区间（regime），允许区间边界发生偏移跳变（如间奏被剪掉 12s）。
     * - 区间内部锚点线性插值（保留速度微漂修正）；
     * - 不同偏移区间边界用约 1.2s 的过渡带衔接（被删掉的原曲段落歌词在过渡带迅速掠过，不干扰正常段）；
     * - 残差采用区间内部锚点的留一交叉验证（LOO），杜绝自证式零残差。
     */
    fun alignPiecewise(
        orig: Features,
        acc: Features,
        loLagS: Double = -35.0,
        hiLagS: Double = 40.0,
        windowCount: Int = 14,
        windowDurS: Double = 16.0
    ): PiecewiseAlignResult? {
        val oDurS = orig.durationSec
        val w = (windowDurS * FPS).toInt().coerceAtLeast(40)
        if (orig.frames < w + 40 || acc.frames < w + 40) return null

        val coarseGlobal = align(orig, acc, loLagS, hiLagS, 8, 22.0)
        val coarseCenterS = if (coarseGlobal != null && abs(coarseGlobal.offsetMs) < 33_000.0) {
            (coarseGlobal.offsetMs / 1_000.0) + (coarseGlobal.scale - 1.0) * (oDurS * 0.45)
        } else null

        data class Win(val idx: Int, val cxMs: Long, val lagS: Double, val cos: Double)
        val wins = ArrayList<Win>(windowCount)
        for (i in 0 until windowCount) {
            val fracW = if (windowCount <= 1) 0.4 else 0.04 + 0.80 * i / (windowCount - 1)
            val maxStart = (oDurS - windowDurS - 1.5).coerceAtLeast(2.0)
            val tS = (oDurS * fracW).coerceIn(1.0, maxStart)
            if (tS + windowDurS > oDurS - 0.5) continue
            val i0 = (tS * FPS).roundToInt()
            if (i0 < 0 || i0 + w > orig.frames) continue

            val segW = FloatArray(w * BINS)
            var wSum = 0.0
            for (k in 0 until w) {
                val wt = orig.weights[i0 + k]
                wSum += wt
                val srcOff = (i0 + k) * BINS
                val dstOff = k * BINS
                for (b in 0 until BINS) segW[dstOff + b] = orig.chroma[srcOff + b] * wt.toFloat()
            }
            val invWSum = 1.0 / max(1e-6, wSum)
            val localLoS = coarseCenterS?.let { max(loLagS, it - 17.0) } ?: loLagS
            val localHiS = coarseCenterS?.let { min(hiLagS, it + 17.0) } ?: hiLagS
            val pLo = round((tS + localLoS) * FPS).toInt()
            val pHi = round((tS + localHiS) * FPS).toInt()
            val res = bestWindowLag(acc, i0, w, segW, invWSum, pLo, pHi) ?: continue
            wins.add(Win(i, ((tS + windowDurS * 0.5) * 1_000.0).toLong(), res.first, res.second))
        }

        val nEval = wins.size
        if (nEval == 0) return PiecewiseAlignResult(PiecewiseMapping(LongArray(0), LongArray(0)), 0.0, 9_999.0, 0.0, 0, 0, 0.0)

        val medLag = median(wins.map { it.lagS }.sorted())
        val valid = wins.filter { it.cos >= 0.19 && abs(it.lagS - medLag) <= 18.0 }

        // 连续区间分组（相邻有效窗索引间隔 <=2 且 lag 与该区间中位数差 <=0.65s 视为同一区间）
        val runs = ArrayList<ArrayList<Win>>()
        for (win in valid) {
            val cur = runs.lastOrNull()
            if (cur == null || win.idx - cur.last().idx > 2) {
                runs.add(arrayListOf(win))
            } else {
                val runMed = median(cur.map { it.lagS }.sorted())
                if (abs(win.lagS - runMed) <= 0.65) {
                    cur.add(win)
                } else {
                    runs.add(arrayListOf(win))
                }
            }
        }
        // 再次合并首尾偏移一致但被 1 个离群窗隔开的同偏移区间（可选，保守起见保持相邻合并即可）
        val goodRuns = runs.filter { it.size >= 2 }
        val coveredWindows = goodRuns.sumOf { it.size }
        val coverage = coveredWindows.toDouble() / nEval
        if (goodRuns.size == 0 || coveredWindows < 4) {
            return PiecewiseAlignResult(PiecewiseMapping(LongArray(0), LongArray(0)), coverage, 9_999.0, 0.0, coveredWindows, nEval, medLag * 1000.0)
        }

        // 为每个区间生成内部锚点，并在相邻区间之间插入约 1.2s 过渡锚点
        data class Pt(val x: Long, val y: Long)
        val pts = ArrayList<Pt>()
        for ((ri, run) in goodRuns.withIndex()) {
            val runOffMs = median(run.map { it.lagS * 1_000.0 }.sorted()).toLong()
            val xFirst = run.first().cxMs
            val xLast = run.last().cxMs
            val nextXFirst = goodRuns.getOrNull(ri + 1)?.first()?.cxMs
            val prevXLast = goodRuns.getOrNull(ri - 1)?.last()?.cxMs
            // 区间锚点允许覆盖到的边界（与相邻区间中线 ±0.6s 处截断）
            val rightBound = nextXFirst?.let { (xLast + it) / 2 - 650L } ?: Long.MAX_VALUE
            val leftBound = prevXLast?.let { (prevXLast + xFirst) / 2 + 650L } ?: Long.MIN_VALUE

            for (win in run) {
                if (win.cxMs in (leftBound + 1)..(rightBound - 1)) {
                    pts.add(Pt(win.cxMs, win.cxMs + (win.lagS * 1_000.0).roundToLong()))
                }
            }
            // 确保该区间左右边界有精确锚点（若区间跨度大于边界跨度则跳过过近的边界点）
            val bxL = if (leftBound != Long.MIN_VALUE) leftBound else max(1_000L, xFirst - 3_000L)
            val bxR = if (rightBound != Long.MAX_VALUE) rightBound else xLast + 3_000L
            if (bxL < bxR - 600L) {
                if (pts.isEmpty() || pts.last().x < bxL) pts.add(Pt(bxL, bxL + runOffMs))
                if (pts.isEmpty() || pts.last().x < bxR) pts.add(Pt(bxR, bxR + runOffMs))
            }
        }
        pts.sortBy { it.x }
        val dedup = LinkedHashMap<Long, Long>()
        for (p in pts) dedup[p.x] = p.y
        val xs = dedup.keys.sorted().toLongArray()
        val ys = xs.map { dedup[it]!! }.toLongArray()
        val mapping = PiecewiseMapping(xs, ys)

        // 区间内部留一交叉验证残差（只测左右邻点间距均 <22s 的内部点，避开区间边界过渡）
        val looErrs = ArrayList<Double>()
        for (k in 1 until xs.size - 1) {
            if (xs[k] - xs[k - 1] > 22_000L || xs[k + 1] - xs[k] > 22_000L) continue
            val dx = xs[k + 1] - xs[k - 1]
            if (dx <= 0L) continue
            // 若左右两侧 y-x 偏移差超过 1.2s，说明跨了区间边界，不计入内部 LOO
            val leftOff = ys[k - 1] - xs[k - 1]
            val rightOff = ys[k + 1] - xs[k + 1]
            if (abs(leftOff - rightOff) > 1_200L) continue
            val predY = ys[k - 1] + ((xs[k] - xs[k - 1]).toDouble() * (ys[k + 1] - ys[k - 1]).toDouble() / dx.toDouble()).toLong()
            looErrs.add(abs(predY - ys[k]).toDouble())
        }
        val fitMad = if (looErrs.isNotEmpty()) {
            median(looErrs.sorted())
        } else {
            // 只有两段极短区间时的退化校验：锚点与其区间偏移中位数偏差
            val offDevs = ArrayList<Double>()
            for (run in goodRuns) {
                val runMed = median(run.map { it.lagS * 1_000.0 }.sorted())
                for (wIn in run) offDevs.add(abs(wIn.lagS * 1_000.0 - runMed))
            }
            median(offDevs.sorted())
        }

        val meanCos = goodRuns.flatten().map { it.cos }.average()
        val meanOff = xs.indices.map { (ys[it] - xs[it]).toDouble() }.average()
        return PiecewiseAlignResult(mapping, coverage, fitMad, meanCos, xs.size, nEval, meanOff)
    }

    /** 去掉标点空白后的规范化文本，用于歌词文本相似度。 */
    fun normalizeLyricText(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            if (ch.isLetterOrDigit()) sb.append(ch)
        }
        return sb.toString().lowercase()
    }

    /** 基于编辑距离的文本序列相似度（0..1）：区分同歌不同版本与错词，抗标点/空格差异。 */
    fun textSimilarity(a: String, b: String): Double {
        val ca = normalizeLyricText(a)
        val cb = normalizeLyricText(b)
        if (ca.isEmpty() || cb.isEmpty()) return 0.0
        val s1 = if (ca.length > 1_500) ca.substring(0, 1_500) else ca
        val s2 = if (cb.length > 1_500) cb.substring(0, 1_500) else cb
        var prev = IntArray(s2.length + 1) { it }
        var curr = IntArray(s2.length + 1)
        for (i in 1..s1.length) {
            curr[0] = i
            val ch1 = s1[i - 1]
            for (j in 1..s2.length) {
                val cost = if (ch1 == s2[j - 1]) 0 else 1
                val v1 = prev[j] + 1
                val v2 = curr[j - 1] + 1
                val v3 = prev[j - 1] + cost
                curr[j] = min(v1, min(v2, v3))
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        val maxLen = max(s1.length, s2.length)
        return (1.0 - prev[s2.length].toDouble() / maxLen).coerceIn(0.0, 1.0)
    }
}
