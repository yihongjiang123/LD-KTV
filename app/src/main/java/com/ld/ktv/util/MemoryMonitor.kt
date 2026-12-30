package com.ld.ktv.util

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Debug
import android.os.Handler
import android.os.Looper
import com.ld.ktv.net.Async
import com.ld.ktv.cache.CacheManager
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 轻量内存监控：单主线程 Handler 每 15 秒采一次（不另开常驻线程），
 * 系统可用内存过低或 Java 堆占用过高时主动清理图片/MV 非必要缓存、取消后台任务并节流 GC。
 */
object MemoryMonitor {

    data class Snapshot(
        val availMemMb: Long,
        val totalMemMb: Long,
        val systemLowMemory: Boolean,
        val javaUsedMb: Long,
        val javaMaxMb: Long,
        val nativeHeapMb: Long,
        val pssMb: Long
    )

    private val listeners = CopyOnWriteArrayList<(Snapshot) -> Unit>()
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var started = false
    @Volatile private var lastLow: Boolean = false
    @Volatile private var lowSnapshot: Snapshot? = null
    private var appContext: Context? = null
    private var lastLogAt = 0L
    private var lastGcAt = 0L

    private val callbacks = object : ComponentCallbacks2 {
        override fun onConfigurationChanged(newConfig: Configuration) = Unit
        override fun onLowMemory() = triggerCleanup("onLowMemory", true)
        override fun onTrimMemory(level: Int) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
                triggerCleanup("onTrimMemory:$level", level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            }
        }
    }

    private val periodic = object : Runnable {
        override fun run() {
            appContext?.let { sample(it, forceLog = false) }
            if (started) handler.postDelayed(this, 15_000L)
        }
    }

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        appContext = context.applicationContext
        DiagLog.init(appContext!!)
        runCatching { appContext!!.registerComponentCallbacks(callbacks) }
        handler.postDelayed(periodic, 10_000L)
        DiagLog.i("MEM_MONITOR", "started interval=15s thresholdAvail=48MB")
    }

    fun addListener(l: (Snapshot) -> Unit) = listeners.addIfAbsent(l)
    fun removeListener(l: (Snapshot) -> Unit) = listeners.remove(l)

    fun snapshot(context: Context?): Snapshot {
        val rt = Runtime.getRuntime()
        val mi = ActivityManager.MemoryInfo()
        val am = context?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        runCatching { am?.getMemoryInfo(mi) }
        val totalMb = if (mi.totalMem > 0) mi.totalMem / (1024 * 1024) else 400L
        val availMb = if (mi.availMem > 0) mi.availMem / (1024 * 1024) else totalMb / 2
        return Snapshot(
            availMemMb = availMb,
            totalMemMb = totalMb,
            systemLowMemory = mi.lowMemory,
            javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024),
            javaMaxMb = rt.maxMemory() / (1024 * 1024),
            nativeHeapMb = Debug.getNativeHeapAllocatedSize() / (1024 * 1024),
            pssMb = Debug.getPss() / 1024
        )
    }

    fun isLow(s: Snapshot): Boolean {
        if (s.systemLowMemory) return true
        val javaHigh = s.javaMaxMb > 0 && s.javaUsedMb * 100 / s.javaMaxMb >= 75
        if (s.totalMemMb <= 512) return s.availMemMb <= 48 || javaHigh
        return s.availMemMb <= 56 || s.availMemMb * 100 < s.totalMemMb * 8 || javaHigh
    }

    fun isLowNow(): Boolean = lastLow || lowSnapshot?.let { isLow(it) } == true

    fun sample(context: Context, forceLog: Boolean = false): Snapshot {
        val s = snapshot(context)
        lowSnapshot = s
        val low = isLow(s)
        val now = System.currentTimeMillis()
        if (forceLog || now - lastLogAt >= 15_000L) {
            lastLogAt = now
            DiagLog.i(
                "MEM_SAMPLE",
                "avail=${s.availMemMb}/${s.totalMemMb}MB low=$low java=${s.javaUsedMb}/${s.javaMaxMb}MB " +
                    "native=${s.nativeHeapMb}MB pss=${s.pssMb}MB"
            )
        }
        if (low && (!lastLow || now - lastGcAt >= 60_000L)) {
            triggerCleanup("threshold", s.javaMaxMb > 0 && s.javaUsedMb * 100 / s.javaMaxMb >= 85)
        }
        lastLow = low
        return s
    }

    /** 纯逻辑测试/系统 trim 回调入口：立即释放非必要缓存，优先保视频。 */
    fun triggerCleanup(reason: String, critical: Boolean) {
        val beforeImg = ImageLoader.cacheBytesForTest()
        ImageLoader.trimForMemory(critical)
        com.ld.ktv.player.MVResolver.clearMemoryCache()
        runCatching { com.ld.ktv.source.SourceManager.all().filterIsInstance<com.ld.ktv.source.FivesingSource>().forEach { it.trimForMemory() } }
        runCatching { com.ld.ktv.source.SourceManager.all().filterIsInstance<com.ld.ktv.source.KugouSource>().forEach { it.trimForMemory() } }
        Async.trimForMemory()
        CacheManager.cancelNonEssentialDownloads()
        val now = System.currentTimeMillis()
        if (critical && now - lastGcAt >= 30_000L) {
            lastGcAt = now
            System.gc()
        }
        DiagLog.w(
            "MEM_CLEANUP",
            "reason=$reason critical=$critical imageCache=${beforeImg / 1024}KB->${ImageLoader.cacheBytesForTest() / 1024}KB " +
                DiagLog.memorySummary(appContext)
        )
        lowSnapshot?.let { s -> listeners.forEach { runCatching { it(s) } } }
    }

    fun stopForTest() {
        started = false
        handler.removeCallbacks(periodic)
        runCatching { appContext?.unregisterComponentCallbacks(callbacks) }
    }
}
