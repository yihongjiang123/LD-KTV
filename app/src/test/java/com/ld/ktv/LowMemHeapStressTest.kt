package com.ld.ktv

import com.ld.ktv.player.LyricsFlow
import com.ld.ktv.source.LrcParser
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.SongMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths

/**
 * 纯 JVM 受限堆压测：由 Gradle -Dldktv.testHeap=96m 启动测试进程。
 * 连续 30,000 次模拟切歌/解析/打分/位置更新，不在循环外累积歌词或候选列表。
 */
class LowMemHeapStressTest {

    private fun rssMb(): Long = runCatching {
        val line = Files.readAllLines(Paths.get("/proc/self/status")).firstOrNull { it.startsWith("VmRSS:") }
        line?.replace(Regex("[^0-9]"), "")?.toLongOrNull()?.div(1024) ?: -1L
    }.getOrDefault(-1L)

    private fun cpuJiffies(): Long = runCatching {
        val s = String(Files.readAllBytes(Paths.get("/proc/self/stat")), Charsets.UTF_8)
        val rest = s.substring(s.lastIndexOf(')') + 2).split(Regex("\\s+"))
        rest[11].toLong() + rest[12].toLong()
    }.getOrDefault(0L)

    @Test
    fun repeatedSongChangesDoNotLeakOrBlowUpUnder96MbHeap() {
        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024 * 1024)
        val rawTemplate = buildString {
            append("[00:00.00]作词：某某\n[00:00.50]【版权】声明\n")
            for (i in 1..45) append("[%02d:%02d.00]第%d句歌词旋律飘向远方\n".format(i / 60, i % 60, i))
        }
        val titles = listOf("金志文 野草 原版伴奏", "野草（伴奏）", "野草 翻唱 伴奏", "别的歌 伴奏")

        // 预热并测量基线
        repeat(500) { LrcParser.parse(rawTemplate) }
        System.gc()
        val heapBeforeMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024)
        val rssBefore = rssMb()
        val threadsBefore = Thread.activeCount()
        val cpuStart = cpuJiffies()
        val wallStart = System.nanoTime()

        var sink = 0L
        var lastLyric: Lyric = Lyric.EMPTY
        val cycles = 30_000
        for (n in 0 until cycles) {
            val lyric = LrcParser.parse(rawTemplate)
            val pos = ((n % 50) * 1_100L)
            val frame = LyricsFlow.frame(lyric.lines, pos)
            if (frame.preloadWindow.size > 3) throw AssertionError("预加载窗口超界")
            for (t in titles) sink += SongMatch.fivesingAccompanimentScore(t, "野草", "金志文") % 97
            sink += (frame.left?.lineIndex ?: 0) + (frame.right?.lineIndex ?: 0) + lyric.lines.size
            lastLyric = lyric
        }

        val wallMs = (System.nanoTime() - wallStart) / 1_000_000
        val cpuMs = (cpuJiffies() - cpuStart) * 1000L / 100L
        val peakUsedDuringLast = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024)
        System.gc()
        val heapAfterMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024)
        val rssAfter = rssMb()
        val threadsAfter = Thread.activeCount()

        assertTrue(lastLyric.lines.size in 40..50)
        assertTrue("sink 被消除: $sink", sink != 0L)
        assertTrue("Java 保留堆增长异常: $heapBeforeMb->$heapAfterMb MB", heapAfterMb - heapBeforeMb < 24)
        assertTrue("线程数泄漏: $threadsBefore->$threadsAfter", threadsAfter - threadsBefore <= 2)
        println(
            "STRESS_METRICS maxHeapMb=$maxHeapMb cycles=$cycles wallMs=$wallMs cpuMs=$cpuMs " +
                "avgUsPerCycle=${wallMs * 1000.0 / cycles} retainedJavaMb=$heapBeforeMb->$heapAfterMb " +
                "lastAllocJavaMb=$peakUsedDuringLast rssMb=$rssBefore->$rssAfter threads=$threadsBefore->$threadsAfter"
        )
        assertEquals(maxHeapMb, Runtime.getRuntime().maxMemory() / (1024 * 1024))
    }
}
