package com.ld.ktv.player

import android.content.Context
import com.ld.ktv.util.DiagLog
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 广告伴奏「音频内容指纹」库（防换 BV / 换标题 / 换平台重复选到同一段广告音频）：
 * - 用户点「换伴奏」排除一条伴奏时，后台解码其前 ~28s 音频并下采样到 4kHz 波形存盘（单条约 210KB，最多保留 16 条）；
 * - 后续解析伴奏时，若当前候选时长与库中广告伴奏相近（±12s），快速解码候选前 ~28s 做波形互相关核验；
 * - 同一音频换标题/换账号搬运（哪怕换码率重新编码、音量缩放、±2s 内片头差）波形归一化相关系数极高；
 *   只要两段都在各自片头/中段差异很大则判定不同，不误伤同歌不同编曲。
 */
object AccompanimentFingerprintStore {

    const val FP_SR = 4_000
    private const val MAX_SEC = 26
    private const val MAX_ITEMS = 16
    private const val SP_FILE = "ldktv_ad_fp_index_v1"
    private const val KEY_ITEMS = "items"

    // 判定阈值（经真实音频跨码率/音量缩放与异编曲对比实测标定）
    @Volatile internal var enabledInTests: Boolean = false

    const val MIN_MEDIAN_NCC = 0.90
    const val MIN_MIN_CHUNK_NCC = 0.75

    data class StoredFp(val sourceKey: String, val durationMs: Long, val file: File)

    /** 把 12kHz 单声道 PCM 低通箱形抽取到 4kHz，最多保留前 MAX_SEC 秒。 */
    fun downsampleTo4k(pcm12k: FloatArray, sampleRate: Int = 12_000): FloatArray {
        if (pcm12k.isEmpty()) return FloatArray(0)
        val step = (sampleRate / FP_SR).coerceAtLeast(1)
        val outN = minOf(pcm12k.size / step, MAX_SEC * FP_SR)
        val out = FloatArray(outN)
        for (i in 0 until outN) {
            var sum = 0f
            val base = i * step
            for (k in 0 until step) sum += pcm12k[base + k]
            out[i] = sum / step
        }
        return out
    }

    private fun ncc(a: FloatArray, aOff: Int, b: FloatArray, bOff: Int, len: Int): Double {
        if (len < 64) return 0.0
        var ma = 0.0; var mb = 0.0
        for (i in 0 until len) { ma += a[aOff + i]; mb += b[bOff + i] }
        val inv = 1.0 / len
        ma *= inv; mb *= inv
        var num = 0.0; var va = 0.0; var vb = 0.0
        for (i in 0 until len) {
            val da = a[aOff + i] - ma
            val db = b[bOff + i] - mb
            num += da * db
            va += da * da
            vb += db * db
        }
        val den = sqrt(va * vb)
        return if (den > 1e-12) num / den else 0.0
    }

    // 任意 2 的幂长度原地复数 FFT（为互相关专用，表大小按 N 缓存）
    private var fftCosTab = FloatArray(0)
    private var fftSinTab = FloatArray(0)
    private var fftBitsTab = IntArray(0)

    @Synchronized
    private fun ensureTables(n: Int) {
        if (fftCosTab.size == n / 2) return
        val half = n / 2
        fftCosTab = FloatArray(half) { k -> kotlin.math.cos(2.0 * Math.PI * k / n).toFloat() }
        fftSinTab = FloatArray(half) { k -> -kotlin.math.sin(2.0 * Math.PI * k / n).toFloat() }
        var bits = 0
        while ((1 shl bits) < n) bits++
        fftBitsTab = IntArray(n) { i ->
            var r = 0
            var v = i
            repeat(bits) { r = (r shl 1) or (v and 1); v = v shr 1 }
            r
        }
    }

    private fun fftComplex(re: FloatArray, im: FloatArray, inverse: Boolean) {
        val n = re.size
        for (i in 0 until n) {
            val j = fftBitsTab[i]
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
                    val wr = fftCosTab[k]
                    val wi = if (inverse) -fftSinTab[k] else fftSinTab[k]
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
        if (inverse) {
            val invN = 1.0f / n
            for (i in 0 until n) { re[i] *= invN; im[i] *= invN }
        }
    }

    /** FFT 全延迟互相关找出最佳样本偏移 lag（a[i] 对齐 b[i + lag]），并用局部 NCC 精确到单样本。 */
    private fun bestLagFft(a: FloatArray, b: FloatArray, aS: Int, probeLen: Int, maxLag: Int): Int? {
        var n = 1
        while (n < a.size + b.size + probeLen) n = n shl 1
        if (n > 524_288) return null
        ensureTables(n)
        val reA = FloatArray(n); val imA = FloatArray(n)
        val reB = FloatArray(n); val imB = FloatArray(n)
        System.arraycopy(a, aS, reA, 0, probeLen)
        System.arraycopy(b, 0, reB, 0, minOf(b.size, n))
        fftComplex(reA, imA, false)
        fftComplex(reB, imB, false)
        // conj(FA) * FB
        val outR = FloatArray(n); val outI = FloatArray(n)
        for (k in 0 until n) {
            outR[k] = reB[k] * reA[k] + imB[k] * imA[k]
            outI[k] = imB[k] * reA[k] - reB[k] * imA[k]
        }
        reA.fill(0f); imA.fill(0f)
        fftComplex(outR, outI, true)
        val pLo = max(0, aS - maxLag)
        val pHi = minOf(b.size - probeLen, aS + maxLag)
        if (pHi <= pLo) return null
        var bestBp = pLo
        var bestVal = -Double.MAX_VALUE
        for (bp in pLo..pHi) {
            val v = outR[bp].toDouble()
            if (v > bestVal) { bestVal = v; bestBp = bp }
        }
        var bestLocal = -2.0
        var bestFinal = bestBp
        for (bp in max(0, bestBp - 24)..minOf(b.size - probeLen, bestBp + 24)) {
            val v = ncc(a, aS, b, bp, probeLen)
            if (v > bestLocal) { bestLocal = v; bestFinal = bp }
        }
        return bestFinal - aS
    }

    /**
     * 两段 4kHz 波形的相似度：FFT 精确全延迟对齐（±4s 内片头静音差），再在 5 个时间段测局部 NCC，
     * 返回 Pair(中位 NCC, 最低子段 NCC)。同音频重编码/增益变化/片头静音差 NCC≈1.0；混入人声广告段 NCC 骤降。
     */
    fun waveformSimilarity(a4k: FloatArray, b4k: FloatArray): Pair<Double, Double> {
        val probeLen = (6.0 * FP_SR).toInt()
        val aOff0 = (1.0 * FP_SR).toInt()
        if (a4k.size < (aOff0 + probeLen) || b4k.size < probeLen) return Pair(0.0, 0.0)
        val maxLag = (4.0 * FP_SR).toInt()
        val lag = bestLagFft(a4k, b4k, aOff0, probeLen, maxLag) ?: return Pair(0.0, 0.0)

        val chunkLen = (3.2 * FP_SR).toInt()
        val scores = ArrayList<Double>(5)
        val starts = doubleArrayOf(1.2, 5.5, 10.0, 14.5, 19.0)
        for (s in starts) {
            val aS = (s * FP_SR).toInt()
            val bS = aS + lag
            if (aS + chunkLen > a4k.size || bS < 0 || bS + chunkLen > b4k.size) continue
            var localBest = -2.0
            for (d in -24..24 step 4) {
                val bb = bS + d
                if (bb < 0 || bb + chunkLen > b4k.size) continue
                val v = ncc(a4k, aS, b4k, bb, chunkLen)
                if (v > localBest) localBest = v
            }
            scores.add(localBest)
        }
        if (scores.isEmpty()) return Pair(0.0, 0.0)
        scores.sort()
        return Pair(scores[scores.size / 2], scores.first())
    }

    private fun dir(context: Context): File =
        File(context.applicationContext.filesDir, "ad_acc_fp").apply { mkdirs() }

    private fun md5Hex(s: String): String {
        val md = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return md.joinToString("") { "%02x".format(it) }
    }

    private fun indexRaw(context: Context): MutableList<String> {
        val raw = context.applicationContext.getSharedPreferences(SP_FILE, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, "").orEmpty()
        return raw.split('\n').filter { it.isNotBlank() }.toMutableList()
    }

    private fun writeIndex(context: Context, lines: List<String>) {
        context.applicationContext.getSharedPreferences(SP_FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_ITEMS, lines.joinToString("\n")).apply()
    }

    fun hasAny(context: Context): Boolean = indexRaw(context).isNotEmpty()

    fun clearAll(context: Context) {
        runCatching {
            dir(context).listFiles()?.forEach { it.delete() }
            writeIndex(context, emptyList())
        }
    }

    /** 保存被拒广告伴奏的指纹（同 sourceKey 覆盖更新，超过 16 条按最旧淘汰）。 */
    @Synchronized
    fun save(context: Context, sourceKey: String, durationMs: Long, pcm4k: FloatArray) {
        if (pcm4k.size < 8 * FP_SR) return
        runCatching {
            val fileName = md5Hex("$sourceKey|${durationMs}") + ".fp"
            val d = dir(context)
            val target = File(d, fileName)
            val tmp = File(d, "$fileName.tmp")
            DataOutputStream(tmp.outputStream().buffered()).use { out ->
                out.writeLong(durationMs)
                out.writeInt(pcm4k.size)
                for (v in pcm4k) {
                    val s = (v.coerceIn(-1f, 1f) * 32000f).toInt()
                    out.writeShort(s)
                }
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)

            val lines = indexRaw(context).filterNot { it.split('\t').getOrNull(2) == fileName }.toMutableList()
            lines.add("$sourceKey\t$durationMs\t$fileName")
            while (lines.size > MAX_ITEMS) {
                val oldest = lines.removeAt(0)
                val fn = oldest.split('\t').getOrNull(2)
                if (fn != null) runCatching { File(d, fn).delete() }
            }
            writeIndex(context, lines)
            DiagLog.i("AD_FP_SAVED", "已保存广告伴奏声纹 key=$sourceKey durMs=$durationMs samples=${pcm4k.size} 库内共${lines.size}条")
        }
    }

    private fun loadAll(context: Context): List<StoredFp> {
        val d = dir(context)
        val out = ArrayList<StoredFp>()
        for (line in indexRaw(context)) {
            val parts = line.split('\t')
            if (parts.size < 3) continue
            val f = File(d, parts[2])
            if (f.exists() && f.length() > 1000L) out.add(StoredFp(parts[0], parts[1].toLongOrNull() ?: 0L, f))
        }
        return out
    }

    private fun readSamples(f: File): Triple<Long, Long, FloatArray>? = runCatching {
        DataInputStream(f.inputStream().buffered()).use { ins ->
            val dur = ins.readLong()
            val n = ins.readInt()
            if (n < 1000 || n > MAX_SEC * FP_SR + 16) return null
            val arr = FloatArray(n)
            for (i in 0 until n) arr[i] = ins.readShort() / 32000f
            Triple(dur, n.toLong(), arr)
        }
    }.getOrNull()

    /**
     * 检查候选伴奏波形是否命中库中已拉黑的广告音频（时长接近 ±12s 才比对，节省 CPU）。
     * 返回命中的历史广告 sourceKey，未命中返回 null。
     */
    @Synchronized
    fun findMatch(context: Context, candPcm4k: FloatArray, candDurMs: Long): String? {
        if (candPcm4k.size < 8 * FP_SR) return null
        for (fp in loadAll(context)) {
            if (candDurMs > 60_000L && fp.durationMs > 60_000L && abs(candDurMs - fp.durationMs) > 12_000L) continue
            val loaded = readSamples(fp.file) ?: continue
            val sim = waveformSimilarity(candPcm4k, loaded.third)
            DiagLog.i("AD_FP_CHECK", "候选 vs 历史广告 ${fp.sourceKey.take(24)} medianNcc=${"%.3f".format(sim.first)} minNcc=${"%.3f".format(sim.second)}")
            if (sim.first >= MIN_MEDIAN_NCC && sim.second >= MIN_MIN_CHUNK_NCC) {
                DiagLog.w("AD_FP_HIT", "候选伴奏与已拉黑广告伴奏音频高度一致，直接拒选 matched=${fp.sourceKey}")
                return fp.sourceKey
            }
        }
        return null
    }
}
