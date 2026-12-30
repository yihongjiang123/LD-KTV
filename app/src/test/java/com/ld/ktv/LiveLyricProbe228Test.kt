package com.ld.ktv

import com.ld.ktv.net.Http
import com.ld.ktv.source.KugouSource
import com.ld.ktv.source.LrcParser
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LiveLyricProbe228Test {
    @Test
    fun probeLyrics() {
        val kg = KugouSource { url, headers -> Http.getDirect(url, headers, 3_000, 4_000) }
        val targets = listOf(
            Triple("G.E.M.邓紫棋", "唯一", 253_000L),
            Triple("G.E.M.邓紫棋", "唯一 (2023时光音乐会·老友记现场)", 257_000L),
            Triple("周深", "沉默的羔羊", 235_000L),
            Triple("张韶涵、肖战", "Faded (Live)", 263_000L),
        )
        for ((singer, title, dur) in targets) {
            val ly = runCatching { kg.lyricFor(title, singer, dur) }.getOrNull()
            println("LIVE_LYRIC lyricFor title=$title singer=$singer -> lines=${ly?.lines?.size} first=${ly?.lines?.firstOrNull()?.text}@${ly?.lines?.firstOrNull()?.timeMs} last=${ly?.lines?.lastOrNull()?.text}@${ly?.lines?.lastOrNull()?.timeMs} hasKrc=${ly?.lines?.count { it.krcCurve != null }}")
        }
        // Test specific 时光音乐会 FileHash A4... from earlier via search to get full hash
        val fullHash = listOf("唯一", "沉默的羔羊")
        val m = kg.javaClass.declaredMethods.first { it.name == "searchRaw" }
        m.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val items = m.invoke(kg, "唯一 (2023时光音乐会·老友记现场) 邓紫棋", 10) as List<Any>
        for (it in items.take(3)) {
            val h = it.javaClass.getDeclaredField("hash").apply { isAccessible = true }.get(it) as String
            val t = it.javaClass.getDeclaredField("title").apply { isAccessible = true }.get(it) as String
            val s = it.javaClass.getDeclaredField("singer").apply { isAccessible = true }.get(it) as String
            val d = it.javaClass.getDeclaredField("durationSec").apply { isAccessible = true }.get(it) as Long
            val lyHash = kg.lyricByHash(h, "G.E.M.邓紫棋", t, 257_000L)
            val lyNoExp = kg.lyricByHash(h, "", t, 257_000L)
            println("LIVE_LYRIC hashMatch title=$t singer=$s dur=$d -> withExpSinger lines=${lyHash?.lines?.size} withNoExpSinger lines=${lyNoExp?.lines?.size}")
        }
    }
}
