package com.ld.ktv.player

import android.content.Context
import com.ld.ktv.source.Track
import com.ld.ktv.util.DiagLog
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * 原唱-伴奏实测音频映射与映射磁盘缓存（2.2.23）。
 * 只在本模块内做后台 IO/解码，纯计算规则在 [VocalReferenceCalibrator]。
 */
object VocalReferenceAligner {

    private const val MAP_TTL_MS = 14L * 24L * 3600L * 1000L
    private const val MAX_DECODE_SEC = 150

    private val memLock = Any()
    private val memCache = LinkedHashMap<String, Pair<Long, VocalReferenceCalibrator.TimeMap>>()

    private fun cacheKey(accTrack: Track): String {
        val raw = AccompanimentAudioAligner.stableTrackKey(accTrack)
        val md = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return md.joinToString("") { "%02x".format(it) }.take(20)
    }

    private fun mapFile(context: Context, accTrack: Track): File {
        val dir = File(context.applicationContext?.filesDir ?: context.filesDir, "vocal_ref_maps").apply { mkdirs() }
        return File(dir, "${cacheKey(accTrack)}.json")
    }

    fun readCachedMap(context: Context, accTrack: Track): VocalReferenceCalibrator.TimeMap? {
        val key = cacheKey(accTrack)
        val now = System.currentTimeMillis()
        synchronized(memLock) {
            memCache[key]?.let { (ts, m) ->
                if (now - ts in 0 until MAP_TTL_MS) return m
                memCache.remove(key)
            }
        }
        val f = runCatching { mapFile(context, accTrack) }.getOrNull() ?: return null
        if (!f.exists() || f.length() <= 0L || f.length() > 4_096L) return null
        return try {
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            val ts = obj.optLong("ts", 0L)
            if (ts <= 0L || now - ts !in 0 until MAP_TTL_MS) return null
            val scale = obj.getDouble("scale")
            val b = obj.getDouble("b")
            if (scale !in 0.985..1.015 || kotlin.math.abs(b) > VocalReferenceCalibrator.MAX_ABS_MAP_OFFSET_MS) return null
            val map = VocalReferenceCalibrator.TimeMap(scale, b)
            synchronized(memLock) { memCache[key] = now to map }
            map
        } catch (_: Throwable) {
            null
        }
    }

    fun writeCachedMap(context: Context, accTrack: Track, map: VocalReferenceCalibrator.TimeMap) {
        val key = cacheKey(accTrack)
        val now = System.currentTimeMillis()
        synchronized(memLock) {
            memCache[key] = now to map
            while (memCache.size > 32) {
                val eldest = memCache.keys.firstOrNull() ?: break
                memCache.remove(eldest)
            }
        }
        runCatching {
            val f = mapFile(context, accTrack)
            f.writeText(JSONObject().put("scale", map.scale).put("b", map.interceptMs).put("ts", now).toString(), Charsets.UTF_8)
        }
    }

    /**
     * 实测「当前这条伴奏」与「当前这条原唱」的时间映射 t_acc = scale*t_orig + b：
     * 两路并行下载前缀/直读本地缓存并解码前 150s → 12kHz 特征 → 多窗色度互相关线性拟合；
     * 色度失败且耗时较短时退回首声差常数映射。任何失败返回 null，不抛异常。
     */
    fun measureTimeMap(
        context: Context,
        accTrack: Track,
        origTrack: Track,
        isCancelled: () -> Boolean
    ): VocalReferenceCalibrator.TimeMap? {
        val sameAudio = (accTrack.localFile != null && accTrack.localFile == origTrack.localFile) ||
            (accTrack.url.isNotBlank() && accTrack.url == origTrack.url)
        if (sameAudio) return VocalReferenceCalibrator.TimeMap.constant(0L)
        if (AccompanimentAudioAligner.isRobolectricEnvForAlign()) return null
        if (isCancelled() || Thread.currentThread().isInterrupted) return null

        val startMs = System.currentTimeMillis()
        val stop = { isCancelled() || Thread.currentThread().isInterrupted }
        val fAcc = FutureTask {
            val pcm = AccompanimentAudioAligner.downloadAudioPreview(
                context, accTrack.url, accTrack.headers, accTrack.localFile, MAX_DECODE_SEC, stop
            ) ?: return@FutureTask null
            if (stop()) null else LyricAudioAligner.extractFeatures(pcm.pcm, LyricAudioAligner.TARGET_SR)
        }
        val fOrig = FutureTask {
            val pcm = AccompanimentAudioAligner.downloadAudioPreview(
                context, origTrack.url, origTrack.headers, origTrack.localFile, MAX_DECODE_SEC, stop
            ) ?: return@FutureTask null
            if (stop()) null else LyricAudioAligner.extractFeatures(pcm.pcm, LyricAudioAligner.TARGET_SR)
        }
        try {
            Thread(fAcc, "vocal-cal-acc").apply { isDaemon = true }.start()
            Thread(fOrig, "vocal-cal-orig").apply { isDaemon = true }.start()
            val deadline = startMs + 18_000L
            while ((!fAcc.isDone || !fOrig.isDone) && System.currentTimeMillis() < deadline) {
                if (stop()) { fAcc.cancel(true); fOrig.cancel(true); return null }
                Thread.sleep(60L)
            }
            if (!fAcc.isDone || !fOrig.isDone) return null
            val accFeat = runCatching { fAcc.get(100L, TimeUnit.MILLISECONDS) }.getOrNull()
            val origFeat = runCatching { fOrig.get(100L, TimeUnit.MILLISECONDS) }.getOrNull()
            if (accFeat != null && origFeat != null && !stop()) {
                val res = runCatching {
                    LyricAudioAligner.align(origFeat, accFeat, loLagS = -35.0, hiLagS = 40.0, windowCount = 12, windowDurS = 20.0)
                }.getOrNull()
                val map = VocalReferenceCalibrator.timeMapFromAlign(res)
                DiagLog.i(
                    "VOCAL_CAL_MAP",
                    "色度映射 scale=${"%.5f".format(res?.scale ?: 0.0)} b=${"%.0f".format(res?.offsetMs ?: 0.0)}ms " +
                        "cos=${"%.2f".format(res?.meanCosine ?: 0.0)} fitMAD=${"%.0f".format(res?.fitMadMs ?: -1.0)}ms " +
                        "supp=${"%.2f".format(res?.supportRatio ?: 0.0)} usable=${map != null} costMs=${System.currentTimeMillis() - startMs}"
                )
                if (map != null) return map
            }

            // 兜底：色度特征不足但流程较快结束时，退回首声差（仅 http 流可 Range 下载探测）
            if (!stop() && System.currentTimeMillis() - startMs < 10_000L &&
                accTrack.url.startsWith("http") && origTrack.url.startsWith("http")
            ) {
                val off = runCatching {
                    OfficialKrcTimeline.probeFirstSoundOffsetMs(
                        accTrack.url, accTrack.headers, origTrack.url, origTrack.headers, context.cacheDir, stop
                    )
                }.getOrDefault(0L)
                if (off != 0L) {
                    DiagLog.i("VOCAL_CAL_MAP", "色度未达标，首声差兜底 offset=${off}ms")
                    return VocalReferenceCalibrator.TimeMap.constant(off)
                }
            }
            return null
        } catch (_: Throwable) {
            return null
        } finally {
            fAcc.cancel(true)
            fOrig.cancel(true)
        }
    }
}
