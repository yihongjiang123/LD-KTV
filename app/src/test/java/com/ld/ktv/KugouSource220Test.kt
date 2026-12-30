package com.ld.ktv

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.source.KugouSource
import com.ld.ktv.source.TrackKind
import com.ld.ktv.util.Prefs
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.URLDecoder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KugouSource220Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Prefs.init(context)
    }

    private fun b64(s: String): String = Base64.encodeToString(s.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    private fun songItem(hash: String, title: String, singer: String, durSec: Long = 260L, mvhash: String = ""): String =
        JSONObject()
            .put("hash", hash)
            .put("songname", title)
            .put("singername", singer)
            .put("duration", durSec)
            .put("pay_type", 0)
            .put("songname_original", title.substringBefore("（").substringBefore(" ("))
            .apply { if (mvhash.isNotBlank()) put("mvhash", mvhash) }
            .toString()

    @Test
    fun accompanimentRejectsPianoLiveWrongTitleAndCoverSingerAndPicksOriginalVersion() {
        val requested = mutableListOf<String>()
        val fakeHttp: (String, Map<String, String>) -> String = { url, _ ->
            requested.add(url)
            when {
                url.contains("api/v3/search/song") || url.contains("song_search_v2") -> JSONObject().put(
                    "data", JSONObject()
                        .put("info", org.json.JSONArray()
                            .put(JSONObject(songItem("h0", "江南 (伴奏)", "林俊杰")).put("pay_type", 3))
                            .put(JSONObject(songItem("h1", "江南 (钢琴版伴奏)", "林俊杰")))
                            .put(JSONObject(songItem("h_bad1", "江南水乡 (伴奏)", "林俊杰")))
                            .put(JSONObject(songItem("h_bad2", "江南 (Live)", "林俊杰")))
                            .put(JSONObject(songItem("h_bad3", "江南 (消音版伴奏)", "林俊杰")))
                            .put(JSONObject(songItem("h_bad4", "江南 (伴奏)", "马浩瀚")))
                            .put(JSONObject(songItem("h2", "江南 (原版伴奏)", "林俊杰")))
                        )
                        .put("lists", org.json.JSONArray()
                            .put(JSONObject().put("FileHash", "h0").put("SongName", "江南 (伴奏)").put("SingerName", "林俊杰").put("Duration", 260).put("PayType", 3))
                            .put(JSONObject().put("FileHash", "h1").put("SongName", "江南 (钢琴版伴奏)").put("SingerName", "林俊杰").put("Duration", 260).put("PayType", 0))
                            .put(JSONObject().put("FileHash", "h2").put("SongName", "江南 (原版伴奏)").put("SingerName", "林俊杰").put("Duration", 260).put("PayType", 0))
                        )
                ).toString()

                url.contains("hash=h0") -> JSONObject().put("status", 0).put("error", "需要付费").toString()
                url.contains("trackercdn.kugou.com/i/v2/") -> JSONObject().put("status", 2).toString()
                url.contains("hash=h2") || url.contains("Hash=h2") -> JSONObject().put("status", 1).put("url", "http://cdn.test/kg_h2.mp3").put("timeLength", 260).toString()
                else -> "{}"
            }
        }
        val src = KugouSource(fakeHttp)
        val song = com.ld.ktv.data.Song("kugou", "origHash", "江南", "林俊杰", durationMs = 260_000L)
        val track = src.accompaniment(song)
        assertNotNull(track)
        assertEquals("http://cdn.test/kg_h2.mp3", track!!.url)
        assertEquals("h2", track.lyricHint?.extra?.get("hash"))
        // 钢琴版/翻唱他人伴奏不被拿来试链（只请求 h0 与原版 h2）
        assertTrue(requested.none { it.contains("hash=h1") || it.contains("Hash=h1") })
    }

    @Test
    fun kugouReturnsNullWhenOnlyWrongSongOrLiveOrXiaoyinExistsSoBilibiliGetsCalled() {
        // 真实复刻《万物灵》《沉默的羔羊》《句号》酷狗搜索结果：酷狗必须返回 null，绝不拿 Live 原曲/万物有灵/消音版/翻唱版冒充
        val mockKgJson = JSONObject().put("data", JSONObject().put("lists", org.json.JSONArray()
            .put(JSONObject().put("FileHash", "a1").put("SongName", "万物有灵 (伴奏)").put("SingerName", "小蓝背心").put("Duration", 217).put("PayType", 3))
            .put(JSONObject().put("FileHash", "a2").put("SongName", "万物灵 (Live)").put("SingerName", "海来阿木").put("Duration", 242).put("PayType", 3))
            .put(JSONObject().put("FileHash", "a3").put("SongName", "我愿 (和声伴奏)").put("SingerName", "左溢").put("Duration", 211).put("PayType", 3))
            .put(JSONObject().put("FileHash", "b1").put("SongName", "句号 (消音版伴奏|消音伴奏)").put("SingerName", "G.E.M.邓紫棋").put("Duration", 233).put("PayType", 0))
            .put(JSONObject().put("FileHash", "b2").put("SongName", "句号 (片段版伴奏)").put("SingerName", "G.E.M.邓紫棋").put("Duration", 60).put("PayType", 0))
            .put(JSONObject().put("FileHash", "b3").put("SongName", "句号 (伴奏)").put("SingerName", "马浩瀚").put("Duration", 182).put("PayType", 0))
        )).toString()
        val src = KugouSource { url, _ ->
            if (url.contains("search")) mockKgJson
            else JSONObject().put("status", 1).put("url", "http://cdn.test/should_not_be_used.mp3").put("timeLength", 200).toString()
        }
        assertNull(src.accompaniment(com.ld.ktv.data.Song("kugou", "1", "万物灵", "周深", durationMs = 199_000L)))
        assertNull(src.accompaniment(com.ld.ktv.data.Song("kugou", "2", "句号", "G.E.M.邓紫棋", durationMs = 235_000L)))
    }

    @Test
    fun lyricByHashDownloadsExactMatchingLrcWithoutKeywordSearch() {
        val lrc = "[ar:林俊杰]\n[00:01.00]风到这里就是粘\n[00:06.00]粘住过客的思念\n"
        val urls = mutableListOf<String>()
        val src = KugouSource { url, _ ->
            urls.add(url)
            when {
                url.contains("kugou.com/search") && url.contains("hash=acchash123") -> JSONObject()
                    .put("status", 200)
                    .put(
                        "candidates",
                        org.json.JSONArray().put(JSONObject().put("id", "L1").put("accesskey", "K1").put("song", "江南 (伴奏)").put("singer", "林俊杰"))
                    ).toString()
                url.contains("kugou.com/download") && url.contains("id=L1") && url.contains("accesskey=K1") -> JSONObject()
                    .put("fmt", "lrc").put("content", b64(lrc)).toString()
                else -> JSONObject().toString()
            }
        }
        val ly = src.lyricByHash("acchash123")
        assertNotNull(ly)
        assertEquals(listOf("风到这里就是粘", "粘住过客的思念"), ly!!.lines.map { it.text })
        assertTrue(urls.none { it.contains("keyword=") }) // 未走关键词模糊搜索

        // lyric(song) 优先走 hash 而不是关键词搜索
        urls.clear()
        val viaLyric = src.lyric(com.ld.ktv.data.Song("kugou", "acchash123", "江南", "林俊杰", extra = mapOf("hash" to "acchash123")))
        assertNotNull(viaLyric)
        assertTrue(urls.first { it.contains("search") }.contains("hash=acchash123"))
        assertTrue(urls.none { URLDecoder.decode(it, "UTF-8").contains("keyword=") })
    }

    @Test
    fun cookieVerifyUnlocksVipProbeAndSavesNormalizedSession() {
        var sawCookieHeader: String? = null
        var sawTokenParam: String? = null
        val src = KugouSource { url, headers ->
            when {
                url.contains("gateway.kugou.com/v5/url") -> {
                    sawCookieHeader = headers["Cookie"]
                    sawTokenParam = url.substringAfter("token=", "").substringBefore("&")
                    if (headers["Cookie"]?.contains("token=goodtoken") == true) {
                        JSONObject().put("status", 1).put("url", org.json.JSONArray().put("http://cdn.test/vip_full.mp3")).toString()
                    } else {
                        JSONObject().put("status", 2).put("error_code", 20018).put("error", "需要付费").toString()
                    }
                }
                else -> "{}"
            }
        }
        // 错误 Cookie 校验失败不保存
        try {
            src.saveCookieAndVerify("KuGoo=wrongtoken") // 无 t= 字段也不是合法 token 串格式
            fail("错误VIP Cookie不应通过校验")
        } catch (e: IllegalArgumentException) {
            assertFalse(e.message.isNullOrBlank())
        }
        assertNull(src.cookie())

        // 官网复合 KuGoo Cookie：token 在 t= 子字段，userid 在 KugooID
        val nick = src.saveCookieAndVerify("Cookie: KuGoo=KugooID=888&t=goodtoken&a_id=1014; kg_mid=abc")
        assertNotNull(nick)
        assertEquals("token=goodtoken; userid=888; appid=1014; mid=abc", src.cookie())
        assertEquals(nick, Prefs.nickname("kugou"))
        assertTrue(sawCookieHeader.orEmpty().contains("token=goodtoken"))
        src.clearLogin()
        assertNull(src.cookie())
    }

    @Test
    fun missingAccompanimentFailsFastWithinBudget() {
        var playCalls = 0
        val src = KugouSource { url, _ ->
            when {
                url.contains("api/v3/search/song") -> JSONObject().put(
                    "data",
                    JSONObject().put(
                        "info",
                        org.json.JSONArray().apply {
                            repeat(15) { put(JSONObject(songItem("unplay_$it", "江南 伴奏$it", "林俊杰"))) }
                        }
                    )
                ).toString()
                url.contains("trackercdn.kugou.com/i/v2/") -> JSONObject().put("status", 2).toString()
                url.contains("gateway.kugou.com/v5/url") -> {
                    playCalls++
                    Thread.sleep(120L)
                    JSONObject().put("status", 0).put("error", "无版权").toString()
                }
                else -> "{}"
            }
        }
        val t0 = System.currentTimeMillis()
        val res = src.accompaniment(com.ld.ktv.data.Song("kugou", "x", "找不到的歌XYZ", "歌手"))
        val cost = System.currentTimeMillis() - t0
        assertNull(res)
        assertTrue("找不到伴奏时耗时必须短，实际 ${cost}ms", cost < 3_500L)
        assertTrue("每组候选限制最多尝试 4 条", playCalls <= 8)
    }

    @Test
    fun searchParsesMvhashIntoExtra() {
        val src = KugouSource { _, _ ->
            JSONObject().put("data", JSONObject().put("info", org.json.JSONArray().put(JSONObject(songItem("hh", "江南", "林俊杰", 269L, "mv_hash_1"))))).toString()
        }
        val list = src.search("江南", 10)
        assertEquals(1, list.size)
        assertEquals("mv_hash_1", list[0].extra["mvhash"])
    }
}
