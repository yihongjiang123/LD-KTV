package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.ld.ktv.data.Song
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.player.AccompanimentBlocklist
import com.ld.ktv.player.BilibiliAccompaniment
import com.ld.ktv.source.AccompanimentAdFilter
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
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
class AdAndMvEnding2214Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        com.ld.ktv.util.Prefs.init(context)
        AccompanimentBlocklist.clearAll(context)
    }

    @After
    fun tearDown() {
        BilibiliAccompaniment.httpGetForTest = null
        AccompanimentBlocklist.clearAll(context)
        PlaybackHub.reset()
    }

    @Test
    fun adFilterRejectsPromoSellersUdiskWechatAndMaterialButKeepsNormalAccompaniment() {
        assertTrue(AccompanimentAdFilter.isAdBiliCandidate("后来 伴奏", "伴奏看简介", "", ""))
        assertTrue(AccompanimentAdFilter.isAdBiliCandidate("后来 伴奏", "普通UP主", "伴奏付费提供需要请私信联系", "伴奏"))
        assertTrue(AccompanimentAdFilter.isAdBiliCandidate("周深-大鱼（伴奏）", "车载音乐U盘定制", "", "伴奏"))
        assertTrue(AccompanimentAdFilter.isAdBiliCandidate("演员 伴奏", "某UP", "无损伴奏加微信: ldktv888 获取", ""))
        assertTrue(AccompanimentAdFilter.isAdBiliCandidate("需要伴奏加 Q群 88332211", "某UP", "", ""))
        assertTrue(AccompanimentAdFilter.isAdBiliCandidate("《大鱼》MV版伴奏｜舞台演出视频屏幕背景素材", "摩登视频素材", "", ""))
        assertTrue(AccompanimentAdFilter.isAdText("wo99 com 奢香夫人 伴奏"))
        assertTrue(AccompanimentAdFilter.isAdPartName("广告推广-勿播"))
        assertTrue(AccompanimentAdFilter.isAdUrl("https://cdn.example.com/ad/123.mp3"))
        assertTrue(AccompanimentAdFilter.isAdUrl("https://cdn.kugou.com/yp/preview/abc.mp3"))

        // 正常伴奏不误伤
        assertFalse(AccompanimentAdFilter.isAdBiliCandidate("孙燕姿-我怀念的（伴奏）", "伴奏丫头", "-", "歌词,伴奏,孙燕姿"))
        assertFalse(AccompanimentAdFilter.isAdBiliCandidate("刘若英《后来》高品质立体声原版伴奏", "霞起雲飛音樂", "视频来源网络，音频自制", "伴奏,纯伴奏"))
        assertFalse(AccompanimentAdFilter.isAdBiliCandidate("后来 推广曲伴奏", "普通UP主", "感谢收听", "伴奏"))
        assertFalse(AccompanimentAdFilter.isAdAuthor("凤凰传奇"))
    }

    @Test
    fun biliScoreCandidateRejectsAdMetadataAndResolverCanExcludeSpecificBvid() {
        val ad1 = biliSearchItem("BV_AD1", "后来 高品质伴奏", "5:47", author = "伴奏看简介", desc = "")
        val ad2 = biliSearchItem("BV_AD2", "后来 高品质伴奏", "5:47", author = "UP主甲", desc = "伴奏定制加微信: kefu123456")
        val clean1 = biliSearchItem("BV_GOOD1", "刘若英 后来 原版伴奏", "5:47", author = "音乐库", desc = "-")
        val clean2 = biliSearchItem("BV_GOOD2", "刘若英 后来 伴奏", "5:46", author = "音乐库", desc = "-")

        assertNull(scoreBili(ad1, "后来", "刘若英", 347_000L))
        assertNull(scoreBili(ad2, "后来", "刘若英", 347_000L))
        assertNotNull(scoreBili(clean1, "后来", "刘若英", 347_000L))

        // 模拟 B 站搜索/详情/取流，验证 excludeBvids 真正换下一条视频而不是换签名 URL
        val searchJson = JSONObject().put("code", 0).put("data", JSONObject().put("result", JSONArray().put(
            JSONObject().put("result_type", "video").put("data", JSONArray().put(clean1).put(clean2))
        ))).toString()
        val seenPlayUrls = ArrayList<String>()
        BilibiliAccompaniment.httpGetForTest = { url, _ ->
            when {
                url.contains("search/all/v2") -> searchJson
                url.contains("view?bvid=") -> {
                    val bv = url.substringAfter("view?bvid=").substringBefore("&")
                    val cid = if (bv == "BV_GOOD1") 1001 else 1002
                    JSONObject().put("code", 0).put("data", JSONObject()
                        .put("cid", cid).put("title", "后来 伴奏").put("desc", "-")
                        .put("owner", JSONObject().put("name", "音乐库"))
                        .put("pages", JSONArray().put(JSONObject().put("cid", cid).put("part", "纯伴奏").put("duration", 347))))
                        .toString()
                }
                url.contains("playurl") -> {
                    val bv = url.substringAfter("bvid=").substringBefore("&")
                    seenPlayUrls.add(bv)
                    JSONObject().put("code", 0).put("data", JSONObject().put("dash", JSONObject()
                        .put("audio", JSONArray().put(JSONObject().put("bandwidth", 128000)
                            .put("baseUrl", "https://cdn-$bv.bilivideo.com/audio.m4s"))))).toString()
                }
                else -> error("unexpected $url")
            }
        }
        val song = Song("kugou", "later_2214", "后来", "刘若英", durationMs = 347_000L)
        val first = BilibiliAccompaniment.find(song)
        assertNotNull(first)
        val firstBv = first!!.lyricHint!!.extra["bvid"]
        assertTrue(firstBv in setOf("BV_GOOD1", "BV_GOOD2"))

        val blocked = AccompanimentBlocklist.trackKeyOf(first)
        assertEquals("bilibili:$firstBv", blocked)
        AccompanimentBlocklist.block(context, first)
        assertTrue(blocked in AccompanimentBlocklist.blockedKeys(context))

        // 带持久黑名单的排除键再查，必须拿到另一个 BV 号
        val excludeSet = AccompanimentBlocklist.bareIdsFor("bilibili", AccompanimentBlocklist.blockedKeys(context))
        val second = BilibiliAccompaniment.find(song, null, 3_000L, excludeSet)
        assertNotNull(second)
        assertNotEquals(firstBv, second!!.lyricHint!!.extra["bvid"])
        assertEquals("https://cdn-${second.lyricHint!!.extra["bvid"]}.bilivideo.com/audio.m4s", second.url)
    }

    private fun scoreBili(item: JSONObject, base: String, singer: String, durMs: Long) =
        BilibiliAccompaniment.scoreCandidate(
            JsonParser.parseString(item.toString()).asJsonObject, base, singer, durMs, ""
        )

    private fun biliSearchItem(bvid: String, title: String, dur: String, author: String, desc: String): JSONObject =
        JSONObject().put("bvid", bvid).put("title", title).put("duration", dur)
            .put("author", author).put("description", desc).put("tag", "伴奏").put("is_pay", 0).put("play", 50000)

    @Test
    fun blocklistDistinguishesHashesAndLocalFilesAndSurvivesReload() {
        val t1 = Track("https://fspc.kugou.com/123/v3/abc/yp/full/a.mp3", TrackKind.PLATFORM_ACCOMP,
            lyricHint = Song("kugou", "hash1", "x", "y", extra = mapOf("hash" to "HASH1")) , sourceId = "kugou")
        val t2 = t1.copy(url = "https://fspc.kugou.com/456/v3/abc/yp/full/b.mp3")
        assertEquals(AccompanimentBlocklist.trackKeyOf(t1), AccompanimentBlocklist.trackKeyOf(t2))

        val f = java.io.File(context.cacheDir, "accomp_local_test.mp3")
        val local = t1.copy(localFile = f, url = f.absolutePath)
        assertTrue(AccompanimentBlocklist.trackKeyOf(local).startsWith("file:"))

        AccompanimentBlocklist.block(context, t1)
        // 重新读取 SharedPreferences（非内存缓存）仍然命中
        assertTrue(AccompanimentBlocklist.trackKeyOf(t2) in AccompanimentBlocklist.blockedKeys(context))
        assertEquals(setOf("HASH1"), AccompanimentBlocklist.bareIdsFor("kugou", AccompanimentBlocklist.blockedKeys(context)))
    }

    @Test
    fun playbackHubChangeAccompanimentCallsHostAndWebMixerExposesButton() {
        var called = 0
        val host = object : PlaybackHub.Host {
            override fun hostPlay(song: Song, accompaniment: Boolean) {}
            override fun hostPause() {}
            override fun hostResume() {}
            override fun hostAccompaniment(enabled: Boolean) {}
            override fun hostVolume(value: Int) {}
            override fun hostKey(value: Int) {}
            override fun hostRetry() {}
            override fun hostRestart() {}
            override fun hostExit() {}
            override fun hostChangeAccompaniment() { called++ }
        }
        PlaybackHub.host = host
        PlaybackHub.changeAccompaniment()
        assertEquals(1, called)
        PlaybackHub.host = null

        val html = context.assets.open("web/index.html").bufferedReader().use { it.readText() }
        assertTrue(html.contains("id=\"btnChangeAcc\""))
        assertTrue(html.contains("action: 'change_accompaniment'"))
        assertTrue(html.contains("<button id=\"btnNext\">切歌</button>"))
        assertFalse(html.contains("inset:0"))
    }

    @Test
    fun kugouCandidateScoreRejectsAdAndFilenameWatermarkItems() {
        val kg = com.ld.ktv.source.KugouSource()
        val scoreFn = kg::class.java.declaredMethods.first {
            it.name.startsWith("kugouAccompCandidateScore") && it.parameterTypes.size == 5
        }.apply { isAccessible = true }

        // 直接用公开字段构造内部 data class 实例（Kotlin 构造器字段：hash,title,singer,album,durationSec,payType,songOriginal,mvhash）
        val ctor = Class.forName("com.ld.ktv.source.KugouSource\$KgSearchItem").constructors.first().apply { isAccessible = true }
        fun make(title: String, singer: String, album: String = "") =
            ctor.newInstance("0123456789abcdef0123456789abcdef", title, singer, album, 258L, 0, title, "")

        val normal = scoreFn.invoke(kg, make("奢香夫人 (原版伴奏)", "凤凰传奇"), "奢香夫人", "凤凰传奇", 255_000L, "奢香夫人")
        assertNotNull(normal)
        val adOne = scoreFn.invoke(kg, make("奢香夫人 (伴奏U盘定制加微信)", "凤凰传奇"), "奢香夫人", "凤凰传奇", 255_000L, "奢香夫人")
        assertNull(adOne)
        val adAuthor = scoreFn.invoke(kg, make("奢香夫人 (伴奏)", "车载音乐U盘"), "奢香夫人", "凤凰传奇", 255_000L, "奢香夫人")
        assertNull(adAuthor)
    }
}
