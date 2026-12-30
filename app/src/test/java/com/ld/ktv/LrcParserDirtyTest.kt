package com.ld.ktv

import com.ld.ktv.source.LrcParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LrcParserDirtyTest {

    /** 测试 1：被 [ ] / 「」 整个包裹的版权声明行全部过滤，不在任何时间点显示。 */
    @Test
    fun copyrightWrappedLinesAreFiltered() {
        val lrc = """
            [00:00.00] [未经许可不得翻唱或使用]
            [00:01.00] [QQ音乐]
            [00:02.00] 「歌词仅供试听」
            [00:03.00]正常的一句演唱歌词
        """.trimIndent()
        val texts = LrcParser.parse(lrc).lines.map { it.text }
        assertEquals(listOf("正常的一句演唱歌词"), texts)
    }

    /** 测试 2：歌词内部带括号 / 引号，首尾不构成包裹，完整保留不误伤。 */
    @Test
    fun squareBracketsInsideLineAreDroppedButCurvedQuotesKept() {
        val lrc = """
            [00:10.00] 晚风[穿过]街巷
            [00:15.00] 听见「星光」低语
        """.trimIndent()
        val texts = LrcParser.parse(lrc).lines.map { it.text }
        assertEquals(listOf("听见「星光」低语"), texts)
    }

    /** 测试 3：一行多个时间标签拆成两条记录，共用同一文本。 */
    @Test
    fun cleanLyricKeepsMultiTagLines() {
        val lyric = LrcParser.parse("[00:01.00][00:05.00]重复段落")
        assertEquals(2, lyric.lines.size)
        assertTrue(lyric.lines.all { it.text == "重复段落" })
        assertEquals(1000L, lyric.lines[0].timeMs)
        assertEquals(5000L, lyric.lines[1].timeMs)
    }

    /** 测试 5：空白行、只有时间戳没有文字的行直接丢弃。 */
    @Test
    fun dropsBlankAndTimestampOnlyLines() {
        val lrc = """
            [00:05.00]
            [00:06.00]   
            [00:07.00]有效歌词
        """.trimIndent()
        val texts = LrcParser.parse(lrc).lines.map { it.text }
        assertEquals(listOf("有效歌词"), texts)
    }

    @Test
    fun titleArtistAndSpeakerLabelsAreFiltered() {
        val lrc = """
            [00:00.39]红颜知己 - 王峰/安静
            [00:06.99]出品人：王峰
            [00:08.27]发行公司：壹歌传媒
            [00:25.84]女：
            [00:27.04]从没想过这样的结局
            [00:39.16]男：
            [00:40.32]男：爱情的路口你选择了逃避
            [01:03.75]女：
            [01:04.37]男：
            [01:05.55]想要的幸福总是遥遥无期
            [04:13.68]合：
            [04:14.25]如果爱不能走出回忆
        """.trimIndent()
        val lyric = LrcParser.parse(lrc)
        // 新规则：男：/女： 带正文的行保留并按角色染色；仅含空标签的 男：/女：/合： 行不生成空歌词
        assertEquals(
            listOf("从没想过这样的结局", "爱情的路口你选择了逃避", "想要的幸福总是遥遥无期", "如果爱不能走出回忆"),
            lyric.lines.map { it.text }
        )
        assertEquals('M', lyric.lines[1].role)
    }

    /** 作词/作曲/OP/SP/发行/制作等署名行全部隐藏，不上屏。 */
    @Test
    fun creditLinesIncludingOpSpAreHidden() {
        val lrc = """
            [00:00.00]作词：林秋离
            [00:01.00]作曲：熊美玲
            [00:01.50]OP: 环球音乐
            [00:02.00]SP：环球唱片
            [00:02.50]编曲 陈志远
            [00:03.00]发行：北京龙乐文化
            [00:03.50]制作：某某工作室
            [00:04.00]真正要唱的第一句
            [00:09.00]真正要唱的第二句
        """.trimIndent()
        val texts = LrcParser.parse(lrc).lines.map { it.text }
        assertEquals(listOf("真正要唱的第一句", "真正要唱的第二句"), texts)
    }
}
