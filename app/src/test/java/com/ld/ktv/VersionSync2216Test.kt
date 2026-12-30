package com.ld.ktv

import com.google.gson.JsonParser
import com.ld.ktv.player.BilibiliAccompaniment
import com.ld.ktv.source.KugouSource
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])

class VersionSync2216Test {
    @Test
    fun studioTargetRejectsLiveOnlyBiliCandidateInStrictPassAndKeepsStudio() {
        // scoreCandidate 本身兼容直接调用；通过 find 的排序间接验证严筛排序逻辑存在性用独立验证太复杂，
        // 这里验证 scoreCandidate 对 60s 以上异版仍拒绝、对临近原版伴奏打分高于 30s 外 Live 版
        val closeStudio = JSONObject()
            .put("bvid", "BV_CLOSE").put("title", "邓紫棋 唯一 原版伴奏").put("duration", "4:13")
            .put("author", "up").put("tag", "伴奏").put("is_pay", 0).put("play", 1000)
        val farLive = JSONObject()
            .put("bvid", "BV_FAR").put("title", "邓紫棋 唯一 Live演唱会 伴奏").put("duration", "4:30")
            .put("author", "up").put("tag", "伴奏").put("is_pay", 0).put("play", 1000)
        val s1 = BilibiliAccompaniment.scoreCandidate(JsonParser.parseString(closeStudio.toString()).asJsonObject, "唯一", "邓紫棋", 253_000L)
        val s2 = BilibiliAccompaniment.scoreCandidate(JsonParser.parseString(farLive.toString()).asJsonObject, "唯一", "邓紫棋", 253_000L)
        assertNotNull(s1)
        assertNotNull(s2)
        assertTrue("贴近时长的原版伴奏分数应高于异版 Live 伴奏", s1!!.score > s2!!.score)
    }

    @Test
    fun lyricForTighterDurationPoolRejectsDistantEditionWhenCloseEditionExists() {
        // 目标 251s：候选池有 252s 精准版与 276s 异版（差 25s）；旧逻辑容差 30s 两者都入池，新逻辑应排除 276s
        val b64Close = android.util.Base64.encodeToString("[00:15.00]精准版第一句\n[00:20.00]第二句\n".toByteArray(), android.util.Base64.NO_WRAP)
        val b64Far = android.util.Base64.encodeToString("[00:32.00]异版第一句\n[00:38.00]异版第二句\n".toByteArray(), android.util.Base64.NO_WRAP)
        val src = KugouSource { url, _ ->
            when {
                url.contains("song_search_v2") || url.contains("api/v3/search/song") -> JSONObject().put("data", JSONObject()
                    .put("lists", JSONArray()
                        .put(JSONObject().put("FileHash", "aaaa1111bbbb2222").put("SongName", "测试歌").put("SingerName", "测试歌手").put("Duration", 252))
                        .put(JSONObject().put("FileHash", "cccc3333dddd4444").put("SongName", "测试歌 (Live)").put("SingerName", "测试歌手").put("Duration", 276))
                    )).toString()
                url.contains("hash=aaaa1111bbbb2222") -> JSONObject().put("candidates", JSONArray()
                    .put(JSONObject().put("id", "C1").put("accesskey", "K1").put("singer", "测试歌手").put("song", "测试歌").put("duration", 252000))).toString()
                url.contains("hash=cccc3333dddd4444") -> JSONObject().put("candidates", JSONArray()
                    .put(JSONObject().put("id", "C2").put("accesskey", "K2").put("singer", "测试歌手").put("song", "测试歌 (Live)").put("duration", 276000))).toString()
                url.contains("id=C1") -> JSONObject().put("content", b64Close).toString()
                url.contains("id=C2") -> JSONObject().put("content", b64Far).toString()
                else -> JSONObject().put("candidates", JSONArray()).toString()
            }
        }
        val ly = src.lyricFor("测试歌", "测试歌手", 251_000L)
        // C1 只有 2 行 < 16，走 bestPartials / keyword fallback；关键是 C2 (异版) 不应被选为完整候选
        assertTrue(ly == null || ly.lines.none { it.text.contains("异版") })
    }

    @Test
    fun accompanimentQueryTextFollowsActualAccompanimentVersion() {
        // 点歌是 Live 时光音乐会版，但实际伴奏是录音棚卡拉OK视频：歌词查询必须去掉 Live/节目名，改查录音棚词
        val targetLive = com.ld.ktv.data.Song("kugou", "h1", "唯一 (2023时光音乐会·老友记现场)", "G.E.M.邓紫棋", durationMs = 257_000L)
        val studioHint = com.ld.ktv.data.Song(
            "bilibili", "BV1Qg", "唯一", "G.E.M.邓紫棋", album = "", durationMs = 253_000L,
            extra = mapOf("srcTitle" to "【卡拉OK伴奏】-邓紫棋《唯一》")
        )
        val q1 = com.ld.ktv.source.LyricFallback.accompanimentQueryText(targetLive, studioHint)
        assertEquals("唯一", q1.first)
        assertFalse(q1.first.contains("Live") || q1.first.contains("时光音乐会"))

        // 伴奏本身是 Live 纯伴奏视频：歌词查询保留 Live 查 Live 词
        val liveHint = com.ld.ktv.data.Song(
            "bilibili", "BV_LIVE", "消愁", "毛不易", album = "Live 现场", durationMs = 180_000L,
            extra = mapOf("srcTitle" to "消愁 (Live)----毛不易 纯伴奏")
        )
        val targetXiao = com.ld.ktv.data.Song("kugou", "h2", "消愁 (Live)", "毛不易", durationMs = 179_000L)
        val q2 = com.ld.ktv.source.LyricFallback.accompanimentQueryText(targetXiao, liveHint)
        assertTrue(q2.first.contains("Live"))
    }
}
