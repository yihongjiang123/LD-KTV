package com.ld.ktv

import com.google.gson.JsonObject
import com.ld.ktv.data.Song
import com.ld.ktv.player.MVResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MVResolverTest {

    // ---------- B 站时长解析 ----------

    @Test
    fun parsesMmSsDuration() {
        assertEquals(232_000L, MVResolver.parseBiliDuration("3:52"))
        assertEquals(64_000L, MVResolver.parseBiliDuration("1:04"))
    }

    @Test
    fun parsesHHmmSsDuration() {
        assertEquals(3_660_000L, MVResolver.parseBiliDuration("1:01:00"))
    }

    @Test
    fun invalidDurationReturnsZero() {
        assertEquals(0L, MVResolver.parseBiliDuration(""))
        assertEquals(0L, MVResolver.parseBiliDuration("abc"))
        assertEquals(0L, MVResolver.parseBiliDuration("3:x2"))
    }

    // ---------- MV 候选匹配 ----------

    private fun mvJson(name: String, artist: String): JsonObject = JsonObject().apply {
        addProperty("name", name)
        addProperty("artistName", artist)
    }

    @Test
    fun matchesByArtistName() {
        val song = Song("netease", "1", "光的方向", "张碧晨")
        assertTrue(MVResolver.isMvMatch(mvJson("光的方向 官方MV", "张碧晨"), song))
    }

    @Test
    fun rejectsNameOnlyDifferentArtist() {
        // 硬门槛：歌手对不上的同名 MV 不要，不能串版本
        val song = Song("netease", "1", "光的方向", "张碧晨")
        assertFalse(MVResolver.isMvMatch(mvJson("光的方向MV版", "某某翻唱"), song))
    }

    @Test
    fun rejectsUnrelatedMv() {
        val song = Song("netease", "1", "光的方向", "张碧晨")
        assertFalse(MVResolver.isMvMatch(mvJson("别的歌MV", "别的歌手"), song))
    }

    // ---------- B 站候选筛选 ----------

    private fun biliJson(title: String, author: String, tag: String = "", desc: String = ""): JsonObject = JsonObject().apply {
        addProperty("bvid", "BV1xx")
        addProperty("title", title)
        addProperty("author", author)
        addProperty("tag", tag)
        addProperty("description", desc)
        addProperty("duration", "4:18")
    }

    @Test
    fun biliAcceptsOfficialProgramLive() {
        val song = Song("fivesing", "1", "唯一", "邓紫棋")
        val o = biliJson("【时光音乐会】G.E.M.邓紫棋《唯一》", "咪咕音乐官方")
        assertTrue(MVResolver.biliEligible(o, song))
        assertTrue(MVResolver.biliScore(o, song) >= MVResolver.PASS_MV)
    }

    @Test
    fun biliAcceptsConcertLiveStage() {
        val song = Song("fivesing", "2", "破局者", "张杰")
        val o = biliJson("【张杰】《破局者》-1982开往未·LIVE 巡回演唱会", "张杰")
        assertTrue(MVResolver.biliEligible(o, song))
        assertTrue(MVResolver.biliScore(o, song) >= MVResolver.PASS_MV)
    }

    @Test
    fun biliAcceptsLiveTitleWithoutOfficialAuthor() {
        val song = Song("fivesing", "3", "唯一", "邓紫棋")
        val o = biliJson("【4K60FPS Hi-Res】邓紫棋《唯一》神级现场", "刘氏博物馆")
        assertTrue(MVResolver.biliEligible(o, song))
        assertTrue(MVResolver.biliScore(o, song) >= MVResolver.PASS_MV)
    }

    @Test
    fun biliRejectsScoreAndPlaylistAndCover() {
        val song = Song("fivesing", "4", "唯一", "邓紫棋")
        assertFalse(MVResolver.biliEligible(biliJson("【光遇乐谱】《唯一》邓紫棋版超还原", "绵羊制谱"), song))
        assertFalse(MVResolver.biliEligible(biliJson("循环歌单｜《唯一》邓紫棋", "美妙音乐汇"), song))
        assertFalse(MVResolver.biliEligible(biliJson("淡淡emo嗓《唯一》cover:邓紫棋", "小花居呀"), song))
    }

    @Test
    fun biliRejectsDifferentArtistAndWrongSong() {
        val song = Song("fivesing", "5", "唯一", "邓紫棋")
        assertFalse(MVResolver.biliEligible(biliJson("唯一（伴奏）王力宏版", "老王"), song))
        assertFalse(MVResolver.biliEligible(biliJson("存在 邓紫棋 原版伴奏", "xxxx"), song))
    }

    @Test
    fun fanMadeMvIsLowestTierButKeptAboveReview() {
        val song = Song("fivesing", "6", "唯一", "邓紫棋")
        val fan = biliJson("【4K60FPS】邓紫棋《唯一》粉丝自制MV", "音乐私藏馆")
        val official = biliJson("邓紫棋《唯一》官方MV", "邓紫棋")
        assertTrue(MVResolver.biliScore(fan, song) >= MVResolver.PASS_MV)
        assertTrue(MVResolver.biliScore(fan, song) < MVResolver.biliScore(official, song))
    }

    @Test
    fun biliAcceptsStageRepostByTagEvenIfTitleLacksStageWord() {
        // 舞台二传标题只写“4K修复”，现场信息在标签里（我是歌手/音乐现场/华语现场），应合格
        val song = Song("fivesing", "7", "离歌", "张靓颖")
        val o = biliJson("【4K修复】张靓颖《离歌》", "零丁洋不好re",
            tag = "离歌,信乐团,张靓颖,音乐现场,我是歌手,华语现场,4K修复")
        assertTrue(MVResolver.biliEligible(o, song))
        assertTrue(MVResolver.biliScore(o, song) >= MVResolver.PASS_MV)
    }

    @Test
    fun biliRejectsTagBasedFanContent() {
        val song = Song("fivesing", "8", "离歌", "张靓颖")
        // 音高测量（标签带音高测量）
        assertFalse(MVResolver.biliEligible(biliJson(
            "【张靓颖】《离歌》（Live）全曲音高测量", "白洛燊", tag = "现场,离歌,音域,LIVE,音高测量"), song))
        // 鼓谱翻奏
        assertFalse(MVResolver.biliEligible(biliJson(
            "张靓颖-离歌 (Live) 鼓谱 动态鼓谱", "金牌乐手网", tag = "鼓谱,live"), song))
        // 发声可视化
        assertFalse(MVResolver.biliEligible(biliJson(
            "林俊杰《我们的爱》全曲发声可视化", "其他昵称", tag = "音乐可视化,演唱会"),
            Song("fivesing", "9", "我们的爱", "林俊杰")))
    }

    @Test
    fun biliHardRejectsReviewVideosEvenWithHighScoreSignals() {
        // 本次定稿：锐评/音高对比/测评解析大幅降分放最后（不是 -999 硬拒），正常情况因低分不优先
        val song = Song("fivesing", "10", "唯一", "邓紫棋")
        val o = biliJson("邓紫棋《唯一》官方舞台深度解析", "咪咕音乐官方",
            tag = "邓紫棋,唯一,解析", desc = "逐句版本对比")
        val score = MVResolver.biliScore(o, song)
        assertTrue(score > -999)
        assertTrue(score < MVResolver.biliScore(biliJson("邓紫棋《唯一》官方MV", "邓紫棋"), song))
        assertFalse(MVResolver.biliEligible(o, song))
    }

    // ---------- 内置背景风格匹配 ----------

    @Test
    fun guofengKeywordsPickGuofengBackground() {
        assertEquals("bg_guofeng", MVResolver.builtinStyleOf(Song("fivesing", "1", "江湖再见", "某人")))
        assertEquals("bg_guofeng", MVResolver.builtinStyleOf(Song("fivesing", "2", "桃花诺", "古风歌手")))
        assertEquals("bg_guofeng", MVResolver.builtinStyleOf(Song("fivesing", "3", "雨巷", "水墨青衣")))
    }

    @Test
    fun otherSongsPickPopBackground() {
        assertEquals("bg_pop", MVResolver.builtinStyleOf(Song("netease", "4", "光的方向", "张碧晨")))
        assertEquals("bg_pop", MVResolver.builtinStyleOf(Song("netease", "5", "晴天", "周杰伦")))
    }

    // ---------- DASH MPD 构建 ----------

    private fun dashJson(): String {
        val avc480 = """{"id":32,"codecid":7,"codecs":"avc1.64001F","bandwidth":610829,
            "width":852,"height":480,"mimeType":"video/mp4",
            "baseUrl":"https://upos.example.com/m480.m4s?k=1&t=2",
            "backupUrl":["https://upos.example.com/b480.m4s"],
            "SegmentBase":{"Initialization":"0-990","indexRange":"991-1634"}}"""
        val hevc480 = """{"id":32,"codecid":12,"codecs":"hvc1.1.6.L120.90","bandwidth":373155,
            "width":852,"height":480,"mimeType":"video/mp4",
            "baseUrl":"https://upos.example.com/h480.m4s",
            "SegmentBase":{"Initialization":"0-990","indexRange":"991-1634"}}"""
        val avc360 = """{"id":16,"codecid":7,"codecs":"avc1.64001E","bandwidth":351405,
            "width":640,"height":360,"mimeType":"video/mp4",
            "baseUrl":"https://upos.example.com/m360.m4s",
            "SegmentBase":{"Initialization":"0-970","indexRange":"971-1500"}}"""
        return """{"code":0,"data":{"dash":{"duration":258,"minBufferTime":1.5,
            "video":[$hevc480,$avc480,$avc360]}}}"""
    }

    @Test
    fun dashMpdKeepsAvcOnlySortedByQuality() {
        val mpd = MVResolver.buildDashMpd(dashJson())
        assertNotNull(mpd)
        mpd!!.let {
            // 只保留 AVC 轨：HEVC 的 hvc1 不出现
            assertFalse(it.contains("hvc1"))
            // 低配固定单轨：只留最高 H.264 Representation，HEVC 与低档 ABR 轨均不出现
            assertTrue(it.contains("avc1.64001F"))
            assertFalse(it.contains("avc1.64001E"))
            assertEquals(1, it.split("<Representation ").size - 1)
            // 时长与最小缓冲写入
            assertTrue(it.contains("mediaPresentationDuration=\"PT258S\""))
            assertTrue(it.contains("minBufferTime=\"PT1S\"") || it.contains("minBufferTime=\"PT2S\"") || it.contains("minBufferTime=\"PT1.5S\"") || it.contains("minBufferTime=\"PT1"))
            // 选定可用单链写入并做 XML 转义（固定单 Representation，不做 ABR 多档列表）
            assertTrue(it.contains("m480.m4s?k=1&amp;t=2"))
            // SegmentBase 区间写入
            assertTrue(it.contains("indexRange=\"991-1634\""))
            assertTrue(it.contains("<Initialization range=\"0-990\"/>"))
        }
    }

    @Test
    fun dashMpdRejectsNoAvcOrBadCode() {
        // 无 AVC 轨：返回 null，走 mp4 兜底
        val hevcOnly = """{"code":0,"data":{"dash":{"duration":100,"minBufferTime":1.5,
            "video":[{"id":32,"codecid":12,"codecs":"hvc1.1","bandwidth":1,"width":640,"height":360,
            "baseUrl":"https://a/m.m4s","SegmentBase":{"Initialization":"0-1","indexRange":"2-9"}}]}}}"""
        assertNull(MVResolver.buildDashMpd(hevcOnly))
        // 接口错误码：返回 null
        assertNull(MVResolver.buildDashMpd("""{"code":-404,"data":null}"""))
    }
}
