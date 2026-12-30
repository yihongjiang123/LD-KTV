package com.ld.ktv

import com.ld.ktv.source.SongMatch
import org.junit.Assert.*
import org.junit.Test

/** 网易云伴奏严筛规则纯单测：原唱优先、精确歌名防串曲、排除钢琴/Live/变速/导唱与时长不符的剪辑版。 */
class NeteaseAccompanimentScoreTest {

    @Test
    fun rejectsPianoWrongSongLiveGuideVocalTempoAndCutDuration() {
        val pass = SongMatch.NETEASE_ACCOMP_PASS_SCORE
        fun score(t: String, al: String = "江南", ar: String = "林俊杰", dur: Long = 267_000L) =
            SongMatch.neteaseAccompanimentScore(t, al, ar, dur, "江南", "林俊杰", 267_946L)

        assertTrue(score("江南 (伴奏)") >= pass)
        assertEquals(Int.MIN_VALUE, score("江南 (钢琴版伴奏)"))
        assertEquals(Int.MIN_VALUE, score("江南 伴奏（唯美钢琴）"))
        assertEquals(Int.MIN_VALUE, SongMatch.neteaseAccompanimentScore("江南 伴奏", "纯钢琴合集", "某人", 267_000L, "江南", "林俊杰", 267_946L))
        assertEquals(Int.MIN_VALUE, score("江南 伴奏 (Piano Ver.)"))

        // 串名防护：搜「江南 伴奏」实测会混入《死在江南烟雨中》，必须靠精确核心歌名拦掉
        assertEquals(Int.MIN_VALUE, SongMatch.neteaseAccompanimentScore("死在江南烟雨中 (伴奏)", "死在江南烟雨中", "魏小然", 135_000L, "江南", "林俊杰", 267_946L))
        assertEquals(Int.MIN_VALUE, SongMatch.neteaseAccompanimentScore("喜剧演员（伴奏）", "喜剧演员", "江皓南", 257_000L, "演员", "薛之谦", 239_000L))

        // 纯歌名无伴奏标记（且歌手/专辑无伴奏标识）不能混进伴奏；Live / 导唱 / 变速 DJ 也不能进
        assertEquals(Int.MIN_VALUE, score("江南"))
        assertEquals(Int.MIN_VALUE, score("江南 (Live伴奏)"))
        assertEquals(Int.MIN_VALUE, score("江南 现场伴奏"))
        assertEquals(Int.MIN_VALUE, score("江南 伴唱版伴奏"))
        assertEquals(Int.MIN_VALUE, score("江南 DJ伴奏"))
        assertEquals(Int.MIN_VALUE, score("江南 变速伴奏"))

        // 时长严重不符（剪辑/片段版）剔除；差 4s 的正常版放行
        assertEquals(Int.MIN_VALUE, score("江南 (伴奏)", dur = 150_000L))
        assertTrue(score("江南 (伴奏)", dur = 264_000L) >= pass)
    }

    @Test
    fun originalSingerOfficialAccompanimentOutranksCoverAndCloserDurationWinsTies() {
        fun s(title: String, singer: String, dur: Long) =
            SongMatch.neteaseAccompanimentScore(title, "江南", singer, dur, "江南", "林俊杰", 267_946L)
        val official = s("江南 (伴奏)", "林俊杰", 268_000L)
        val cover = s("江南 (伴奏)", "胡彦斌/张碧晨", 254_000L)
        assertTrue("原唱歌手官方伴奏必须排第一档", official > cover)

        val c1 = s("江南 (伴奏)", "张三", 268_000L)
        val c2 = s("江南 (伴奏)", "张三", 272_000L)
        assertTrue("同歌手同标记下时长更接近的排前面", c1 > c2)
    }

    @Test
    fun trackResolverWiresToRealNeteasePriorityConstant() {
        // 防止常量/方法签名被误删的编译与基础契约检查
        assertEquals(50, SongMatch.NETEASE_ACCOMP_PASS_SCORE)
        assertTrue(SongMatch.isPianoVersion("江南 林俊杰(钢琴版)", "江南"))
    }
}
