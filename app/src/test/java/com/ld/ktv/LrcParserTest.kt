package com.ld.ktv

import com.ld.ktv.source.LrcParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LrcParserTest {

    @Test
    fun parsesSimpleLines() {
        val raw = """
            [00:01.00]第一句
            [00:03.50]第二句
        """.trimIndent()
        val lyric = LrcParser.parse(raw)
        assertEquals(2, lyric.lines.size)
        assertEquals(1000L, lyric.lines[0].timeMs)
        assertEquals(3500L, lyric.lines[1].timeMs)
        assertEquals("第一句", lyric.lines[0].text)
    }

    @Test
    fun supportsMultipleTagsOnOneLine() {
        val lyric = LrcParser.parse("[00:10.00][00:20.00]副歌")
        assertEquals(2, lyric.lines.size)
        assertEquals(10_000L, lyric.lines[0].timeMs)
        assertEquals(20_000L, lyric.lines[1].timeMs)
        assertEquals("副歌", lyric.lines[0].text)
    }

    @Test
    fun appliesOffsetTag() {
        val lyric = LrcParser.parse("[offset:+500]\n[00:01.00]偏移")
        assertEquals(1500L, lyric.lines[0].timeMs)
    }

    @Test
    fun handlesTwoDigitAndOneDigitFractions() {
        val lyric = LrcParser.parse("[00:01.5]短小数\n[00:02.25]两小数")
        assertEquals(1500L, lyric.lines[0].timeMs)
        assertEquals(2250L, lyric.lines[1].timeMs)
    }

    @Test
    fun supportsCommaMillisecondTimestamps() {
        // 部分歌词源时间戳用逗号：[00:01,20]
        val lyric = LrcParser.parse("[00:01,20]逗号毫秒")
        assertEquals(1, lyric.lines.size)
        assertEquals(1_200L, lyric.lines[0].timeMs)
        assertEquals("逗号毫秒", lyric.lines[0].text)
    }

    @Test
    fun longSungLinesNotKilledByCopyrightPhraseFallback() {
        // 长演唱句里「不/得/可」等字撞车不该被版权短语兜底误杀
        val lyric = LrcParser.parse(
            "[00:01.00]得不到的承诺可以说出口，翻过的山唱过的歌都记得清清楚楚"
        )
        assertEquals(1, lyric.lines.size)
        assertEquals("得不到的承诺可以说出口，翻过的山唱过的歌都记得清清楚楚", lyric.lines[0].text)
    }

    @Test
    fun sortsByTimeAndSkipsBlankText() {
        val lyric = LrcParser.parse("[00:05.00]后\n[00:02.00]先\n[00:03.00]   ")
        assertEquals(2, lyric.lines.size)
        assertEquals("先", lyric.lines[0].text)
        assertEquals("后", lyric.lines[1].text)
    }

    @Test
    fun blankInputGivesEmptyLyric() {
        assertTrue(LrcParser.parse(null).isEmpty)
        assertTrue(LrcParser.parse("没有任何时间标签的文本").isEmpty)
    }

    @Test
    fun dropsCreditLinesKeepingOnlySungLyrics() {
        val raw = """
            [00:00.00]作词：林秋离
            [00:01.00]作曲：熊美玲
            [00:02.00]第一句演唱歌词
            [00:03.00]编曲 陈志远
        """.trimIndent()
        val lyric = LrcParser.parse(raw)
        assertEquals(1, lyric.lines.size)
        assertEquals("第一句演唱歌词", lyric.lines[0].text)
    }

    @Test
    fun dropsLenticularBracketCopyrightLines() {
        // 【】包裹的版权标注、平台声明行整行剔除
        val lyric = LrcParser.parse("[00:00.00]【未经许可禁止翻唱】\n[00:01.00]演唱句保留")
        assertEquals(1, lyric.lines.size)
        assertEquals("演唱句保留", lyric.lines[0].text)
    }

    @Test
    fun dropsFullCopyrightDeclSentencesAnyLength() {
        // 含「未经许可不得翻唱」连续短语的完整句子（不限长度）整句剔除
        val lyric = LrcParser.parse(
            "[00:00.00]本作品未经许可不得翻唱或使用，违者必究请各位听众知悉理解"
        )
        assertEquals(0, lyric.lines.size)
    }

    @Test
    fun dropsReviewLines() {
        // 锐评/版本对比/音高标注/解说类行整行剔除
        val lyric = LrcParser.parse(
            "[00:00.00]邓紫棋唯一锐评：这一版细节拉满\n[00:01.00]音高标注E4-A5\n[00:02.00]正常演唱句"
        )
        assertEquals(1, lyric.lines.size)
        assertEquals("正常演唱句", lyric.lines[0].text)
    }

    @Test
    fun dropsAnyLineContainingBookTitleSymbols() {
        val raw = """
            [00:01.00]《歌名》
            [00:02.00]电视剧《狂飙》片尾曲
            [00:03.00]听一首》老歌《回味
            [00:04.00]半边书名号《在这里
            [00:05.00]另半边书名号在这》
            [00:06.00]真正唱的普通一句
        """.trimIndent()
        val lyric = LrcParser.parse(raw)
        assertEquals(listOf("真正唱的普通一句"), lyric.lines.map { it.text })
        assertTrue(LrcParser.cleanForSong(lyric.lines, "测试歌", "歌手").all { '《' !in it.text && '》' !in it.text })
        assertTrue(!LrcParser.isSingable("歌词里提到《作品》"))
        assertTrue(LrcParser.isSingable("普通歌词，没有书名号"))
    }

    @Test
    fun stripsEnhancedLrcWordTags() {
        // 增强型 LRC 逐字标签 <00:12.00> 剥离，不上屏
        val lyric = LrcParser.parse("[00:05.00]<00:05.00>晚<00:05.40>风<00:06.00>吹")
        assertEquals(1, lyric.lines.size)
        assertEquals("晚风吹", lyric.lines[0].text)
    }
    @Test
    fun parseToLrcRoundTripKeepsLinesAndTimes() {
        val raw = "[00:01.50]第一句\n[00:10,20]逗号句\n[01:02.300]长句时间戳"
        val lyric = com.ld.ktv.player.TrackResolver.toLrc(LrcParser.parse(raw))
        val again = LrcParser.parse(lyric)
        assertEquals(3, again.lines.size)
        assertEquals(1_500L, again.lines[0].timeMs)
        assertEquals(10_200L, again.lines[1].timeMs)
        assertEquals(62_300L, again.lines[2].timeMs)
        assertEquals("第一句", again.lines[0].text)
    }
    @Test
    fun dropsLinesWithColonButKeepsEnumCommaByExactSpec() {
        val lyric = LrcParser.parse(
            "[00:01.00]第一、第二段反复\n[00:02.00]回忆:那些年\n[00:03.00]独白：开场\n[00:04.00]正常演唱句"
        )
        assertEquals(2, lyric.lines.size)
        assertEquals(listOf("第一、第二段反复", "正常演唱句"), lyric.lines.map { it.text })
    }
}