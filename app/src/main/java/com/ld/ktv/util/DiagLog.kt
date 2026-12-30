package com.ld.ktv.util

import android.content.Context
import android.os.Debug
import android.os.Process
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 轻量诊断日志：同时输出 Logcat、内存环形缓冲（最多 160 条）和私有目录有界日志文件（上限 384KB）。
 * 不在每帧调用，只在状态变化、网络/播放故障、切歌和周期内存采样时写入。
 */
object DiagLog {

    private const val TAG = "LDKTV-Diag"
    private const val MAX_RING = 160
    private const val MAX_FILE_BYTES = 384 * 1024L
    private val ring = ArrayDeque<String>()
    private val lock = Any()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var logDir: File? = null

    fun init(context: Context) {
        logDir = File(context.filesDir, "diag_logs").apply { mkdirs() }
    }

    fun i(event: String, msg: String) = write("I", event, msg)
    fun w(event: String, msg: String) = write("W", event, msg)
    fun e(event: String, msg: String, t: Throwable? = null) {
        write("E", event, msg + (t?.let { " ex=${it.javaClass.simpleName}:${it.message}" } ?: ""))
        Log.e(TAG, "$event $msg", t)
    }

    private fun write(level: String, event: String, msg: String) {
        val clean = msg.replace('\n', ' ').take(500)
        val line = "${fmt.format(Date())} $level/$event (${Thread.currentThread().name}) $clean"
        when (level) {
            "E" -> Log.e(TAG, "$event $clean")
            "W" -> Log.w(TAG, "$event $clean")
            else -> Log.i(TAG, "$event $clean")
        }
        synchronized(lock) {
            ring.addLast(line)
            while (ring.size > MAX_RING) ring.removeFirst()
            val dir = logDir
            if (dir != null) runCatching {
                val f = File(dir, "ktv_lowmem.log")
                if (f.length() > MAX_FILE_BYTES) {
                    val all = f.readBytes()
                    f.writeBytes(all.copyOfRange((all.size - 128 * 1024).coerceAtLeast(0), all.size))
                }
                f.appendText(line + "\n")
            }
        }
    }

    fun memorySummary(context: Context?): String = try {
        val rt = Runtime.getRuntime()
        val usedJavaMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        val maxJavaMb = rt.maxMemory() / (1024 * 1024)
        val nativeMb = Debug.getNativeHeapAllocatedSize() / (1024 * 1024)
        val pssKb = Debug.getPss()
        val am = context?.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        "java=${usedJavaMb}/${maxJavaMb}MB native=${nativeMb}MB pss=${pssKb / 1024}MB " +
            "availMem=${mi.availMem / (1024 * 1024)}MB lowMem=${mi.lowMemory} threads=${Thread.activeCount()}"
    } catch (_: Throwable) {
        "memStatUnavailable"
    }

    fun snapshotLines(): List<String> = synchronized(lock) { ring.toList() }
    fun fileForTest(context: Context): File = File(context.filesDir, "diag_logs/ktv_lowmem.log")
    fun pid(): Int = Process.myPid()
}
