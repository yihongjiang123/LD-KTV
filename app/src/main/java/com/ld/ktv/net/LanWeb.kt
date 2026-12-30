package com.ld.ktv.net

import android.os.Handler
import android.os.Looper

/**
 * 点歌服务的进程级持有者：开一次就保持同一个实例，
 * 只有「关闭点歌服务」/ 网页端退出 / 超时才会停，切页面不会断。
 */
object LanWeb {

    private const val TIMEOUT_MS = 60 * 60 * 1000L

    @Volatile
    private var instance: LanWebServer? = null

    private val listeners = mutableListOf<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val timeoutTask = Runnable { stop() }

    fun current(): LanWebServer? = instance

    fun isRunning(): Boolean = instance?.isRunning == true

    fun start(): LanWebServer? {
        instance?.let { if (it.isRunning) return it }
        val server = LanWebServer(onClosed = {
            instance = null
            main.removeCallbacks(timeoutTask)
            listeners.toList().forEach { runCatching { it() } }
        })
        if (!server.start()) return null
        instance = server
        main.removeCallbacks(timeoutTask)
        main.postDelayed(timeoutTask, TIMEOUT_MS)
        return server
    }

    fun stop() {
        instance?.stop()
        instance = null
        main.removeCallbacks(timeoutTask)
    }

    fun addListener(l: () -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    fun timeoutMs(): Long = TIMEOUT_MS
}
