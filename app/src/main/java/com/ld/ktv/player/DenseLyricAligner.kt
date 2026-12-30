package com.ld.ktv.player

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 2.2.19 逐字级稠密声学校准（纯 JVM，零 Android 依赖）：
 *
 * 相比 2.2.18「14 个 16s 窗线性插值 + 1.3s 过渡」的粗映射，本算法：
 * 1. 每 2.5s 滑一个 8s 局部 Chroma 窗搜索偏移，计算「峰突出度」排除重复副歌导致的模棱两可假峰；
 *    经左右邻域一致性过滤与 LIS（最长不减 y 链）筛选，得到严格单调递增的先验锚点走廊 PiecewiseMapping；
 * 2. 沿先验走廊跑**整曲带状 DTW**，在标准对角步之外显式引入允许插入/删除步（gap steps）：
 *    - `(1,1)` 对角匹配：正常乐句推进；
 *    - `(1,0)` 参照步（只走参照时间、不走伴奏时间，固定罚 GAP_PENALTY）：天然吃掉伴奏中**被删掉的段落**；
 *    - `(0,1)` 伴奏步（只走伴奏时间、不走参照时间，固定罚 GAP_PENALTY）：天然跨过伴奏中**多出的前奏/过门**。
 *    因此不再硬切小区间强接，也不再受局部斜率 0.5~2.0 限制；
 * 3. 回溯整曲单调路径得到每个参照帧对应的伴奏帧（50ms 分辨率），按 1s 采样并做 3 点中值平滑输出稠密映射，
 *    所有歌词行起止与 krcCurve 每个逐字点都通过该稠密映射变换。
 */
object DenseLyricAligner {

    private const val BINS = 12
    private const val FRAME_MS = 1_000.0 / LyricAudioAligner.FPS // 50ms
    private const val COARSE_STEP_FRAMES = 4                     // 粗搜步长 200ms
    private const val PEAK_EXCLUDE_FRAMES = 50                   // 次佳峰排除半径 2.5s
    private const val GAP_OPEN = 1.40f                         // 开启一段插入/删除跳变的高额开罚
    private const val GAP_EXT = 0.62f                           // 连续跳过的每帧低续罚（长段插入总代价远低于硬错配）

    private data class Win(
        val cxMs: Long,
        val lagMs: Double,
        val cos: Double,
        val prom: Double
    )

    data class DenseAlignResult(
        val mapping: LyricAudioAligner.PiecewiseMapping,
        val supportRatio: Double,
        val fitMadMs: Double,
        val meanCosine: Double,
        val anchorCount: Int,
        val evaluatedCount: Int,
        val meanOffsetMs: Double,
        val segmentCount: Int
    ) {
        fun isAcceptable(): Boolean =
            anchorCount >= 8 &&
                supportRatio >= 0.40 &&
                meanCosine >= LyricAudioAligner.MIN_MEAN_COSINE &&
                fitMadMs <= 85.0
    }

    private fun median(vals: List<Double>): Double {
        if (vals.isEmpty()) return 0.0
        val s = vals.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) * 0.5
    }

    /** 窗口加权色度点积搜索，返回 (lagS, cos, prominence)。 */
    private fun searchWindowLag(
        orig: com.ld.ktv.player.LyricAudioAligner.Features,
        acc: com.ld.ktv.player.LyricAudioAligner.Features,
        i0: Int,
        w: Int,
        pLoIn: Int,
        pHiIn: Int
    ): Triple<Double, Double, Double>? {
        val pLo = max(0, pLoIn)
        val pHi = min(acc.frames - w, pHiIn)
        if (pHi - pLo < 8) return null
        val segW = FloatArray(w * BINS)
        var wSum = 0.0
        for (k in 0 until w) {
            val wt = orig.weights[i0 + k]
            wSum += wt
            val so = (i0 + k) * BINS
            val doff = k * BINS
            for (b in 0 until BINS) segW[doff + b] = orig.chroma[so + b] * wt.toFloat()
        }
        val invWSum = 1.0 / max(1e-6, wSum)
        val accCh = acc.chroma

        var bestCoarse = -1.0
        var bestP = pLo
        var p = pLo
        while (p <= pHi) {
            var dot = 0.0
            val aBase = p * BINS
            for (j in 0 until w * BINS) dot += accCh[aBase + j] * segW[j]
            val sc = dot * invWSum
            if (sc > bestCoarse) { bestCoarse = sc; bestP = p }
            p += COARSE_STEP_FRAMES
        }

        var secondCoarse = -1.0
        p = pLo
        while (p <= pHi) {
            if (abs(p - bestP) > PEAK_EXCLUDE_FRAMES) {
                var dot = 0.0
                val aBase = p * BINS
                for (j in 0 until w * BINS) dot += accCh[aBase + j] * segW[j]
                val sc = dot * invWSum
                if (sc > secondCoarse) secondCoarse = sc
            }
            p += COARSE_STEP_FRAMES
        }
        if (secondCoarse < 0.0) secondCoarse = bestCoarse - 0.2

        val r0 = max(pLo, bestP - 5)
        val r1 = min(pHi, bestP + 5)
        val vals = ArrayList<Double>(r1 - r0 + 2)
        var bestVal = -1.0
        var bestIdx = 0
        var rp = r0
        while (rp <= r1) {
            var dot = 0.0
            val aBase = rp * BINS
            for (j in 0 until w * BINS) dot += accCh[aBase + j] * segW[j]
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
        val lagS = ((r0 + bestIdx + subFrac) - i0) / LyricAudioAligner.FPS
        return Triple(lagS, bestVal, bestVal - secondCoarse)
    }

    /** 用单调不减的最长 y 链（patience sorting）挑出无回溯跳变的先验锚点。 */
    private fun longestNonDecreasingYs(anchors: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
        if (anchors.isEmpty()) return emptyList()
        val tailY = LongArray(anchors.size)
        val tailIdx = IntArray(anchors.size)
        val prev = IntArray(anchors.size) { -1 }
        var len = 0
        for (idx in anchors.indices) {
            val y = anchors[idx].second
            var lo = 0
            var hi = len - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (tailY[mid] <= y) lo = mid + 1 else hi = mid - 1
            }
            val pos = lo
            tailY[pos] = y
            prev[idx] = if (pos > 0) tailIdx[pos - 1] else -1
            tailIdx[pos] = idx
            if (pos == len) len++
        }
        val out = ArrayList<Pair<Long, Long>>(len)
        var cur = tailIdx[len - 1]
        while (cur >= 0) {
            out.add(anchors[cur])
            cur = prev[cur]
        }
        return out.asReversed()
    }

    private fun localCost(
        orig: com.ld.ktv.player.LyricAudioAligner.Features,
        acc: com.ld.ktv.player.LyricAudioAligner.Features,
        i: Int,
        j: Int
    ): Float {
        val wMin = min(orig.weights.getOrElse(i) { 0f }, acc.weights.getOrElse(j) { 0f })
        if (wMin < 0.18f) return 0.10f // 静音段对角走廉价值，避免 DTW 用跳步跨过静音造成起点漂移
        var dot = 0.0
        val oB = i * BINS
        val aB = j * BINS
        for (b in 0 until BINS) dot += orig.chroma[oB + b] * acc.chroma[aB + b]
        val chromaDist = (1.0 - dot).coerceIn(0.0, 2.0)
        val onDiff = abs(orig.onset.getOrElse(i) { 0f } - acc.onset.getOrElse(j) { 0f })
        return (chromaDist * 0.90 + onDiff * 0.08).toFloat()
    }

    /**
     * 稠密整曲对齐：orig = 参照特征，acc = 当前伴奏特征。
     */
    fun alignDense(
        orig: com.ld.ktv.player.LyricAudioAligner.Features,
        acc: com.ld.ktv.player.LyricAudioAligner.Features,
        loLagS: Double = -35.0,
        hiLagS: Double = 40.0,
        shouldStop: () -> Boolean = { false }
    ): DenseAlignResult? {
        val oDurS = orig.durationSec
        val windowDurS = 8.0
        val w = (windowDurS * LyricAudioAligner.FPS).roundToInt()
        if (orig.frames < w + 40 || acc.frames < w + 40 || oDurS < 25.0 || acc.frames < 40) return null

        val gl = LyricAudioAligner.align(orig, acc, loLagS, hiLagS, 8, 22.0)
        val hasCoarse = gl != null && abs(gl.offsetMs) < 32_000.0
        val coarseB = gl?.offsetMs?.div(1_000.0) ?: 0.0
        val coarseSlope = if (hasCoarse) (gl!!.scale - 1.0).coerceIn(-0.05, 0.05) else 0.0

        val wins = ArrayList<Win>(96)
        val hopS = 2.5
        val maxStart = (oDurS - windowDurS - 0.5).coerceAtLeast(1.0)
        var tS = min(1.5, maxStart * 0.05).coerceAtLeast(0.5)
        var count = 0
        while (tS <= maxStart && count < 96) {
            if (shouldStop()) return null
            val i0 = (tS * LyricAudioAligner.FPS).roundToInt()
            if (i0 + w <= orig.frames) {
                val predLag = coarseB + coarseSlope * tS
                var res = searchWindowLag(
                    orig, acc, i0, w,
                    round((tS + max(loLagS, predLag - 13.0)) * LyricAudioAligner.FPS).toInt(),
                    round((tS + min(hiLagS, predLag + 13.0)) * LyricAudioAligner.FPS).toInt()
                )
                if (res == null || res.second < 0.21) {
                    val wide = searchWindowLag(
                        orig, acc, i0, w,
                        round((tS + loLagS) * LyricAudioAligner.FPS).toInt(),
                        round((tS + hiLagS) * LyricAudioAligner.FPS).toInt()
                    )
                    if (wide != null && (res == null || wide.second > res.second + 0.02)) res = wide
                }
                if (res != null) {
                    val cxMs = ((tS + windowDurS * 0.5) * 1_000.0).toLong()
                    wins.add(Win(cxMs, res.first * 1_000.0, res.second, res.third))
                }
                count++
            }
            tS += hopS
        }
        if (wins.size < 4) return null
        val nEval = wins.size

        // 1) 可靠候选 -> 左右邻域中位数一致性过滤 -> LIS 单调 y 链
        val rel = wins.filter { it.cos >= 0.19 && (it.prom >= 0.015 || it.cos >= 0.32) }
        if (rel.size < 4) return null
        val consistent = ArrayList<Win>(rel.size)
        for (wIn in rel) {
            val leftLags = rel.filter { it.cxMs in (wIn.cxMs - 16_000L)..(wIn.cxMs - 1_000L) }.map { it.lagMs }
            val rightLags = rel.filter { it.cxMs in (wIn.cxMs + 1_000L)..(wIn.cxMs + 16_000L) }.map { it.lagMs }
            val okL = leftLags.isNotEmpty() && abs(wIn.lagMs - median(leftLags)) <= 600.0
            val okR = rightLags.isNotEmpty() && abs(wIn.lagMs - median(rightLags)) <= 600.0
            if (okL || okR || ((leftLags.isEmpty() || rightLags.isEmpty()) && wIn.prom >= 0.06)) consistent.add(wIn)
        }
        if (consistent.size < 4) return null
        val lis = longestNonDecreasingYs(consistent.map { Pair(it.cxMs, (it.cxMs + it.lagMs).roundToLong()) })
        if (lis.size < 4) return null

        // 先验 PiecewiseMapping：首锚点前与末锚点后按斜率 1 外推（PiecewiseMapping 本身已如此处理）
        val px = lis.map { it.first }.toLongArray()
        val py = lis.map { it.second }.toLongArray()
        val prior = LyricAudioAligner.PiecewiseMapping(px, py)

        // 2) 沿先验走廊跑全局允许插入/删除步的带状 DTW
        val nRows = orig.frames
        val band = 80 // ±4.0s
        val stride = 2 * band + 1
        val jStartArr = IntArray(nRows)
        for (r in 0 until nRows) {
            val expJ = (prior.mapTime((r * FRAME_MS).roundToLong()) / FRAME_MS).roundToInt()
            val center = expJ.coerceIn(band, max(band, acc.frames - 1 - band))
            jStartArr[r] = max(0, min(center - band, max(0, acc.frames - stride)))
        }

        // Gotoh 三状态仿射跳步 DP（滚动前一行代价数组 + 全量字节回溯表，峰值内存约 3MB）
        val inf = Float.POSITIVE_INFINITY
        val mPrev = FloatArray(stride) { inf }
        val xPrev = FloatArray(stride) { inf }
        val yPrev = FloatArray(stride) { inf }
        val mCurr = FloatArray(stride)
        val xCurr = FloatArray(stride)
        val yCurr = FloatArray(stride)
        val backM = ByteArray(nRows * stride)
        val backX = ByteArray(nRows * stride)
        val backY = ByteArray(nRows * stride)

        val exp0J = (prior.mapTime(0L) / FRAME_MS).roundToInt()
        for (col in 0 until stride) {
            val j = jStartArr[0] + col
            if (j < 0 || j >= acc.frames) continue
            val extra = if (abs(j - exp0J) <= 8) 0f else 3.0f
            mPrev[col] = localCost(orig, acc, 0, j) + extra
        }

        fun stateBest(prevArrM: FloatArray, prevArrX: FloatArray, prevArrY: FloatArray, col: Int): Pair<Float, Int> {
            val m = prevArrM[col]
            val x = prevArrX[col]
            val y = prevArrY[col]
            if (m <= x && m <= y) return Pair(m, 0)
            if (x <= y) return Pair(x, 1)
            return Pair(y, 2)
        }

        for (r in 1 until nRows) {
            if ((r and 255) == 0 && shouldStop()) return null
            java.util.Arrays.fill(mCurr, inf)
            java.util.Arrays.fill(xCurr, inf)
            java.util.Arrays.fill(yCurr, inf)
            val curStart = jStartArr[r]
            val prevStart = jStartArr[r - 1]
            val rowBase = r * stride

            for (col in 0 until stride) {
                val j = curStart + col
                if (j < 0 || j >= acc.frames) continue

                // M: (r-1, j-1) 对角步，可承接三种前态
                val cDiag = (j - 1) - prevStart
                if (cDiag in 0 until stride) {
                    val (pv, ps) = stateBest(mPrev, xPrev, yPrev, cDiag)
                    if (pv < inf) {
                        mCurr[col] = pv + localCost(orig, acc, r, j)
                        backM[rowBase + col] = ps.toByte()
                    }
                }

                // X: (1,0) 参照步（从 r-1 行同一 acc 位置 j 来）
                val cUp = j - prevStart
                if (cUp in 0 until stride) {
                    // open from M or Y（取较低者，记录来源以便回溯状态）
                    val mO = mPrev[cUp] + GAP_OPEN + GAP_EXT
                    val yO = yPrev[cUp] + GAP_OPEN + GAP_EXT
                    val xE = xPrev[cUp] + GAP_EXT
                    val bestOpen = min(mO, yO)
                    if (bestOpen <= xE) {
                        if (bestOpen < xCurr[col]) {
                            xCurr[col] = bestOpen
                            backX[rowBase + col] = (if (mO <= yO) 0 else 2).toByte()
                        }
                    } else if (xE < xCurr[col]) {
                        xCurr[col] = xE
                        backX[rowBase + col] = 1
                    }
                }

                // Y: (0,1) 伴奏步（同行左侧 col-1 已先算好）
                if (col > 0) {
                    val mO = mCurr[col - 1] + GAP_OPEN + GAP_EXT
                    val yE = yCurr[col - 1] + GAP_EXT
                    if (mO <= yE) {
                        if (mO < yCurr[col]) { yCurr[col] = mO; backY[rowBase + col] = 0 }
                    } else {
                        if (yE < yCurr[col]) { yCurr[col] = yE; backY[rowBase + col] = 1 }
                    }
                }
            }
            System.arraycopy(mCurr, 0, mPrev, 0, stride)
            System.arraycopy(xCurr, 0, xPrev, 0, stride)
            System.arraycopy(yCurr, 0, yPrev, 0, stride)
        }

        // 终态：在最后一行三状态中择优
        var endState = 0
        var endCol = -1
        var endScore = Float.POSITIVE_INFINITY
        val lastR = nRows - 1
        val lastStart = jStartArr[lastR]
        val expEndJ = (prior.mapTime((nRows - 1) * FRAME_MS.toLong()) / FRAME_MS).roundToInt()
        for (col in 0 until stride) {
            val j = lastStart + col
            val distPen = abs(j - expEndJ) * 0.01f
            val mS = mPrev[col] + distPen
            val xS = xPrev[col] + distPen
            val yS = yPrev[col] + distPen
            if (mS < endScore) { endScore = mS; endCol = col; endState = 0 }
            if (xS < endScore) { endScore = xS; endCol = col; endState = 1 }
            if (yS < endScore) { endScore = yS; endCol = col; endState = 2 }
        }
        if (endCol < 0 || endScore == inf) return null

        // 回溯三状态路径：M=(1,1) 对角，X=(1,0) 只走参照帧，Y=(0,1) 只走伴奏帧
        val minJRow = IntArray(nRows) { Int.MAX_VALUE }
        val maxJRow = IntArray(nRows) { Int.MIN_VALUE }
        var cr = lastR
        var cj = lastStart + endCol
        var st = endState
        var guard = 0
        val guardLimit = (orig.frames + acc.frames) * 5
        while (cr >= 0 && guard++ < guardLimit) {
            if (cj >= jStartArr[cr] && cj - jStartArr[cr] < stride) {
                if (cj < minJRow[cr]) minJRow[cr] = cj
                if (cj > maxJRow[cr]) maxJRow[cr] = cj
            }
            if (cr == 0) break
            val ccol = cj - jStartArr[cr]
            if (ccol !in 0 until stride) break
            when (st) {
                0 -> {
                    val code = backM[cr * stride + ccol].toInt()
                    cr -= 1; cj -= 1; st = code
                }
                1 -> {
                    val code = backX[cr * stride + ccol].toInt()
                    cr -= 1
                    st = when (code) { 0 -> 0; 1 -> 1; else -> 2 }
                }
                else -> {
                    val code = backY[cr * stride + ccol].toInt()
                    cj -= 1
                    st = if (code == 0) 0 else 2
                }
            }
            if (st !in 0..2) st = 0
        }

        val jForRow = FloatArray(nRows)
        var firstVisited = -1
        var lastVisited = -1
        for (row in 0 until nRows) {
            if (minJRow[row] != Int.MAX_VALUE && maxJRow[row] != Int.MIN_VALUE) {
                if (firstVisited < 0) firstVisited = row
                lastVisited = row
            }
        }
        if (firstVisited < 0) return null
        val firstJ = (minJRow[firstVisited] + maxJRow[firstVisited]) * 0.5f
        for (row in 0 until firstVisited) jForRow[row] = (firstJ - (firstVisited - row)).coerceAtLeast(0f)
        var curJ = firstJ
        for (row in firstVisited..nRows - 1) {
            if (minJRow[row] != Int.MAX_VALUE && maxJRow[row] != Int.MIN_VALUE) {
                curJ = (minJRow[row] + maxJRow[row]) * 0.5f
            }
            jForRow[row] = curJ
        }
        val lastJ = jForRow[lastVisited]
        for (row in lastVisited + 1 until nRows) jForRow[row] = (lastJ + (row - lastVisited)).coerceAtLeast(0f)

        // 3) 每 1s 采样锚点 + 3 点中值平滑（中值滤波不伤阶跃边沿，只去单点毛刺）
        val sampleRows = ArrayList<Int>()
        for (row in 0 until nRows step 20) sampleRows.add(row)
        if (sampleRows.last() != nRows - 1) sampleRows.add(nRows - 1)
        val xs = LongArray(sampleRows.size) { (sampleRows[it] * FRAME_MS).toLong() }
        val rawOff = DoubleArray(sampleRows.size) { idx ->
            (jForRow[sampleRows[idx]] - sampleRows[idx]) * FRAME_MS
        }
        val smOff = DoubleArray(rawOff.size)
        for (i in rawOff.indices) {
            if (i == 0 || i == rawOff.size - 1) smOff[i] = rawOff[i]
            else smOff[i] = median(listOf(rawOff[i - 1], rawOff[i], rawOff[i + 1]))
        }

        val outXs = ArrayList<Long>(xs.size)
        val outYs = ArrayList<Long>(xs.size)
        var prevY = 0L
        for (i in xs.indices) {
            var y = (xs[i] + smOff[i].roundToLong()).coerceAtLeast(0L)
            if (y < prevY) y = prevY
            if (outXs.isEmpty() || xs[i] > outXs.last()) {
                outXs.add(xs[i]); outYs.add(y)
                prevY = y
            }
        }
        if (outXs.size < 6) return null
        val mapping = LyricAudioAligner.PiecewiseMapping(outXs.toLongArray(), outYs.toLongArray())

        // 4) 用独立 8s 窗偏移残差评估置信度
        val residuals = ArrayList<Double>(nEval)
        val goodCos = ArrayList<Double>()
        var matchCount = 0
        for (wn in wins) {
            if (wn.cos < 0.18) continue
            val offByMap = mapping.mapTime(wn.cxMs) - wn.cxMs
            val resMs = abs(offByMap - wn.lagMs)
            residuals.add(resMs)
            if (resMs <= 500.0) { matchCount++; goodCos.add(wn.cos) }
        }
        if (residuals.isEmpty()) return null
        val fitMad = median(residuals)
        val support = matchCount.toDouble() / nEval.toDouble()
        val meanCos = if (goodCos.isNotEmpty()) goodCos.average() else 0.0
        val meanOff = outXs.indices.map { (outYs[it] - outXs[it]).toDouble() }.average()

        return DenseAlignResult(mapping, support, fitMad, meanCos, outXs.size, nEval, meanOff, 1)
    }
}
