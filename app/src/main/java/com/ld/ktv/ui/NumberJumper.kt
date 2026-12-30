package com.ld.ktv.ui

import android.os.SystemClock

/**
 * 数字快捷键：连按数字组成序号（1.2 秒内的连续输入视为同一个编号）。
 * 仅在点歌页 / 列表页生效；搜索框聚焦时不使用。
 */
class NumberJumper(private val onJump: (Int) -> Unit) {

    private val buffer = StringBuilder()
    private var lastInputAt = 0L

    /** 返回 true 表示本次按键已被数字快捷键消费。 */
    fun onDigit(digit: Char): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastInputAt > WINDOW_MS) buffer.setLength(0)
        lastInputAt = now
        if (buffer.length >= MAX_DIGITS) buffer.setLength(0)
        buffer.append(digit)
        val index = buffer.toString().toIntOrNull() ?: return false
        if (index > 0) onJump(index)
        return true
    }

    fun reset() {
        buffer.setLength(0)
        lastInputAt = 0L
    }

    companion object {
        private const val WINDOW_MS = 1_200L
        private const val MAX_DIGITS = 4
    }
}
