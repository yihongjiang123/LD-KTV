package com.ld.ktv.player

import com.ld.ktv.source.Lyric
import kotlin.math.abs

/**
 * 伴奏歌词时间轴基准规则（2.2.22）：
 *  - 市面原版/官方伴奏沿用原曲编曲结构，首句人声相对酷狗官方 KRC 时间轴通常只差 1~2 秒以内；
 *  - 因此伴奏歌词直接以「同版本、同歌手的酷狗官方 KRC 时间轴」为准，逐字曲线间隔绝不做分段拉伸；
 *  - 若存在可参考的首句时间（如部分对齐参考），只允许 ±2 秒内的整体平移，超出 ±2 秒视为异版参考，不平移。
 */
object OfficialKrcTimeline {
    const val MAX_OFFSET_MS = 2_000L

    /** 是否为逐字 KRC（过半数行带 krcCurve）。 */
    fun isKrc(lyric: Lyric?): Boolean {
        if (lyric == null || lyric.lines.isEmpty()) return false
        val krcLines = lyric.lines.count { it.krcCurve != null && it.krcCurve!!.isNotEmpty() }
        return krcLines * 2 >= lyric.lines.size
    }

    /** 按「伴奏与原唱首句差在 1~2 秒内」规律推算整体平移量；差值超过 ±2s 判定参考版本不符，返回 0。 */
    fun estimateOffsetMs(lyricFirstMs: Long, referenceFirstMs: Long): Long {
        if (lyricFirstMs < 0L || referenceFirstMs <= 0L) return 0L
        val diff = referenceFirstMs - lyricFirstMs
        return if (abs(diff) <= MAX_OFFSET_MS) diff else 0L
    }

    /** 把整首官方 KRC（行起止 + 逐字曲线所有时间戳）整体平移 offsetMs，逐字相对间隔保持不变。 */
    fun applyGlobalOffset(lyric: Lyric, offsetMs: Long): Lyric {
        if (lyric.isEmpty) return lyric
        val clamped = offsetMs.coerceIn(-MAX_OFFSET_MS, MAX_OFFSET_MS)
        return LyricAudioAligner.shiftLyric(lyric, 1.0, clamped.toDouble())
    }

    /**
     * 按「伴奏第 1 声响起时刻」推算整体平移量：
     * 伴奏第 1 声出现在伴奏文件开头 accFirstSoundMs（用户规律：一般在 1~2 秒内响起），
     * 原唱第 1 声在原曲 origFirstSoundMs；伴奏比原唱晚开始 offset 毫秒，整首官方 KRC 就整体加 offset 毫秒。
     * 若测得伴奏前导异常长（>5 秒，已不符合 1~2 秒规律）或数据无效，返回 0 不平移。
     */
    fun estimateOffsetFromOnset(accFirstSoundMs: Long, origFirstSoundMs: Long): Long {
        if (accFirstSoundMs < 0L || origFirstSoundMs < 0L) return 0L
        if (accFirstSoundMs > 5_000L || origFirstSoundMs > 8_000L) return 0L
        return (accFirstSoundMs - origFirstSoundMs).coerceIn(-MAX_OFFSET_MS, MAX_OFFSET_MS)
    }

    /**
     * 轻量 MP3 第 1 声探测：逐帧解码，一旦连续两个帧能量超过阈值立即返回首声毫秒时刻并停止（只解前 ~2 秒音频，不解整首）。
     * 返回 -1 表示在 maxProbeSec 内未检测到明显出声（或文件非 MP3/解码失败）。
     */
    internal fun detectFirstSoundMp3(file: java.io.File, maxProbeSec: Double = 8.0): Long {
        if (!file.exists() || file.length() <= 0L) return -1L
        if (!AudioPcmDecoder.looksLikeMp3(file)) return -1L
        val fis = java.io.FileInputStream(file)
        val bs = javazoom.jl.decoder.Bitstream(java.io.BufferedInputStream(fis, 64 * 1024))
        val dec = javazoom.jl.decoder.Decoder()
        return try {
            var consumedSamples = 0L
            var sampleRate = 44_100L
            var hotFrames = 0
            var firstHotStart = -1L
            while (true) {
                val h: javazoom.jl.decoder.Header = try { bs.readFrame() as javazoom.jl.decoder.Header } catch (_: Throwable) { break } ?: break
                val frameStartSamples = consumedSamples
                val sb = try { dec.decodeFrame(h, bs) as? javazoom.jl.decoder.SampleBuffer } catch (_: Throwable) { null }
                runCatching { bs.closeFrame() }
                if (sb != null) {
                    if (sb.sampleFrequency > 0) sampleRate = sb.sampleFrequency.toLong()
                    val ch = sb.channelCount.coerceAtLeast(1)
                    val raw = sb.buffer
                    val n = sb.bufferLength.coerceAtMost(raw.size)
                    val frames = n / ch
                    if (frames > 0) {
                        var acc = 0.0
                        var i = 0
                        while (i < n) {
                            val v = raw[i] / 32768.0
                            acc += v * v
                            i++
                        }
                        val rms = kotlin.math.sqrt(acc / frames)
                        val isSound = rms >= 0.012
                        val frameMs = frameStartSamples * 1000L / sampleRate
                        if (isSound) {
                            if (hotFrames == 0) firstHotStart = frameMs
                            hotFrames++
                            if (hotFrames >= 2) return (firstHotStart + 8L).coerceAtLeast(0L)
                        } else {
                            hotFrames = 0
                        }
                    }
                }
                consumedSamples += (h.frequency().let { sr -> if (sr > 0) (if (h.version() == javazoom.jl.decoder.Header.MPEG1) 1152L else 576L) else 1152L })
                if (consumedSamples * 1000L / sampleRate > maxProbeSec * 1000L) break
            }
            -1L
        } catch (_: Throwable) {
            -1L
        } finally {
            runCatching { bs.close() }
            runCatching { fis.close() }
        }
    }

    private val probeClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /** 只下载音频前 prefixBytes 字节（MP3 帧流前缀可独立解码），下满即主动断开，不等整首。 */
    internal fun downloadPrefix(url: String, headers: Map<String, String>, outFile: java.io.File, prefixBytes: Long = 2L * 1024 * 1024): java.io.File? {
        return try {
            val rb = okhttp3.Request.Builder().url(url).header("Range", "bytes=0-${prefixBytes - 1}")
            headers.forEach { (k, v) -> rb.header(k, v) }
            val call = probeClient.newCall(rb.build())
            call.execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body ?: return null
                body.byteStream().use { ins ->
                    java.io.FileOutputStream(outFile).use { fos ->
                        val buf = ByteArray(32 * 1024)
                        var total = 0L
                        while (total < prefixBytes) {
                            val want = minOf(buf.size.toLong(), prefixBytes - total).toInt()
                            val n = ins.read(buf, 0, want)
                            if (n < 0) break
                            fos.write(buf, 0, n)
                            total += n
                        }
                        if (total < 64 * 1024L) return null
                    }
                }
            }
            outFile
        } catch (_: Throwable) {
            runCatching { outFile.delete() }
            null
        }
    }

    /**
     * 并行探测伴奏与原唱「第 1 声时刻」并返回整体偏移毫秒；失败或超时返回 0（保持官方 KRC 原轴）。
     */
    fun probeFirstSoundOffsetMs(
        accUrl: String,
        accHeaders: Map<String, String>,
        origUrl: String,
        origHeaders: Map<String, String>,
        workDir: java.io.File,
        isCancelled: () -> Boolean
    ): Long {
        if (isCancelled() || Thread.currentThread().isInterrupted) return 0L
        val nano = System.nanoTime()
        val accF = java.io.File(workDir, "acc_probe_$nano.mp3")
        val origF = java.io.File(workDir, "orig_probe_$nano.mp3")
        val f1 = java.util.concurrent.FutureTask {
            if (downloadPrefix(accUrl, accHeaders, accF) != null) detectFirstSoundMp3(accF) else -1L
        }
        val f2 = java.util.concurrent.FutureTask {
            if (downloadPrefix(origUrl, origHeaders, origF) != null) detectFirstSoundMp3(origF) else -1L
        }
        try {
            Thread(f1, "probe-acc").apply { isDaemon = true }.start()
            Thread(f2, "probe-orig").apply { isDaemon = true }.start()
            val deadline = System.currentTimeMillis() + 22_000L
            while (!f1.isDone && System.currentTimeMillis() < deadline) {
                if (isCancelled() || Thread.currentThread().isInterrupted) { f1.cancel(true); f2.cancel(true); return 0L }
                Thread.sleep(50L)
            }
            while (!f2.isDone && System.currentTimeMillis() < deadline) {
                if (isCancelled() || Thread.currentThread().isInterrupted) { f1.cancel(true); f2.cancel(true); return 0L }
                Thread.sleep(50L)
            }
            val accMs = if (f1.isDone) runCatching { f1.get() }.getOrDefault(-1L) else -1L
            val origMs = if (f2.isDone) runCatching { f2.get() }.getOrDefault(-1L) else -1L
            val off = estimateOffsetFromOnset(accMs, origMs)
            com.ld.ktv.util.DiagLog.i("LYRIC_ONSET_PROBE", "首声探测伴奏=${accMs}ms 原唱=${origMs}ms 推算偏移=${off}ms")
            return off
        } catch (_: Throwable) {
            return 0L
        } finally {
            f1.cancel(true)
            f2.cancel(true)
            runCatching { accF.delete() }
            runCatching { origF.delete() }
        }
    }
}
