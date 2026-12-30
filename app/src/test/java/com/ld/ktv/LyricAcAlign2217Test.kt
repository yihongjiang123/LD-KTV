package com.ld.ktv

import android.util.Base64
import com.ld.ktv.player.AccompanimentAudioAligner
import com.ld.ktv.player.LyricAudioAligner
import com.ld.ktv.source.KugouKrc
import com.ld.ktv.source.KugouSource
import com.ld.ktv.source.LrcParser
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricCacheCodec
import com.ld.ktv.source.LyricLine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.zip.Deflater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LyricAcAlign2217Test {

    private fun makeKrcB64(linesText: String): String {
        val rawBytes = linesText.toByteArray(Charsets.UTF_8)
        val def = Deflater()
        def.setInput(rawBytes)
        def.finish()
        val compressed = ByteArray(rawBytes.size * 2 + 1024)
        val n = def.deflate(compressed)
        def.end()
        val key = byteArrayOf(64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206.toByte(), 210.toByte(), 110, 105)
        val out = ByteArray(4 + n)
        System.arraycopy(byteArrayOf('k'.code.toByte(), 'r'.code.toByte(), 'c'.code.toByte(), '1'.code.toByte()), 0, out, 0, 4)
        for (i in 0 until n) out[4 + i] = (compressed[i].toInt() xor key[i % 16].toInt()).toByte()
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun sampleKrcLine(st: Long, text: String): String {
        val dur = 2_200L
        val per = dur / text.length.coerceAtLeast(1)
        val sb = StringBuilder("[$st,$dur]")
        for ((i, ch) in text.withIndex()) {
            sb.append("<").append(i * per).append(",").append(per - 5).append(",0>").append(ch)
        }
        return sb.toString()
    }

    @Test
    fun lyricCacheCodecPreservesEveryCurvePointBitExactly() {
        val lines = listOf(
            LyricLine(15_272L, "你真的懂唯一的定义", 19_800L, longArrayOf(
                (15_272L shl 32) or 0L, (15_580L shl 32) or 111L, (15_900L shl 32) or 222L, (19_800L shl 32) or 1000L
            ), ' '),
            LyricLine(22_000L, "男声合唱句", 25_000L, null, 'M')
        )
        val ly = Lyric(lines)
        val text = LyricCacheCodec.serialize(ly)
        val back = LyricCacheCodec.parse(text)
        assertNotNull(back)
        assertEquals(2, back!!.lines.size)
        assertEquals(lines[0].timeMs, back.lines[0].timeMs)
        assertEquals(lines[0].endMs, back.lines[0].endMs)
        assertArrayEquals(lines[0].krcCurve, back.lines[0].krcCurve)
        assertEquals('M', back.lines[1].role)
        assertNull(back.lines[1].krcCurve)

        // 曲线往返后再读缓存，渐变进度完全一致（对比旧 toLrc 往返会丢点变形）
        val pos = 16_000L
        assertEquals(
            KugouKrc.curveProgress(lines[0].krcCurve, pos)!!,
            KugouKrc.curveProgress(back.lines[0].krcCurve, pos)!!,
            1e-6f
        )

        // 旧普通 LRC 回退正常解析
        val legacy = LyricCacheCodec.parseOrLrc("[00:12.50]旧缓存歌词\n[00:16.00]第二句\n")
        assertEquals(2, legacy.lines.size)
        assertEquals(12_500L, legacy.lines[0].timeMs)
    }

    @Test
    fun dirtyCompletenessAndKrcTagBoundsAreBlocked() {
        // 205s 音频，末句在 384s：旧 isCompleteForAudio 会因跨度大判 true，现在必须 false
        val dirty = (0 until 40).map { i ->
            if (i < 39) LyricLine(10_000L + i * 4_000L, "正常句$i", 13_000L + i * 4_000L)
            else LyricLine(180_000L, "酷狗音乐", 384_000L)
        }
        assertFalse(LrcParser.isCompleteForAudio(dirty, 205_000L))

        // KRC 字标签 dur 异常为 2300 万毫秒：解析后行尾与曲线不得爆炸
        val b64 = makeKrcB64("[1000,3000]<0,250,0>正<250,250,0>常\n[4000,3000]<0,23000000,0>异<300,200,0>常\n" + sampleKrcLine(9_000L, "第三句测试歌词"))
        val ly = KugouKrc.decodeAndParse(b64)
        assertNotNull(ly)
        assertTrue("异常标签不应把行尾推到上千万毫秒", (ly!!.lines[1].endMs) < 60_000L)
        assertTrue(ly.lines[1].krcCurve!!.last() ushr 32 < 60_000L)
    }

    @Test
    fun lyricKrcCandidatesPicksDurationExactCleanKrc() {
        val okText = (0 until 20).joinToString("\n") { sampleKrcLine(5_000L + it * 8_000L, "第${it}句认真演唱的歌词") }
        val fewText = (0 until 8).joinToString("\n") { sampleKrcLine(5_000L + it * 8_000L, "只有几行的错词") }
        val okB64 = makeKrcB64(okText)
        val fewB64 = makeKrcB64(fewText)

        val src = KugouSource { url, _ ->
            when {
                url.contains("/search?") && url.contains("hash=") -> {
                    JSONObject().put("candidates", JSONArray()
                        // C_NEAR 时长与音频实测时长精确一致
                        .put(JSONObject().put("id", "C_NEAR").put("accesskey", "k1").put("singer", "邓紫棋").put("song", "泡沫").put("duration", 258_100))
                        // C_FAR 时长差 30s
                        .put(JSONObject().put("id", "C_FAR").put("accesskey", "k2").put("singer", "邓紫棋").put("song", "泡沫").put("duration", 288_000))
                    ).toString()
                }
                url.contains("id=C_NEAR") -> JSONObject().put("content", okB64).toString()
                url.contains("id=C_FAR") -> JSONObject().put("content", fewB64).toString()
                else -> "{}"
            }
        }
        val res = src.lyricKrcCandidatesForAlignment("abcdef123456", "G.E.M.邓紫棋", "泡沫", 258_000L, 5_000L)
        assertTrue(res.isNotEmpty())
        assertEquals("时长精确匹配的候选应排第一", 100L, res.first().second)
        assertEquals(20, res.first().first.lines.size)
        assertNotNull(res.first().first.lines[0].krcCurve)
    }

    @Test
    fun alignedCacheScopeIsolatedPerAccompaniment() {
        val t1 = com.ld.ktv.source.Track("https://a/1", com.ld.ktv.source.TrackKind.PLATFORM_ACCOMP,
            lyricHint = com.ld.ktv.data.Song("bilibili", "BV1111111111", "唯一", "邓紫棋"), sourceId = "bilibili")
        val t2 = com.ld.ktv.source.Track("https://a/2", com.ld.ktv.source.TrackKind.PLATFORM_ACCOMP,
            lyricHint = com.ld.ktv.data.Song("bilibili", "BV2222222222", "唯一", "邓紫棋"), sourceId = "bilibili")
        assertNotEquals(AccompanimentAudioAligner.alignedCacheScope(t1), AccompanimentAudioAligner.alignedCacheScope(t2))
        assertEquals("bili_BV1111111111", AccompanimentAudioAligner.stableTrackKey(t1))
        val p1 = t1.copy(url = "https://upos/bilivideo.com/upgcxcode/12/34/11112222333/11112222333-1-30280.m4s")
        val p2 = t1.copy(url = "https://upos/bilivideo.com/upgcxcode/12/34/99998888777/99998888777-1-30280.m4s")
        assertNotEquals("同 BV 不同分 P(cid) 缓存键必须隔离", AccompanimentAudioAligner.stableTrackKey(p1), AccompanimentAudioAligner.stableTrackKey(p2))
        assertFalse(LyricAudioAligner.MIN_TEXT_SIMILARITY <= 0.0)
    }
}
