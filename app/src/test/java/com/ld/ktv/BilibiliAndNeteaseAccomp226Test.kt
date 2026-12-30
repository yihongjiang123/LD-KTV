package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.player.BilibiliAccompaniment
import com.ld.ktv.player.TrackResolver
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.NeteaseSource
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.source.QrState
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.util.Prefs
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BilibiliAndNeteaseAccomp226Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        CacheManager.init(context)
        CacheManager.clearAll()
        Prefs.init(context)
        SourceManager.init(context)
    }

    @After
    fun tearDown() {
        BilibiliAccompaniment.httpGetForTest = null
        TrackResolver.biliAccompLoaderForTest = null
    }

    private fun biliItem(bvid: String, title: String, dur: String, play: Int = 10000, author: String = "up主") =
        JSONObject()
            .put("bvid", bvid)
            .put("title", title)
            .put("duration", dur)
            .put("play", play)
            .put("author", author)
            .put("is_pay", 0)

    @Test
    fun bilibiliAccompanimentFiltersPianoTeachingAndWrongTitleAndPicksBestDashAudio() {
        val seenUrls = mutableListOf<String>()
        val searchJson = JSONObject().put("code", 0).put("data", JSONObject().put("result", JSONArray().put(
            JSONObject().put("result_type", "video").put("data", JSONArray()
                .put(biliItem("BV_PIANO", "<em class=\"keyword\">后来</em> 唯美钢琴伴奏", "5:30"))
                .put(biliItem("BV_DUET", "后来 精消带伴唱伴奏", "5:47"))
                .put(biliItem("BV_OTHER_SONG", "后来的我们 伴奏", "5:40"))
                .put(biliItem("BV_SHORT", "后来 片段伴奏", "0:50"))
                .put(biliItem("BV_TEACH", "后来 吉他谱 伴奏教学", "5:47"))
                .put(biliItem("BV_OK", "刘若英《<em class=\"keyword\">后来</em>》高品质立体声原版伴奏", "5:47", 66806))
            )
        ))).toString()

        BilibiliAccompaniment.httpGetForTest = { url, _ ->
            seenUrls.add(url)
            when {
                url.contains("search/all/v2") -> searchJson
                url.contains("view?bvid=BV_OK") -> JSONObject().put("code", 0).put("data", JSONObject()
                    .put("cid", 998877)
                    .put("pages", JSONArray().put(JSONObject().put("cid", 998877).put("part", "后来原版伴奏")))).toString()
                url.contains("playurl") -> JSONObject().put("code", 0).put("data", JSONObject().put("dash", JSONObject()
                    .put("audio", JSONArray()
                        .put(JSONObject().put("bandwidth", 65704).put("codecs", "mp4a.40.2")
                            .put("baseUrl", "https://cdn-low.bilivideo.com/audio64.m4s"))
                        .put(JSONObject().put("bandwidth", 99083).put("codecs", "mp4a.40.2")
                            .put("baseUrl", "https://cdn-high.bilivideo.com/audio128.m4s")
                            .put("backupUrl", JSONArray().put("https://backup.bilivideo.com/audio128.m4s")))
                    ))).toString()
                else -> error("unexpected url $url")
            }
        }

        val song = Song("kugou", "k1", "后来", "刘若英", durationMs = 347_000L)
        val tr = BilibiliAccompaniment.find(song)
        assertNotNull(tr)
        assertEquals("https://cdn-high.bilivideo.com/audio128.m4s", tr!!.url)
        assertEquals(TrackKind.PLATFORM_ACCOMP, tr.kind)
        assertEquals("bilibili", tr.sourceId)
        assertEquals("BiliTV/5.15.0", tr.headers["User-Agent"])
        assertEquals("https://www.bilibili.com/video/BV_OK", tr.headers["Referer"])
        assertTrue(seenUrls.none { it.contains("view?bvid=BV_PIANO") })
        assertTrue(seenUrls.any { it.contains("bvid=BV_OK") })

        // avoidUrl 避开首选主 CDN 地址后自动换同流备用地址
        val tr2 = BilibiliAccompaniment.find(song, avoidUrl = tr.url)
        assertNotNull(tr2)
        assertNotEquals(tr.url, tr2!!.url)
    }

    @Test
    fun neteaseLooseFallbackFindsAccompanimentWhenStrictDurationOrPrefixRejects() {
        val ne = NeteaseSource()
        // 目标《后来》341.4s：候选「刘若英 - 后来 伴奏」367s（时长差 25.6s > 18s 严格拒绝、宽松接受），外加一个钢琴干扰项
        val searchResp = JSONObject().put("result", JSONObject().put("songs", JSONArray()
            .put(JSONObject().put("id", 2001).put("name", "后来 (唯美钢琴伴奏)").put("duration", 350000)
                .put("artists", JSONArray().put(JSONObject().put("name", "一宁")))
                .put("album", JSONObject().put("name", "钢琴集")))
            .put(JSONObject().put("id", 2002).put("name", "刘若英 - 后来 伴奏").put("duration", 367000)
                .put("artists", JSONArray().put(JSONObject().put("name", "刘若英")))
                .put("album", JSONObject().put("name", "后来伴奏合辑")))
        )).toString()
        val requestedIds = mutableListOf<String>()
        ne.httpGetForTest = { url, _ ->
            when {
                url.contains("/api/search/get?") -> searchResp
                url.contains("/api/song/enhance/player/url") -> {
                    requestedIds.add(url)
                    JSONObject().put("code", 200).put("data", JSONArray().put(
                        JSONObject().put("id", 2002).put("url", "https://m701.music.126.net/accomp2002.mp3").put("code", 200)
                    )).toString()
                }
                else -> "{}"
            }
        }
        try {
            val tr = ne.accompaniment(Song("kugou", "x", "后来", "刘若英", durationMs = 341_400L))
            assertNotNull(tr)
            assertEquals("https://m701.music.126.net/accomp2002.mp3", tr!!.url)
            assertEquals("netease", tr.sourceId)
            assertTrue(requestedIds.isNotEmpty() && requestedIds.first().contains("ids=[2002]"))
        } finally {
            ne.httpGetForTest = null
        }
    }

    private open class StubSource(override val id: String) : MusicSource {
        override val label: String = id
        var track: Track? = null
        var sleepMs: Long = 0L
        var calls = 0
        override fun cookie(): String? = null
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> = emptyList()
        override fun lyric(song: Song): Lyric? = null
        override fun coverUrl(song: Song): String? = null
        override fun original(song: Song): Track? = Track("https://orig.example.com/o.mp3", TrackKind.ORIGINAL, sourceId = id)
        override fun accompaniment(song: Song): Track? {
            calls++
            if (sleepMs > 0) try { Thread.sleep(sleepMs) } catch (_: InterruptedException) { }
            return track
        }
        override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
        override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(QrState.WAITING)
    }

    @Test
    fun trackResolverFallsBackToBilibiliOrNeteaseBeforeFiveSingAndSupportsAvoidUrl() {
        val kg = StubSource("kugou")
        val ne = StubSource("netease")
        val five = StubSource("fivesing")
        SourceManager.register(kg)
        SourceManager.register(ne)
        SourceManager.register(five)

        val song = Song("kugou", "fb-226", "某冷门歌", "某歌手", durationMs = 200_000L)
        // B站即使比网易云慢一拍（B站 400ms，网易云 50ms），只要 B站 有货就优先 B站
        five.track = Track("https://5sing.example.com/fast.mp3", TrackKind.PLATFORM_ACCOMP, sourceId = "fivesing")
        ne.track = Track("https://m701.music.126.net/fast_ne.mp3", TrackKind.PLATFORM_ACCOMP, sourceId = "netease")
        TrackResolver.biliAccompLoaderForTest = { _, _ ->
            Thread.sleep(400)
            Track("https://upos-sz-mirror.bilivideo.com/bili_acc.m4s", TrackKind.PLATFORM_ACCOMP, sourceId = "bilibili")
        }
        val out = TrackResolver.resolve(context, song, wantAccompaniment = true)
        assertNotNull(out)
        assertEquals("bilibili", out!!.track.sourceId)
        assertEquals("B站兜底伴奏", out.note)

        // B站确认无伴奏后，立即用已返回的网易云，不等慢速 5sing（1.5s）
        TrackResolver.biliAccompLoaderForTest = { _, _ -> null }
        five.sleepMs = 1_500L
        ne.sleepMs = 100L
        CacheManager.clearAll()
        val tNe = System.currentTimeMillis()
        val outNe = TrackResolver.resolve(context, song.copy(id = "fb-226-ne"), wantAccompaniment = true)
        val costNe = System.currentTimeMillis() - tNe
        assertNotNull(outNe)
        assertEquals("netease", outNe!!.track.sourceId)
        assertTrue("B站无伴奏后应立即切网易云而非等满5sing慢请求 cost=$costNe", costNe < 1_200L)
        five.sleepMs = 0L
        ne.track = null

        // B站与网易云都 miss -> 5sing 兜底仍保留可用
        TrackResolver.biliAccompLoaderForTest = { _, _ -> null }
        CacheManager.clearAll()
        val out2 = TrackResolver.resolve(context, song.copy(id = "fb-226-2"), wantAccompaniment = true)
        assertNotNull(out2)
        assertEquals("fivesing", out2!!.track.sourceId)

        // avoidUrl：5sing 返回的 URL 若正是失败 avoidUrl，则不再用同一个地址重复失败
        val failedUrl = "https://5sing.example.com/fast.mp3"
        TrackResolver.biliAccompLoaderForTest = { _, _ ->
            Track("https://upos-sz-mirror.bilivideo.com/other_bv.m4s", TrackKind.PLATFORM_ACCOMP, sourceId = "bilibili")
        }
        val out3 = TrackResolver.resolve(context, song.copy(id = "fb-226-3"), wantAccompaniment = true, avoidUrl = failedUrl)
        assertNotNull(out3)
        assertNotEquals(failedUrl, out3!!.track.url)
        assertEquals("bilibili", out3.track.sourceId)
    }

    @Test
    fun bilibiliAccompanimentInRobolectricWithoutHookReturnsNullWithoutNetwork() {
        BilibiliAccompaniment.httpGetForTest = null
        assertNull(BilibiliAccompaniment.find(Song("kugou", "a", "歌", "手")))
    }

    @Test
    fun looseFallbackNeverMatchesLongerTitleSharingSuffix() {
        val ne = NeteaseSource()
        val cand = Song("netease", "2011", "世界上不存在的歌 伴奏", "周锋锐", album = "岁月如歌", durationMs = 236_500L)
        val target = Song("fivesing", "deadbeef", "不存在的歌", "测试歌手", durationMs = 0L)
        assertNull(ne.looseAccompanimentScore(cand, target, "不存在的歌"))

        // B站同理：歌名核心为「后来」时拒绝「后来的我们伴奏」与「世界上后来伴奏」
        val o1 = biliItem("BV_X1", "后来的我们 伴奏", "5:30")
        val o2 = biliItem("BV_X2", "刘若英 后来 原版伴奏", "5:47")
        assertNull(BilibiliAccompaniment.scoreCandidate(com.google.gson.JsonParser.parseString(o1.toString()).asJsonObject, "后来", "刘若英", 347_000L))
        assertNotNull(BilibiliAccompaniment.scoreCandidate(com.google.gson.JsonParser.parseString(o2.toString()).asJsonObject, "后来", "刘若英", 347_000L))
    }

    @Test
    fun bilibiliLiveSongAccompanimentAllowedAndNonBackingTracksRejectedAndSingerKeywordFirst() {
        fun score(title: String, dur: String, singer: String = "周深", targetDurMs: Long = 235_000L): Int? {
            val o = biliItem("BV_T", title, dur)
            return BilibiliAccompaniment.scoreCandidate(
                com.google.gson.JsonParser.parseString(o.toString()).asJsonObject,
                "沉默的羔羊", singer, targetDurMs
            )?.score
        }
        // Live 综艺歌曲的伴奏标题带 (Live) 不再被误杀
        assertNotNull(score("沉默的羔羊(Live) 周深《音乐缘计划 第1期》和声伴奏 MMO", "3:56"))
        // 鼓轨/纯人声提取/去伴奏/变速不是伴奏
        assertNull(score("【IAG】沉默的羔羊 鼓点Drums 伴奏", "3:56"))
        assertNull(score("沉默的羔羊 纯人声 去伴奏", "3:56"))
        assertNull(score("【0.88x变速】沉默的羔羊 伴奏", "4:20"))

        // 「歌名 - 歌手」格式：不能因为贪婪删前缀而丢掉歌名
        val oGem = biliItem("BV_GEM", "句号-G.E.M.邓紫棋 纯伴奏", "3:56")
        assertNotNull(BilibiliAccompaniment.scoreCandidate(com.google.gson.JsonParser.parseString(oGem.toString()).asJsonObject, "句号", "G.E.M.邓紫棋", 235_000L))
    }

    @Test
    fun bilibiliFindUsesSingerKeywordFirstAndFindsWanwulingExactDuration() {
        val searchKws = mutableListOf<String>()
        val urlOfKrc = "https://upos-sz-mirror.bilivideo.com/wanwuling.m4s"
        BilibiliAccompaniment.httpGetForTest = { url, _ ->
            when {
                url.contains("search/all/v2") -> {
                    val kw = java.net.URLDecoder.decode(url.substringAfter("keyword=").substringBefore("&"), "UTF-8")
                    searchKws.add(kw)
                    val items = if (kw == "周深 万物灵 伴奏") {
                        JSONArray()
                            .put(biliItem("BV_WWL_EXACT", "【Folia】周深 - 万物灵 (伴奏)", "3:20", 321))
                            .put(biliItem("BV_WWL_COMBO", "【高质伴奏】万物灵（Live）和声/纯伴奏 周深《音乐缘计划》", "6:40", 2161))
                    } else {
                        JSONArray()
                    }
                    JSONObject().put("code", 0).put("data", JSONObject().put("result", JSONArray()
                        .put(JSONObject().put("result_type", "video").put("data", items)))).toString()
                }
                url.contains("view?bvid=BV_WWL_EXACT") -> JSONObject().put("code", 0).put("data", JSONObject().put("cid", 12345)).toString()
                url.contains("playurl") && url.contains("bvid=BV_WWL_EXACT") -> JSONObject().put("code", 0).put("data", JSONObject()
                    .put("dash", JSONObject().put("audio", JSONArray()
                        .put(JSONObject().put("bandwidth", 128000).put("baseUrl", urlOfKrc))))).toString()
                else -> JSONObject().put("code", -404).toString()
            }
        }
        val song = Song("kugou", "wwl", "万物灵", "周深", durationMs = 199_000L)
        val tr = BilibiliAccompaniment.find(song, budgetMs = 5_000L)
        assertNotNull(tr)
        assertEquals(urlOfKrc, tr!!.url)
        assertEquals("周深 万物灵 伴奏", searchKws.first())
    }

    @Test
    fun trackResolverActuallyInvokesBilibiliWhenKugouReturnsNull() {
        val kg = StubSource("kugou")
        val ne = StubSource("netease")
        val five = StubSource("fivesing")
        SourceManager.register(kg); SourceManager.register(ne); SourceManager.register(five)
        var biliCalls = 0
        TrackResolver.biliAccompLoaderForTest = { s, _ ->
            biliCalls++
            assertEquals("万物灵", s.name)
            Track("https://upos-sz-mirror.bilivideo.com/wwl.m4s", TrackKind.PLATFORM_ACCOMP, sourceId = "bilibili")
        }
        val out = TrackResolver.resolve(context, Song("kugou", "wwl-t", "万物灵", "周深"), wantAccompaniment = true)
        assertTrue("B站 loader 必须被真实调用，而不是根本没调用", biliCalls >= 1)
        assertNotNull(out)
        assertEquals("bilibili", out!!.track.sourceId)
        assertEquals("B站兜底伴奏", out.note)
    }
}
