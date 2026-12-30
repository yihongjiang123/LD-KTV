package com.ld.ktv.player

import android.content.Context
import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.source.KugouSource
import com.ld.ktv.source.LrcParser
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricFallback
import com.ld.ktv.source.Track
import com.ld.ktv.source.VersionMatch
import com.ld.ktv.util.DiagLog
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 原曲/参照伴奏 vs 当前播放伴奏的声学对齐协调器（后台线程执行，失败绝不改动现有歌词）。
 *
 * 流程：
 * 1. 解码当前伴奏为 12kHz 单声道 PCM 并提取色度特征（伴奏本地缓存文件存在时直接解码，不重复下载）。
 * 2. 从酷狗拉参照候选（免费原曲 + 免费伴奏桥），逐个实测取链、下载压缩音频到临时文件、解码提取特征并做多窗 Chroma 互相关。
 * 3. 声学门槛通过后，取该参照 hash 自身绑定的逐字 KRC（严格按时长匹配候选、清洗脏行），按线性模型整体变换每一个逐字曲线时间戳，
 *    并通过文本相似度与平移后完整性门槛验证后才返回。任何环节失败均返回 null，由调用方保留当前歌词。
 */
object AccompanimentAudioAligner {

    data class Outcome(
        val lyric: Lyric,
        val scale: Double,
        val offsetMs: Double,
        val cosine: Double,
        val fitMadMs: Double,
        val refHash: String,
        val refTitle: String,
        val changed: Boolean = true
    )

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * 每次 compute 独立的任务控制句柄：只追踪并取消本任务自己的 OkHttp Call。
     * 旧实现用单个 AtomicReference 存 Call，并发任务会互相覆盖引用并误取消新任务的下载。
     */
    private class AlignTaskControl {
        @Volatile var cancelled: Boolean = false
        val calls: MutableSet<okhttp3.Call> = java.util.Collections.synchronizedSet(mutableSetOf())
        fun cancel() {
            cancelled = true
            val snap = synchronized(calls) { calls.toList() }
            snap.forEach { runCatching { it.cancel() } }
        }
    }

    private val currentControl = AtomicReference<AlignTaskControl?>(null)

    /** 测试环境注入 PCM 解码（桌面 JVM 无安卓硬解码器时用 ffmpeg 代替）；生产始终为 null，走 AudioPcmDecoder。 */
    @Volatile internal var decodeAudioForTest: ((File, Int, () -> Boolean) -> AudioPcmDecoder.Result?)? = null

    private fun Double.roundToLongSafe(): Long = kotlin.math.round(this).toLong()

    private fun decodePcm(file: File, maxSec: Int, isCancelled: () -> Boolean): AudioPcmDecoder.Result? =
        decodeAudioForTest?.invoke(file, maxSec, isCancelled) ?: AudioPcmDecoder.decodeMono12k(file, maxSec, isCancelled)

    /** 下载音频预览（用于指纹库比对/拉黑提取）并解码前 maxSecDecode 秒 12kHz PCM；失败返回 null，临时文件自动清理。 */
    internal fun downloadAudioPreview(
        context: Context,
        url: String,
        headers: Map<String, String>,
        localFile: File?,
        maxSecDecode: Int,
        isCancelled: () -> Boolean = { false }
    ): AudioPcmDecoder.Result? {
        val tmpDir = File((context.applicationContext ?: context).cacheDir, "ad_fp_tmp").apply { mkdirs() }
        val local = localFile?.takeIf { it.exists() && it.length() > 0L }
            ?: if (url.startsWith("/")) File(url).takeIf { it.exists() && it.length() > 0L } else null
        val srcFile: File = local ?: run {
            val tmp = File(tmpDir, "prev_${System.nanoTime()}.audio")
            downloadToFile(url, headers, tmp, 14L * 1024 * 1024, isCancelled) ?: run {
                runCatching { tmp.delete() }
                return null
            }
        }
        return try {
            decodePcm(srcFile, maxSecDecode, isCancelled)
        } finally {
            if (srcFile != local) runCatching { srcFile.delete() }
        }
    }

    internal fun isRobolectricEnvForAlign(): Boolean = runCatching {
        Class.forName("org.robolectric.RobolectricTestRunner") != null
    }.getOrDefault(false)

    fun cancelActiveDownload() {
        currentControl.getAndSet(null)?.cancel()
    }

    fun alignedCacheScope(accTrack: Track): String {
        val key = stableTrackKey(accTrack)
        return "v2230_offkrc_${key.hashCode().toLong() and 0xffffffffL}_${accTrack.kind.name}"
    }

    fun stableTrackKey(track: Track): String {
        val hint = track.lyricHint
        if (track.sourceId == "bilibili" || hint?.sourceId == "bilibili") {
            val bvid = hint?.id?.takeIf { it.startsWith("BV") } ?: Regex("""(BV[0-9A-Za-z]{10})""").find(track.url)?.groupValues?.get(1)
            if (!bvid.isNullOrBlank()) {
                // B站同一 BV 可能分多 P：取 upgcxcode 路径中的 cid 目录段区分不同分 P（不取末尾音质码，避免切码率后缓存失效）
                val path = track.url.substringBefore('?')
                val cidSeg = if ("/upgcxcode/" in path) {
                    path.substringAfter("/upgcxcode/").trimEnd('/').split('/').getOrNull(2)
                } else null
                val cidPart = cidSeg?.takeIf { seg -> seg.isNotBlank() && seg.all { c -> c.isDigit() } } ?: ""
                return "bili_${bvid}_$cidPart".trimEnd('_')
            }
        }
        if (!hint?.id.isNullOrBlank()) return "${track.sourceId}_${hint?.id}"
        return "${track.sourceId}_${track.url.substringBefore('?').takeLast(120)}"
    }

    private fun downloadToFile(
        url: String,
        headers: Map<String, String>,
        target: File,
        maxBytes: Long,
        isCancelled: () -> Boolean,
        control: AlignTaskControl = AlignTaskControl()
    ): File? {
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: url.take(30)
        val stopped = { control.cancelled || isCancelled() || Thread.currentThread().isInterrupted }
        for (attempt in 1..2) {
            if (stopped()) return null
            val attemptStart = System.currentTimeMillis()
            val tmp = File(target.parentFile, target.name + ".part$attempt")
            runCatching { tmp.delete() }
            val call = downloadClient.newCall(
                Request.Builder().url(url).apply {
                    header("User-Agent", headers["User-Agent"] ?: Http.UA)
                    headers.forEach { (k, v) -> header(k, v) }
                }.build()
            )
            control.calls.add(call)
            var total = 0L
            var failReason = ""
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) {
                        failReason = "httpCode=${resp.code}"
                        return@use
                    }
                    val body = resp.body
                    if (body == null) {
                        failReason = "emptyBody"
                        return@use
                    }
                    body.byteStream().use { input ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                if (stopped()) {
                                    call.cancel()
                                    failReason = "cancelled"
                                    break
                                }
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > maxBytes) {
                                    failReason = "overMaxBytes"
                                    break
                                }
                                out.write(buf, 0, n)
                            }
                        }
                    }
                }
                if (failReason.isEmpty()) {
                    when {
                        tmp.length() < 64 * 1024L -> failReason = "tooSmallBytes=${tmp.length()}"
                        !CacheManagerLikeAudioCheck.looksAudio(tmp) -> failReason = "htmlOrInvalidHeader"
                    }
                }
            } catch (t: Throwable) {
                failReason = if (stopped()) "cancelled" else "${t.javaClass.simpleName}:${t.message}"
            } finally {
                // 注意：此处绝不能删除 tmp！失败文件统一在下方部分挽救判定之后再删，否则超时前缀会被提前清掉
                control.calls.remove(call)
            }
            if (failReason == "cancelled" || stopped()) {
                DiagLog.i("LYRIC_AC_DL_CANCEL", "伴奏/参照下载随任务取消结束 attempt=$attempt host=$host bytes=$total")
                runCatching { tmp.delete() }
                return null
            }
            // 慢 CDN 流式下载超时但已落盘较大前缀（MP3/AAC 帧流可直接解码前缀），挽救已下载部分供对齐使用，不再整体丢弃重下
            val isTimeoutFail = failReason.contains("timeout", ignoreCase = true) || failReason.contains("InterruptedIOException")
            // 仅 MP3 支持任意字节前缀独立解码；残缺 m4a/MP4 缺尾部 moov 索引解不出，直接放弃避免空耗
            if (isTimeoutFail && tmp.length() >= 1_200_000L && AudioPcmDecoder.looksLikeMp3(tmp)) {
                val partKb = tmp.length() / 1024L
                if (target.exists()) target.delete()
                if (tmp.renameTo(target)) {
                    DiagLog.i("LYRIC_AC_DL_PARTIAL", "下载超时但已落盘${partKb}KB前缀，保留用于声学对齐 host=$host")
                    return target
                }
            }
            if (failReason.isEmpty()) {
                if (target.exists()) target.delete()
                if (tmp.renameTo(target)) return target
                failReason = "renameFailed"
            }
            runCatching { tmp.delete() }
            DiagLog.w("LYRIC_AC_DL_FAIL", "伴奏/参照下载失败 attempt=$attempt host=$host reason=$failReason bytes=$total ms=${System.currentTimeMillis() - attemptStart}")
            if (failReason.startsWith("httpCode=4") && !failReason.startsWith("httpCode=408") && !failReason.startsWith("httpCode=429")) break
            if (attempt == 1 && !stopped()) Thread.sleep(400L)
        }
        return null
    }

    /** 简单文件头校验（非 HTML 验证页/文本响应），避免下到风控页还送进解码器空耗 35s。 */
    private object CacheManagerLikeAudioCheck {
        fun looksAudio(f: File): Boolean {
            return try {
                f.inputStream().use { ins ->
                    val head = ByteArray(256)
                    val n = ins.read(head)
                    if (n <= 0) return false
                    val s = String(head, 0, n, Charsets.ISO_8859_1).trimStart()
                    if (s.startsWith("<!DOCTYPE", ignoreCase = true) || s.startsWith("<html", ignoreCase = true)) return false
                    true
                }
            } catch (_: Throwable) { false }
        }
    }

    /**
     * 用参照音频自身的谱通量起音包络核验 KRC 是否贴合该音频（峰值显著性 margin 筛选 + 最佳偏移 bestD 供排序）。
     * 不改变 KRC 原时间戳（鼓点起音与人声咬字存在相位差，整体移动反而会拉偏专业标注好的 KRC）。
     * 已通过脉冲标定谱通量峰值帧起点约在真实起音前 100ms，故取 onset 索引 (t - 100)/50。
     */
    private data class KrcOnsetCheck(val lyric: Lyric, val margin: Double, val bestD: Int)

    private fun snapKrcToRefOnset(krc: Lyric, f: LyricAudioAligner.Features): KrcOnsetCheck? {
        val ts = ArrayList<Int>(300)
        for (ln in krc.lines) {
            val c = ln.krcCurve
            if (c == null || c.size < 2) {
                if (ln.timeMs > 0L) ts.add(ln.timeMs.toInt())
                continue
            }
            var prevP = -1
            for (packed in c) {
                val p = (packed and 0xFFFFFFFFL).toInt()
                val t = (packed ushr 32).toInt()
                if (p > prevP && t > 0) ts.add(t)
                prevP = p
            }
        }
        if (ts.size < 40) return null
        val step = max(1, ts.size / 180)
        val sample = ts.filterIndexed { idx, _ -> idx % step == 0 }

        fun scoreAt(dMs: Int): Double {
            var s = 0.0
            var n = 0
            for (t in sample) {
                val idx = ((t + dMs - 100) / 50).toInt()
                if (idx in 1 until f.onset.size - 1) {
                    val v = max(f.onset[idx], max(f.onset[idx - 1], f.onset[idx + 1]))
                    s += v.toDouble()
                    n++
                }
            }
            return if (n > 0) s / n else 0.0
        }

        var bestD = 0
        var bestS = -99.0
        var sumS = 0.0
        var cnt = 0
        var shift = -2_400
        while (shift <= 2_400) {
            val sc = scoreAt(shift)
            sumS += sc
            cnt++
            if (sc > bestS) { bestS = sc; bestD = shift }
            shift += 50
        }
        val meanS = if (cnt > 0) sumS / cnt else 0.0
        val margin = bestS - meanS
        // 排除搜索边缘峰值（真偏移若超出 ±2.4s 说明多半配错版本）与无明显峰值假 KRC
        if (margin < 0.12 || bestS < 0.42) {
            DiagLog.i("LYRIC_AC_KRC_ONSET_REJ", "KRC 在参照音频起音峰值不显著 bestD=$bestD bestS=${"%.2f".format(bestS)} margin=${"%.2f".format(margin)}，弃用该候选")
            return null
        }
        // 不改 KRC 原时间戳（鼓点谱通量与人声咬字起点存在天然相位差，整体平移会引入新偏差）；只返回原始 KRC 供排序用
        DiagLog.i("LYRIC_AC_KRC_ONSET_INFO", "KRC 参照起音核验 margin=${"%.2f".format(margin)} bestD=$bestD")
        return KrcOnsetCheck(krc, margin, bestD)
    }

    fun compute(
        context: Context,
        target: Song,
        accTrack: Track,
        effAudioDurMs: Long,
        queryTitle: String,
        querySinger: String,
        currentLyric: Lyric,
        kgSource: KugouSource,
        totalBudgetMs: Long = 55_000L,
        isCancelled: () -> Boolean = { false }
    ): Outcome? {
        val startAt = System.currentTimeMillis()
        val deadline = startAt + totalBudgetMs
        val appCtx = context.applicationContext ?: context
        val tmpDir = File(appCtx.cacheDir, "lyric_align_tmp").apply { mkdirs() }
        tmpDir.listFiles()?.forEach { f ->
            if (System.currentTimeMillis() - f.lastModified() > 15 * 60_000L) runCatching { f.delete() }
        }

        val createdFiles = ArrayList<File>()
        val control = AlignTaskControl().also { currentControl.set(it) }
        // 一旦本任务发现切歌/换伴奏/线程中断，立刻取消自己名下的全部在途下载，绝不影响其他任务
        val shouldStop: () -> Boolean = {
            val c = control.cancelled || isCancelled() || Thread.currentThread().isInterrupted
            if (c) control.cancel()
            c
        }
        val decodeMaxSec = 90

        try {
            if (shouldStop()) return null
            val local = accTrack.localFile?.takeIf { it.exists() && it.length() > 0L }
                ?: File(accTrack.url).takeIf { accTrack.url.startsWith("/") && it.exists() && it.length() > 0L }
            val accFile: File = local ?: run {
                val accTmp = File(tmpDir, "acc_${System.nanoTime()}.audio").also { createdFiles.add(it) }
                downloadToFile(accTrack.url, accTrack.headers, accTmp, 32L * 1024 * 1024, shouldStop, control) ?: run {
                    if (shouldStop()) DiagLog.i("LYRIC_AC_ALIGN_CANCEL", "伴奏下载随任务取消结束")
                    else DiagLog.w("LYRIC_AC_ALIGN_SKIP", "伴奏音频下载失败，放弃声学对齐")
                    return null
                }
            }
            DiagLog.i("LYRIC_AC_STAGE", "伴奏文件就绪 size=${accFile.length() / 1024}KB local=${local != null}，开始解码 ${decodeMaxSec}s 窗口")
            val decodedAcc = decodePcm(accFile, decodeMaxSec, shouldStop) ?: run {
                if (shouldStop()) DiagLog.i("LYRIC_AC_ALIGN_CANCEL", "伴奏解码随任务取消结束")
                else DiagLog.w("LYRIC_AC_ALIGN_SKIP", "伴奏音频解码失败(返回null)，放弃声学对齐")
                return null
            }
            val expectedAccDurMs = maxOf(effAudioDurMs, accTrack.lyricHint?.durationMs?.takeIf { it > 30_000L } ?: 0L)
            // 允许超时的部分前缀参与对齐（至少解出 90s 且不低于预期 45%），完整解码或达到 280s 上限均视为完整
            if (decodedAcc.durationMs < 55_000L || (!decodedAcc.isComplete && expectedAccDurMs > 120_000L &&
                    decodedAcc.durationMs < (expectedAccDurMs * 0.25).toLong())
            ) {
                DiagLog.w("LYRIC_AC_ALIGN_SKIP", "伴奏解码不完整拒绝按短时长对齐 decodedMs=${decodedAcc.durationMs} expectedMs=$expectedAccDurMs complete=${decodedAcc.isComplete}")
                return null
            }
            val accDecodedDurMs = decodedAcc.durationMs
            if (isCancelled() || Thread.currentThread().isInterrupted) return null
            val ca = LyricAudioAligner.extractFeatures(decodedAcc.pcm, LyricAudioAligner.TARGET_SR) ?: return null
            val accDurMs = maxOf(expectedAccDurMs.takeIf { it > 30_000L } ?: 0L, accDecodedDurMs)
            DiagLog.i("LYRIC_AC_ALIGN", "伴奏特征就绪 durMs=$accDecodedDurMs frames=${ca.frames} 准备搜索参照原曲")

            val pureBase = LyricFallback.cleanBaseTitle(queryTitle).ifBlank { LyricFallback.cleanBaseTitle(target.name) }
            val singer = querySinger.ifBlank { target.singer }
            val hintTitle = accTrack.lyricHint?.name.orEmpty()
            val hintText = "${accTrack.lyricHint?.extra?.get("srcTitle").orEmpty()} $hintTitle ${accTrack.lyricHint?.album.orEmpty()}"
            val accLive = VersionMatch.isLive(hintText) || hintText.contains("Live", ignoreCase = true)

            val versionHint = listOfNotNull(
                accTrack.lyricHint?.extra?.get("srcTitle"),
                hintTitle.takeIf { it.isNotBlank() },
                accTrack.lyricHint?.album
            ).filter { it.isNotBlank() }.joinToString(" ")
            val refItems = kgSource.findAlignmentRefItems(pureBase, singer, accDurMs, accLive, versionHint)
            DiagLog.i("LYRIC_AC_ALIGN", "参照候选数=${refItems.size} accLive=$accLive pureBase=$pureBase")

            val currentText = currentLyric.lines.joinToString("") { it.text }
            val curFirstT = currentLyric.lines.firstOrNull()?.timeMs ?: 0L
            var bestVocal: Outcome? = null
            var bestVocalScore = -1.0
            var bestBridge: Outcome? = null
            var bestBridgeScore = -1.0
            var acousticTried = 0
            val maxAcousticTried = 8

            for (item in refItems) {
                if (shouldStop()) return null
                if (acousticTried >= maxAcousticTried) break
                val remain = deadline - System.currentTimeMillis()
                if (remain < 8_000L) break

                DiagLog.i("LYRIC_AC_REF_TRY", "尝试参照候选 ${item.title.take(20)} remainMs=${(deadline - System.currentTimeMillis()).coerceAtLeast(0L)} tried=$acousticTried")
                val playable = kgSource.playableUrlAndHeadersForHash(item.hash, item.durationSec) ?: continue
                val refTmp = File(tmpDir, "ref_${item.hash.take(8)}_${System.nanoTime()}.audio").also { createdFiles.add(it) }
                DiagLog.i("LYRIC_AC_STAGE", "参照音源地址就绪，开始下载 ref=${item.hash.take(8)}")
                val dl = downloadToFile(playable.first, playable.second, refTmp, 28L * 1024 * 1024, shouldStop, control)
                if (dl == null || shouldStop()) continue

                DiagLog.i("LYRIC_AC_STAGE", "参照音频下载完成 size=${dl.length() / 1024}KB，开始解码与特征提取")
                val dec = decodePcm(dl, decodeMaxSec, shouldStop)
                runCatching { dl.delete() }
                if (dec == null || dec.durationMs < 45_000L) continue
                val co = LyricAudioAligner.extractFeatures(dec.pcm, LyricAudioAligner.TARGET_SR)
                acousticTried++
                if (co == null) continue

                val dense = DenseLyricAligner.alignDense(co, ca, shouldStop = shouldStop)
                val mapping: LyricAudioAligner.PiecewiseMapping
                val meanCos: Double
                val fitMad: Double
                val supp: Double
                val engine: String
                if (dense != null && dense.isAcceptable()) {
                    mapping = dense.mapping
                    meanCos = dense.meanCosine
                    fitMad = dense.fitMadMs
                    supp = dense.supportRatio
                    engine = "denseDTW(seg=${dense.segmentCount})"
                } else {
                    val pw = LyricAudioAligner.alignPiecewise(co, ca)
                    if (pw != null && pw.isAcceptable()) {
                        mapping = pw.mapping
                        meanCos = pw.meanCosine
                        fitMad = pw.fitMadMs
                        supp = pw.supportRatio
                        engine = "piecewise"
                    } else {
                        val gl = LyricAudioAligner.align(co, ca)
                        if (gl == null || !gl.isAcceptable()) {
                            DiagLog.i("LYRIC_AC_ALIGN_REJ", "参照 ${item.title.take(18)} dense/pw/global 声学闸均未过 dense=${dense?.let { "${it.fitMadMs.toInt()}ms/${it.supportRatio}" }} pw=${pw?.fitMadMs?.toInt()}")
                            continue
                        }
                        val maxRefMs = (co.durationSec * 1_000.0).toLong().coerceAtLeast(10_000L)
                        val bMs = gl.offsetMs.roundToLongSafe()
                        mapping = LyricAudioAligner.PiecewiseMapping(
                            longArrayOf(0L, maxRefMs),
                            longArrayOf(bMs, (maxRefMs * gl.scale + gl.offsetMs).roundToLongSafe())
                        )
                        meanCos = gl.meanCosine
                        fitMad = gl.fitMadMs
                        supp = gl.supportRatio
                        engine = "globalLinear"
                    }
                }

                val krcBudget = min(4_500L, (deadline - System.currentTimeMillis() - 1_500L).coerceAtLeast(0L))
                if (krcBudget < 1_200L) break
                val krcCandsRaw = kgSource.lyricKrcCandidatesForAlignment(
                    audioHash = item.hash,
                    expectedSinger = item.singer.ifBlank { singer },
                    targetBaseTitle = pureBase,
                    exactAudioDurMs = dec.durationMs,
                    budgetMs = krcBudget
                )
                if (krcCandsRaw.isEmpty()) {
                    DiagLog.i("LYRIC_AC_ALIGN_KRC_MISS", "参照 ${item.title.take(18)} 声学过($engine)但无合规绑定KRC cos=$meanCos")
                    continue
                }
                // 先用参照音频起音包络逐个校准候选 KRC 并淘汰不贴合参照音频的候选，再按起音显著度 + 时长差精选
                data class ScoredKrc(val krc: Lyric, val durDiff: Long, val margin: Double, val bestD: Int)
                val snappedCands = ArrayList<ScoredKrc>(krcCandsRaw.size)
                for ((k, d) in krcCandsRaw.take(5)) {
                    if (isCancelled() || Thread.currentThread().isInterrupted) return null
                    val sn = snapKrcToRefOnset(k, co)
                    if (sn != null) snappedCands.add(ScoredKrc(sn.lyric, d, sn.margin, sn.bestD))
                }
                val krcCands = snappedCands.sortedByDescending {
                    it.margin * 0.5 + (if (abs(it.bestD) <= 150) 0.25 else 0.0) - minOf(it.durDiff, 60_000L) / 80_000.0
                }.take(3)

                for (scKrc in krcCands) {
                    val krc = scKrc.krc
                    val durDiff = scKrc.durDiff
                    val onsetMargin = scKrc.margin
                    val mapped = LyricAudioAligner.mapLyric(krc, mapping)
                    val curveLines = mapped.lines.count { it.krcCurve != null && it.krcCurve.size >= 2 }
                    if (curveLines * 2 < mapped.lines.size) continue
                    if (!LrcParser.isCompleteForAudio(mapped.lines, accDurMs)) continue
                    val firstSt = mapped.lines.firstOrNull()?.timeMs ?: 0L
                    val lastSt = mapped.lines.lastOrNull()?.timeMs ?: 0L
                    if (firstSt < 0L || firstSt > (accDurMs * 0.65).toLong() || lastSt > accDurMs) continue
                    val tsim = LyricAudioAligner.textSimilarity(mapped.lines.joinToString("") { it.text }, currentText)
                    val minTextSim = if (item.isAccompanimentBridge) 0.66 else if (durDiff <= 4_000L) 0.45 else 0.62
                    if (tsim < minTextSim) {
                        DiagLog.i("LYRIC_AC_ALIGN_KRC_TSIM", "跳过文本贴合度不足候选 bridge=${item.isAccompanimentBridge} tsim=${"%.2f".format(tsim)} min=$minTextSim")
                        continue
                    }

                    val useLyric = mapped
                    val curveRatio = curveLines.toDouble() / mapped.lines.size.coerceAtLeast(1)
                    val engineBonus = if (dense != null && dense.isAcceptable()) 0.04 else 0.0
                    val shiftPenalty = if (abs(scKrc.bestD) <= 200) 0.0 else min(0.05, abs(scKrc.bestD) / 50_000.0)
                    val score = meanCos * 0.40 + supp * 0.22 + min(1.0, tsim) * 0.14 + curveRatio * 0.10 + engineBonus +
                        min(0.06, onsetMargin * 0.10) - shiftPenalty - min(0.04, durDiff / 3_000_000.0)
                    val out = Outcome(useLyric, 1.0, firstSt.toDouble(), meanCos, fitMad, item.hash, item.title, changed = true)
                    if (item.isAccompanimentBridge) {
                        if (score > bestBridgeScore) { bestBridgeScore = score; bestBridge = out }
                    } else {
                        if (score > bestVocalScore) { bestVocalScore = score; bestVocal = out }
                        if (engine.startsWith("denseDTW") && meanCos >= 0.28 && supp >= 0.55 && fitMad <= 45.0 &&
                            tsim >= 0.50 && durDiff <= 5_000L && onsetMargin >= 0.16
                        ) {
                            DiagLog.i("LYRIC_AC_ALIGN_OK", "原唱稠密DTW强匹配采用 $engine ref=${item.title.take(20)} cos=${"%.2f".format(meanCos)} fitMAD=${fitMad.toInt()}ms supp=${"%.2f".format(supp)} 首句 ${curFirstT}->${mapped.lines.firstOrNull()?.timeMs} 逐字曲线行=$curveLines")
                            return out
                        }
                    }
                }
            }

            // 原唱 KRC 组优先（伴奏桥 KTV KRC 只作无人唱 KRC 可用时的兜底），绝不让器乐间更高余弦盖掉人声逐字质量
            val b = bestVocal ?: bestBridge
            if (b != null) {
                DiagLog.i("LYRIC_AC_ALIGN_OK", "择优采用逐字映射(${if (bestVocal != null) "原唱KRC" else "伴奏桥KRC兜底"}) ref=${b.refTitle.take(20)} cos=${b.cosine} fitMAD=${b.fitMadMs}ms 首句 ${curFirstT}->${b.lyric.lines.firstOrNull()?.timeMs}")
            } else {
                if (isCancelled() || Thread.currentThread().isInterrupted) return null
                DiagLog.i("LYRIC_AC_ALIGN_NONE", "无达标参照，保持现网歌词不动 acousticTried=$acousticTried")
            }
            return b
        } catch (t: Throwable) {
            DiagLog.w("LYRIC_AC_ALIGN_ERR", "声学对齐异常结束 ${t.javaClass.simpleName}:${t.message}")
            return null
        } finally {
            currentControl.compareAndSet(control, null)
            for (f in createdFiles) runCatching { f.delete() }
        }
    }
}
