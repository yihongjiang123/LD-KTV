package com.ld.ktv

import com.ld.ktv.data.Song
import com.ld.ktv.player.KugouMv
import com.ld.ktv.player.MVResolver
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KugouMv220Test {

    @After
    fun tearDown() {
        KugouMv.resetForTest()
    }

    private fun playJson(): String = JSONObject()
        .put("status", 1)
        .put("errcode", 0)
        .put(
            "mvdata",
            JSONObject()
                .put("hd", JSONObject().put("downurl", "http://fsmvpc.kugou.com/a/hd.mkv").put("bitrate", 1_000_000))
                .put("sd", JSONObject().put("downurl", "http://fsmvpc.kugou.com/a/sd.mkv").put("bitrate", 500_000))
        ).toString()

    @Test
    fun mvSearchScoringPrefersExactOfficialOverSpecialAndSkipsChorusClip() {
        val searchJson = JSONObject().put(
            "data", JSONObject().put(
                "info",
                org.json.JSONArray()
                    .put(JSONObject().put("hash", "mv_special").put("filename", "江南(王者荣耀特别版)").put("singername", "林俊杰、王者荣耀").put("duration", 258))
                    .put(JSONObject().put("hash", "mv_official").put("filename", "江南").put("singername", "林俊杰").put("duration", 269))
                    .put(JSONObject().put("hash", "mv_chorus").put("filename", "江南(副歌版)").put("singername", "林俊杰").put("duration", 36))
            )
        ).toString()
        val ranked = KugouMv.scoreSearchCandidates(searchJson, Song("kugou", "h", "江南", "林俊杰", durationMs = 269_000L))
        assertEquals("mv_official", ranked.first().hash)
        assertTrue(ranked.none { it.hash == "mv_chorus" })
    }

    @Test
    fun parsePlayJsonKeepsHttpProgressiveMkvAndKugouHeaders() {
        val clips = KugouMv.parseMvPlayJson("mv_official", playJson())
        assertEquals(2, clips.size)
        assertEquals("http://fsmvpc.kugou.com/a/hd.mkv", clips[0].url) // CDN 只支持 HTTP，禁止改成 https
        assertTrue(clips.all { it.streamKind == MVResolver.StreamKind.PROGRESSIVE_H264 })
        assertTrue(clips.all { it.sourceTag == "kugou" })
        assertTrue(clips.all { it.headers["User-Agent"]?.contains("kugou") == true || it.headers["Referer"]?.contains("kugou") == true })
    }

    @Test
    fun findClipsUsesSongMvhashDirectlyWithoutMvSearch() {
        val urls = mutableListOf<String>()
        KugouMv.httpGetForTest = { url, _ ->
            urls.add(url)
            when {
                url.contains("mv.php?cmd=100") && url.contains("hash=mv_direct_1") -> playJson()
                else -> error("不应发起额外MV搜索或无关请求: $url")
            }
        }
        val song = Song("kugou", "hash1", "江南", "林俊杰", durationMs = 269_000L, extra = mapOf("mvhash" to "mv_direct_1"))
        val clips = KugouMv.findClips(song)
        assertEquals(2, clips.size)
        assertTrue(urls.none { it.contains("search/mv") })
    }

    @Test
    fun findClipsFallsBackToMvSearchWhenMvhashEmpty() {
        val urls = mutableListOf<String>()
        KugouMv.httpGetForTest = { url, _ ->
            urls.add(url)
            when {
                url.contains("api/v3/search/mv") -> JSONObject().put(
                    "data", JSONObject().put(
                        "info", org.json.JSONArray().put(
                            JSONObject().put("hash", "mv_s").put("filename", "江南").put("singername", "林俊杰").put("duration", 269)
                        )
                    )
                ).toString()
                url.contains("mv.php?cmd=100") && url.contains("hash=mv_s") -> playJson()
                else -> "{}"
            }
        }
        val song = Song("kugou", "hash2", "江南", "林俊杰", durationMs = 269_000L)
        val clips = KugouMv.findClips(song)
        assertEquals(2, clips.size)
        assertTrue(urls.any { it.contains("api/v3/search/mv") })
    }

    @Test
    fun kugouMvPriorityPlanFallsBackFastWhenEmpty() {
        KugouMv.findClipsLoaderForTest = { emptyList() }
        assertTrue(KugouMv.shouldLoadFromKugou())
        assertTrue(KugouMv.findClips(Song("kugou", "none", "不存在的歌XYZ", "无人歌手")).isEmpty())
    }
}
