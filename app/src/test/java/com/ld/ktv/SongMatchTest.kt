package com.ld.ktv

import com.ld.ktv.source.SongMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongMatchTest {

    @Test
    fun sameNameIgnoresVersionTailAndCase() {
        assertTrue(SongMatch.sameName("唯一", "唯一(伴奏)"))
        assertTrue(SongMatch.sameName("告白气球", "告白气球 伴奏版"))
        assertFalse(SongMatch.sameName("唯一", "成全"))
    }

    @Test
    fun sameSingerRejectsDifferentArtists() {
        assertFalse(SongMatch.sameSinger("邓紫棋", "王力宏"))
        assertTrue(SongMatch.sameSinger("邓紫棋", "邓紫棋"))
        assertTrue(SongMatch.sameSinger("邓紫棋/G.E.M.", "G.E.M."))
    }

    @Test
    fun duetMatchesEitherMemberButNotThirdParty() {
        // 对唱《红颜知己》王峰/安静：两位任一成员的版本都算对上
        assertTrue(SongMatch.sameSinger("王峰/安静", "安静"))
        assertTrue(SongMatch.sameSinger("王峰/安静", "王峰"))
        assertTrue(SongMatch.sameSinger("安静&王峰", "王峰、安静"))
        // 点的是安静独唱版，就不出王峰独唱版，反之亦然
        assertFalse(SongMatch.sameSinger("安静", "王峰"))
        assertFalse(SongMatch.sameSinger("王峰", "安静"))
        // 第三方名字不算对唱成员
        assertFalse(SongMatch.sameSinger("王少杰", "王峰/安静"))
    }

@Test
    fun candidateMatchesRejectsRealArtistOriginMismatch() {
        // 线上实测（2026-12-28，5sing「告五人 唯一 伴奏」）：
        // 条目1「唯一（告五人 伴奏）」原唱字段=王少杰（真实艺人）——必须拒绝，标题带告五人也不放行
        org.junit.Assert.assertFalse(
            SongMatch.candidateMatches("唯一（告五人 伴奏）", "王少杰", "唯一", "告五人"))
        // 条目2「告五人 - 《唯一》 - 原版伴奏」原唱=告五人——命中，且原版加分更高
        org.junit.Assert.assertTrue(
            SongMatch.candidateMatches("告五人 - 《唯一》 - 原版伴奏", "告五人", "唯一", "告五人"))
        org.junit.Assert.assertTrue(
            SongMatch.accompanimentScore("告五人 - 《唯一》 - 原版伴奏", "告五人", "唯一", "告五人") >
            SongMatch.accompanimentScore("唯一（告五人 和声伴奏）", "告五人", "唯一", "告五人"))
        // 原唱字段为空/脏数据（填成歌名）才退回标题兜底
        org.junit.Assert.assertTrue(
            SongMatch.candidateMatches("唯一（告五人 伴奏）", "", "唯一", "告五人"))
        org.junit.Assert.assertTrue(
            SongMatch.candidateMatches("唯一（告五人 伴奏）", "唯一", "唯一", "告五人"))
    }

    @Test
    fun accompanimentScoreDuetEitherMember() {
        val tName = "红颜知己"; val tSinger = "王峰/安静"
        // 对唱原版伴奏入选
        assertTrue(SongMatch.accompanimentScore("王峰、安静 - 红颜知己 (原版伴奏)", "王峰、安静", tName, tSinger) >= 0)
        // 任一成员独唱伴奏也入选（用户口径：王峰的安静的都可以）
        assertTrue(SongMatch.accompanimentScore("红颜知己 (降E调伴奏) 安静 版", "安静", tName, tSinger) >= 0)
        assertTrue(SongMatch.accompanimentScore("王峰-红颜知己 (原版伴奏)", "王峰", tName, tSinger) >= 0)
        // 第三方翻唱/演奏不入选
        assertTrue(SongMatch.accompanimentScore("红颜知己(安静 原版 伴奏）", "王少杰", tName, tSinger) == -1)
    }

    @Test
    fun instrumentalDetected() {
        assertTrue(SongMatch.isInstrumental("唯一 伴奏"))
        assertTrue(SongMatch.isInstrumental("纯音乐版"))
        assertFalse(SongMatch.isInstrumental("唯一"))
    }

    @Test
    fun doesNotMatchSameNameDifferentArtist() {
        // 回归：邓紫棋《唯一》不能匹配到王力宏《唯一》伴奏
        val candidateName = "唯一(伴奏)"
        val candidateSinger = "王力宏"
        val targetName = "唯一"
        val targetSinger = "邓紫棋"
        assertTrue(SongMatch.sameName(candidateName, targetName))
        assertFalse(SongMatch.sameSinger(candidateSinger, targetSinger))
    }

    @Test
    fun accompanimentScoreRejectsOtherSingerAndRanksOriginalVersion() {
        // 目标：邓紫棋《喜欢你》
        val tName = "喜欢你"; val tSinger = "邓紫棋"
        // 歌手对 + 原版：同歌手内最高
        assertTrue(SongMatch.accompanimentScore("喜欢你（高品质真正原版）邓紫棋", "邓紫棋", tName, tSinger) == 2)
        // 歌手对、无原版：0 分档
        assertTrue(SongMatch.accompanimentScore("喜欢你（邓紫棋版）高音质", "邓紫棋", tName, tSinger) == 0)
        // 歌手不对：即使标题带原版也不入选（不能混淆版本）
        assertTrue(SongMatch.accompanimentScore("喜欢你 原版伴奏", "瓣落满地", tName, tSinger) == -1)
        assertTrue(SongMatch.accompanimentScore("喜欢你 高音质改版伴奏", "凌晨-music", tName, tSinger) == -1)
        // 歌名对不上：不入选
        assertTrue(SongMatch.accompanimentScore("存在 原版伴奏", "邓紫棋", tName, tSinger) == -1)
        // 同歌手但带小声伴唱降权
        assertTrue(SongMatch.accompanimentScore("喜欢你 带小声伴唱", "邓紫棋", tName, tSinger) == -1)
    }

    @Test
    fun accompanimentPickChoosesHighestRankedAmongSameSinger() {
        val target = "喜欢你" to "邓紫棋"
        val cands = listOf(
            "喜欢你-高音质改版伴奏" to "凌晨-music",          // 歌手不对 -1
            "喜欢你（邓紫棋版）高音质带小声伴唱" to "邓紫棋",  // 伴唱 -1
            "喜欢你（高品质真正原版）邓紫棋" to "邓紫棋",      // 原版 2
            "喜欢你-邓紫棋【高音质】伴奏" to "★朕☆"          // 歌手不对 -1
        )
        val best = cands.filter { SongMatch.accompanimentScore(it.first, it.second, target.first, target.second) >= 0 }
            .maxByOrNull { SongMatch.accompanimentScore(it.first, it.second, target.first, target.second) }
        assertEquals("喜欢你（高品质真正原版）邓紫棋", best!!.first)
    }

    @Test
    fun accompanimentRejectsSameNameDifferentArtistEvenIfTitleMentionsTarget() {
        // 回归：《唯一》同名多曲，原唱字段是别的艺人（告五人/少杰）时，即使标题写了邓紫棋也拒绝
        val tName = "唯一"; val tSinger = "G.E.M.邓紫棋"
        // 原唱字段是真实艺人且对不上：标题带目标歌手也不放行
        assertTrue(SongMatch.accompanimentScore("唯一 邓紫棋 伴奏", "告五人", tName, tSinger) == -1)
        assertTrue(SongMatch.accompanimentScore("唯一男版伴奏（邓紫棋版）", "告五人", tName, tSinger) == -1)
        assertTrue(SongMatch.accompanimentScore("G.E.M.邓紫棋 - 唯一-和声伴奏", "少杰", tName, tSinger) == -1)
        // 原唱字段对上：入选
        assertTrue(SongMatch.accompanimentScore("唯一(邓紫棋)", "G.E.M.邓紫棋", tName, tSinger) >= 0)
        assertTrue(SongMatch.accompanimentScore("唯一 邓紫棋 高音质伴奏", "邓紫棋", tName, tSinger) >= 0)
        // 原唱字段填成歌名本身（脏数据）：退回标题兜底
        assertTrue(SongMatch.accompanimentScore("唯一 -邓紫棋 伴奏", "唯一", "唯一", "邓紫棋") >= 0)
    }
}
