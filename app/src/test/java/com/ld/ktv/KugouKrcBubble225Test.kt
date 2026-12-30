package com.ld.ktv

import android.util.Base64
import com.ld.ktv.player.BubblePlacement
import com.ld.ktv.player.BubbleTiming
import com.ld.ktv.player.LyricsFlow
import com.ld.ktv.player.TrackResolver
import com.ld.ktv.source.KugouKrc
import com.ld.ktv.source.KugouSource
import com.ld.ktv.source.LrcParser
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KugouKrcBubble225Test {

    private val key = byteArrayOf(
        64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206.toByte(), 210.toByte(), 110, 105
    )

    private fun buildKrcB64(text: String): String {
        val raw = text.toByteArray(Charsets.UTF_8)
        val def = Deflater()
        def.setInput(raw)
        def.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!def.finished()) {
            val n = def.deflate(buf)
            out.write(buf, 0, n)
        }
        def.end()
        val comp = out.toByteArray()
        val xored = ByteArray(comp.size)
        for (i in comp.indices) xored[i] = (comp[i].toInt() xor key[i % 16].toInt()).toByte()
        val full = byteArrayOf('k'.code.toByte(), 'r'.code.toByte(), 'c'.code.toByte(), '1'.code.toByte()) + xored
        return Base64.encodeToString(full, Base64.NO_WRAP)
    }

    private val sampleKrc = """
        [ti:测试歌]
        [ar:歌手]
        [offset:0]
        [1000,800]<0,400,0>作<400,400,0>词：某人
        [2000,600]<0,600,0>专<0,600,0>辑《专辑名》
        [18000,3000]<0,500,0>风<500,500,0>到<2000,500,0>这<2500,500,0>里
        [45000,2000]<0,1000,0>相<1000,1000,0>信
    """.trimIndent()

    @Test
    fun krcDecodesWordTimingsAndFiltersCreditsAndBookTitleLines() {
        val b64 = buildKrcB64(sampleKrc)
        val ly = KugouKrc.decodeAndParse(b64)
        assertNotNull(ly)
        // 作词行与含《》行按定稿规则屏蔽，第一句落在 18s 真正开唱句
        assertEquals(2, ly!!.lines.size)
        val l0 = ly.lines[0]
        assertEquals("风到这里", l0.text)
        assertEquals(18_000L, l0.timeMs)
        assertEquals(21_000L, l0.endMs)
        assertEquals(ly.lines[1].timeMs, 45_000L)

        // 逐字实时走秒：到字第 2 字唱完（相对 1000ms = 绝对 19000ms）进度恰为 50%
        val pMid = LyricsFlow.progressForLine(l0, 19_000L, 27_000L)
        assertEquals(0.5f, pMid, 0.001f)
        // 字间停顿区间（19000~20000ms）进度原地保持，绝不按到下一句区间匀速前爬
        assertEquals(0.5f, LyricsFlow.progressForLine(l0, 19_300L, 27_000L), 0.001f)
        assertEquals(0.5f, LyricsFlow.progressForLine(l0, 19_900L, 27_000L), 0.001f)
        // 唱完即满格；到下一句开始前保持满格，不提前跳到下一槽
        assertEquals(1f, LyricsFlow.progressForLine(l0, 21_000L, 27_000L), 0.001f)
        val frameAtInter = LyricsFlow.frame(ly.lines, 40_000L)
        assertEquals(0, frameAtInter.currentIndex)
        assertEquals(1f, frameAtInter.left!!.progress, 0.001f)
    }

    @Test
    fun enhancedLrcCacheRoundTripPreservesKrcCurveAndEndMs() {
        val original = KugouKrc.parseText(sampleKrc)!!
        val lrcText = TrackResolver.toLrc(original)
        val restored = LrcParser.parse(lrcText)
        assertEquals(original.lines.size, restored.lines.size)
        for (i in original.lines.indices) {
            val a = original.lines[i]
            val b = restored.lines[i]
            assertEquals(a.text, b.text)
            assertEquals(a.timeMs, b.timeMs)
            assertEquals(a.endMs, b.endMs)
            assertNotNull(b.krcCurve)
            for (pos in listOf(18_000L, 18_250L, 19_000L, 19_500L, 20_000L, 20_500L, 21_000L)) {
                val pa = LyricsFlow.progressForLine(a, pos, 27_000L)
                val pb = LyricsFlow.progressForLine(b, pos, 27_000L)
                assertEquals("pos=$pos 缓存往返后曲线进度不一致", pa, pb, 0.04f)
            }
        }
    }

    @Test
    fun bubbleOnlyAppearsForFirstLineOfIntroAndTrueInterludeNeverEveryLine() {
        // 前奏 20s，连续 10 句演唱（每句间隔 3~6s 普通停顿），再跟一个 15s 真间奏，再唱 2 句
        val starts = longArrayOf(20_000L, 24_000L, 29_000L, 33_000L, 38_000L, 43_000L, 47_000L, 52_000L, 76_000L, 80_000L)
        val texts = starts.mapIndexed { i, _ -> "第${i}句歌词" }
        // 用 KRC 真实句尾估算（约唱 2.5s）
        val exactEnds = starts.mapIndexed { i, s -> if (i + 1 < starts.size) minOf(s + 2_500L, starts[i + 1]) else s + 2_500L }.toLongArray()
        val ends = BubbleTiming.estimateEndTimes(starts, texts, exactEnds)

        // 1. 前奏区间有气泡，且目标句为 lines[0]
        var introBubbleSeen = false
        for (pos in 0L until 20_000L step 50L) {
            val d = BubbleTiming.evaluate(pos, starts, ends, texts)
            if (d.visibleCount > 0) {
                introBubbleSeen = true
                assertTrue(d.inIntro)
                assertEquals(0, BubblePlacement.targetIndexAt(starts, pos))
            }
        }
        assertTrue(introBubbleSeen)

        // 2. 普通演唱句间（含 3~5.5s 停顿）全程 0 气泡
        for (i in 0 until 7) {
            for (pos in (starts[i] + 1_000L) until starts[i + 1] step 37L) {
                val d = BubbleTiming.evaluate(pos, starts, ends, texts)
                assertEquals("普通句间 pos=$pos 不应有气泡", 0, d.visibleCount)
            }
        }

        // 3. 真间奏（53.5s ~ 76s）只在窗口内出现气泡，且目标句严格为间奏后第 1 句 lines[8]
        var interludeBubbleCountPos = 0
        for (pos in 54_000L until 76_000L step 50L) {
            val d = BubbleTiming.evaluate(pos, starts, ends, texts)
            if (d.visibleCount > 0) {
                interludeBubbleCountPos++
                assertTrue(d.inInterlude)
                assertEquals(8, BubblePlacement.targetIndexAt(starts, pos))
            }
        }
        assertTrue("15s 真间奏应有进唱气泡", interludeBubbleCountPos > 0)

        // 4. 间奏后下一句开唱瞬间起，普通句间立即 0 气泡
        for (pos in 76_000L until 100_000L step 41L) {
            assertEquals(0, BubbleTiming.evaluate(pos, starts, ends, texts).visibleCount)
        }
    }

    @Test
    fun kugouLyricByHashPrefersKrcAndFallsBackToLrcWhenKrcMissing() {
        val b64Krc = buildKrcB64(sampleKrc)
        val lrcFallback = "[00:01.00]普通LRC第一句\n[00:05.00]普通LRC第二句\n"
        val b64Lrc = Base64.encodeToString(lrcFallback.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

        val krcUrls = mutableListOf<String>()
        val srcKrc = KugouSource { url, _ ->
            krcUrls.add(url)
            when {
                url.contains("/search?") -> JSONObject().put("candidates", org.json.JSONArray()
                    .put(JSONObject().put("id", "L1").put("accesskey", "K1").put("singer", "歌手").put("duration", 267000))).toString()
                url.contains("fmt=krc") -> JSONObject().put("content", b64Krc).toString()
                else -> "{}"
            }
        }
        val lyKrc = srcKrc.lyricByHash("ABCDEF123")
        assertNotNull(lyKrc)
        assertTrue(lyKrc!!.lines.all { it.krcCurve != null })
        assertTrue(krcUrls.any { it.contains("fmt=krc") })

        val srcLrcFallback = KugouSource { url, _ ->
            when {
                url.contains("/search?") -> JSONObject().put("candidates", org.json.JSONArray()
                    .put(JSONObject().put("id", "L1").put("accesskey", "K1").put("singer", "歌手").put("duration", 267000))).toString()
                url.contains("fmt=krc") -> JSONObject().put("content", "").toString() // 无 KRC
                url.contains("fmt=lrc") -> JSONObject().put("content", b64Lrc).toString()
                else -> "{}"
            }
        }
        val lyLrc = srcLrcFallback.lyricByHash("ABCDEF123")
        assertNotNull(lyLrc)
        assertEquals(2, lyLrc!!.lines.size)
        assertNull(lyLrc.lines[0].krcCurve)
    }
}
