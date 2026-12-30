package com.ld.ktv

import com.ld.ktv.ui.NumberJumper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 数字快捷键：连按数字组成序号。单测环境下 SystemClock 返回 0（窗口每次都重置），
 * 因此这里验证"单个数字立即触发跳转"与"0 不触发"的基础行为。
 */
class NumberJumperTest {

    @Test
    fun singleDigitJumps() {
        var jumped = -1
        val jumper = NumberJumper { jumped = it }
        assertTrue(jumper.onDigit('7'))
        assertEquals(7, jumped)
    }

    @Test
    fun zeroIsIgnored() {
        var jumped = -1
        val jumper = NumberJumper { jumped = it }
        jumper.onDigit('0')
        assertEquals(-1, jumped)
    }

    @Test
    fun resetClearsState() {
        var count = 0
        val jumper = NumberJumper { count++ }
        jumper.onDigit('3')
        jumper.reset()
        jumper.onDigit('5')
        assertEquals(2, count)
    }
}
