package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.ld.ktv.data.Song
import com.ld.ktv.player.LyricsFlow
import com.ld.ktv.player.MVResolver
import com.ld.ktv.source.FivesingSource
import com.ld.ktv.source.LrcParser
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.SongMatch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LowMemContractTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun before() {
        MVResolver.clearMvCache()
        MVResolver.searchLoaderForTest = null
        MVResolver.playUrlLoaderForTest = null
        MVResolver.probeLoaderForTest = null
        MVResolver.searchHttpGetForTest = null
        MVResolver.playUrlHttpGetForTest = null
        MVResolver.mvLogSinkForTest = null
    }

    @After
    fun after() {
        before()
    }

    // ---------------- LRC 清洗 ----------------

    @Test
    fun lrcStrictFilterMatrix() {
        val raw = listOf(
            "[00:00.00]作词：张三",
            "[00:01.00]女：带冒号整句不能靠剥标签保留",
            "[00:02.00]歌词含:半角冒号",
            "[00:03.00]月光[洒落]海面",
            "[00:04.00]【版权声明】演出开始",
            "[00:05.00]前面有【右括号",
            "[00:06.00]前括号】收尾",
            "[00:07.00]单[边括号",
            "[00:08.00]单边]括号",
            "[00:09.00]本作品未经许可不得翻唱或使用，违者必究这是一句很长的声明",
            "[00:10.00]<00:10.00>晚<00:10.50>风<00:11.00>吹",
            "[00:11.00]月光洒满海面",
            "[00:12.00]第一、第二段反复",
            "[00:12.50]",
            "[00:13.00]女：正文里:仍有冒号"
        ).joinToString("\n")
        val lyric = LrcParser.parse(raw)
        // 新规则：女:/男: 前缀不再屏蔽（剥离前缀取正文，记录角色），正文内仍有冒号的行继续屏蔽
        assertEquals(listOf("带冒号整句不能靠剥标签保留", "晚风吹", "月光洒满海面", "第一、第二段反复"), lyric.lines.map { it.text })
        assertEquals(listOf(1_000L, 10_000L, 11_000L, 12_000L), lyric.lines.map { it.timeMs })
    }

    @Test
    fun lrcMultiTimestampAndOffsetStillWorkAfterStrictFilter() {
        val l = LrcParser.parse("[offset:+250]\n[00:01.00][00:05.5]副歌\n[00:06.00]有:冒号丢弃")
        assertEquals(2, l.lines.size)
        assertEquals(1_250L, l.lines[0].timeMs)
        assertEquals(5_750L, l.lines[1].timeMs)
    }

    // ---------------- 双位置原地切换状态机 ----------------

    @Test
    fun lyricsSwitchInPlaceWithoutMovingTextAcrossSlots() {
        val lines = (0..5).map { LyricLine(it * 10_000L, "L$it") }
        val f0 = LyricsFlow.frame(lines, 0L)
        assertEquals(LyricsFlow.Slot.LEFT_TOP, f0.left!!.slot)
        assertEquals("L0", f0.left!!.text)
        assertTrue(f0.left!!.singing)
        assertEquals("L1", f0.right!!.text)
        assertFalse(f0.right!!.singing)
        assertTrue(f0.preloadWindow.size <= 3)

        // L1 原本就在右下，时间到 10s 后在右下原地切渐变；左上换全新的 L2
        val f1 = LyricsFlow.frame(lines, 10_000L)
        assertEquals("L1", f1.right!!.text)
        assertEquals(LyricsFlow.Slot.RIGHT_BOTTOM, f1.right!!.slot)
        assertTrue(f1.right!!.singing)
        assertEquals("L2", f1.left!!.text)
        assertEquals(LyricsFlow.Slot.LEFT_TOP, f1.left!!.slot)
        assertFalse(f1.left!!.singing)

        // L2 原本是左上的预备句，20s 时在左上原地切渐变；右下换 L3
        val f2 = LyricsFlow.frame(lines, 20_000L)
        assertEquals("L2", f2.left!!.text)
        assertTrue(f2.left!!.singing)
        assertEquals("L3", f2.right!!.text)
        assertFalse(f2.right!!.singing)

        val f3 = LyricsFlow.frame(lines, 30_000L)
        assertEquals("L3", f3.right!!.text)
        assertEquals(LyricsFlow.Slot.RIGHT_BOTTOM, f3.right!!.slot)
        assertTrue(f3.right!!.singing)
        assertEquals("L4", f3.left!!.text)

        for (ms in listOf(0L, 9_999L, 10_000L, 15_000L, 20_000L, 25_000L, 30_000L, 40_000L, 90_000L)) {
            val f = LyricsFlow.frame(lines, ms)
            assertTrue(f.preloadWindow.size in 1..3 || lines.isEmpty())
        }
        val empty = LyricsFlow.frame(emptyList(), 1000L)
        assertTrue(empty.preloadWindow.isEmpty())
    }

    @Test
    fun bubbleBranchSupportsFiveSingAndNetease() {
        assertTrue(LyricsFlow.bubbleBranchEnabled("fivesing", "netease"))
        assertTrue(LyricsFlow.bubbleBranchEnabled("fivesing", "fivesing"))
        assertTrue(LyricsFlow.bubbleBranchEnabled("netease", "netease"))
        assertFalse(LyricsFlow.bubbleBranchEnabled("", ""))
    }

    // ---------------- 5sing 打分、候选池、翻页与重试 ----------------

    private data class FSpec(val id: String, val title: String, val type: String = "bz", val origin: String = "")

    private fun pageJson(list: List<FSpec>): String {
        val arr = org.json.JSONArray()
        list.forEach { s ->
            arr.put(org.json.JSONObject().apply {
                put("songId", s.id)
                put("typeEname", s.type)
                put("songName", "<em class=\"keyword\">${s.title}</em>")
                put("originSinger", s.origin)
                put("singer", "上传者不应参与打分")
            })
        }
        return org.json.JSONObject().put("list", arr).toString()
    }

    private fun urlJson(id: String): String = org.json.JSONObject().put("code", 1000).put(
        "data", org.json.JSONObject().apply {
            put("hqurl", "https://cdn.example.com/$id-hq.mp3")
            put("lqurl", "https://cdn.example.com/$id-lq.mp3")
        }
    ).toString()

    @Test
    fun fiveSingExactScoreAndTitleOnlyBoundary() {
        assertEquals(100, SongMatch.fivesingAccompanimentScore("金志文 - 野草(原版伴奏)", "野草", "金志文"))
        assertEquals(70, SongMatch.fivesingAccompanimentScore("野草（伴奏）", "野草", "金志文"))
        assertEquals(50, SongMatch.fivesingAccompanimentScore("野草", "野草", "金志文"))
        assertEquals(10, SongMatch.fivesingAccompanimentScore("野草 原唱", "野草", "金志文"))
        assertEquals(30, SongMatch.fivesingAccompanimentScore("野草 翻唱 伴奏", "野草", "金志文"))
        assertEquals(10, SongMatch.fivesingAccompanimentScore("野草 完整版带人声", "野草", "金志文"))
        assertEquals(100, SongMatch.fivesingAccompanimentScore("金志文 野草 instrumental", "野草", "金志文"))
        assertTrue(SongMatch.fivesingAccompanimentScore("别的歌 金志文 伴奏", "野草", "金志文") < 30)
        assertTrue(SongMatch.fivesingTiePenalty("周杰伦晴天女版高音质伴奏", "晴天") >
            SongMatch.fivesingTiePenalty("周杰伦 - 晴天（原版伴奏）", "晴天"))
    }

    @Test
    fun fiveSingStreamStopsPagingAndPicksHighestFromCurrentPageIgnoringOrigin() {
        val pages = mutableListOf<Int>()
        val keywords = mutableListOf<String>()
        val src = FivesingSource(
            pageLoader = { kw, p ->
                pages.add(p); keywords.add(kw)
                when (p) {
                    1 -> pageJson(listOf(
                        FSpec("a", "野草（伴奏）", origin = "王少杰"),
                        FSpec("b", "金志文 野草 原版伴奏", origin = "完全错误原唱"),
                        FSpec("c", "别的歌 伴奏", origin = "金志文")
                    ))
                    else -> pageJson(listOf(FSpec("later", "金志文 野草 伴奏")))
                }
            },
            urlLoader = { id, _ -> urlJson(id) }
        )
        val t0 = System.nanoTime()
        val track = src.accompaniment(Song("netease", "1", "野草", "金志文"))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertNotNull(track)
        assertTrue(track!!.url.contains("b-hq.mp3"))
        assertEquals(listOf(1), pages)
        assertEquals("野草 金志文", keywords.first())
        assertEquals("fivesing", track.sourceId)
        println("FIVESING_MOCK_METRICS firstPageStop=true costMs=$ms keyword=${keywords.first()}")
    }

    @Test
    fun fiveSingTitleOnlyGrassEntryIsKept() {
        val src = FivesingSource(
            pageLoader = { _, _ -> pageJson(listOf(FSpec("grass", "野草", origin = ""), FSpec("x", "存在 伴奏"))) },
            urlLoader = { id, _ -> urlJson(id) }
        )
        val t = src.accompaniment(Song("fivesing", "target", "野草", "金志文"))
        assertNotNull(t)
        assertEquals("grass", t!!.lyricHint!!.id)
    }

    @Test
    fun fiveSingRetriesOnceWithinPageTimeoutBudgetAndStops() {
        val calls = mutableListOf<Int>()
        val src = FivesingSource(
            pageLoader = { _, p -> calls.add(p); throw SocketTimeoutException("mock timeout") },
            urlLoader = { id, _ -> urlJson(id) }
        )
        val t0 = System.nanoTime()
        val out = src.accompaniment(Song("netease", "1", "不存在", "某人"))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertNull(out)
        assertEquals(listOf(1, 1), calls)
        assertTrue(ms < 1_000L)
        println("FIVESING_TIMEOUT_MOCK attempts=${calls.size} costMs=$ms maxPages=${FivesingSource.MAX_PAGES}")
    }

    @Test
    fun fiveSingUrlRetryAndHqToLqFallback() {
        var urlCalls = 0
        val src = FivesingSource(
            pageLoader = { _, _ -> pageJson(listOf(FSpec("u1", "野草 伴奏"))) },
            urlLoader = { id, _ ->
                urlCalls++
                if (urlCalls == 1) "{\"code\":500}" else urlJson(id)
            }
        )
        assertNotNull(src.accompaniment(Song("fivesing", "0", "野草", "金志文")))
        assertEquals(2, urlCalls)

        val lqOnly = src.parsePlayUrlBody(
            "{\"code\":1000,\"data\":{\"hqurl\":\"\",\"lqurl\":\"http://cdn/lq.mp3\"}}"
        )
        assertEquals("lq", lqOnly?.second)
    }

    @Test
    fun fiveSingBoundedCacheServesRepeatedSongsWithoutMoreUpstreamSearches() {
        var pageCalls = 0
        val fakePages = mutableMapOf<String, String>()
        val queries = listOf(
            Song("netease", "q1", "光的方向", "张碧晨"),
            Song("netease", "q2", "唯一", "邓紫棋"),
            Song("netease", "q3", "野草", "金志文"),
            Song("netease", "q4", "晴天", "周杰伦")
        )
        queries.forEachIndexed { idx, q ->
            fakePages["kw${idx}"] = pageJson(listOf(FSpec("c$idx", "${q.singer} ${q.name} 原版伴奏")))
        }
        val src = FivesingSource(
            pageLoader = { kw, _ ->
                pageCalls++
                val idx = listOf("张碧晨", "邓紫棋", "金志文", "周杰伦").indexOfFirst { kw.contains(it) }
                fakePages["kw${idx.coerceAtLeast(0)}"]!!
            },
            urlLoader = { id, _ -> urlJson(id) }
        )
        val warm = queries.map { assertNotNull(src.accompaniment(it)) }
        assertEquals(4, pageCalls)
        val before = pageCalls
        val t0 = System.nanoTime()
        var hits = 0
        repeat(16) { i ->
            val q = queries[i % 4]
            val t = src.accompaniment(q)
            if (t != null) hits++
        }
        val avgCachedUs = (System.nanoTime() - t0) / 16_000.0
        assertEquals(16, hits)
        assertEquals("缓存命中期间上游搜索增量必须为 0", 0, pageCalls - before)
        assertTrue(src.accompCacheSizeForTest() <= 4)
        // 第 5 首挤入后容量仍为 4，LRU 淘汰最久未用项
        src.accompaniment(Song("netease", "q5", "江南", "林俊杰"))
        assertTrue(src.accompCacheSizeForTest() <= 4)
        println("FIVESING_CACHE_METRICS warmHttpCalls=4 cached16CallsHttpDelta=0 avgCachedUs=$avgCachedUs maxCacheEntries=${src.accompCacheSizeForTest()}")
    }

    @Test
    fun fiveSingRateLimitBodyStopsPagesEntersCooldownAndRecoversAfter60s() {
        val pages = ArrayList<Int>()
        var fakeNow = 1_000_000L
        val rateLimitBody = "{\"type\":0,\"list\":null,\"pageInfo\":{\"cur\":0,\"totalCount\":0,\"totalPages\":1}}"
        val src = FivesingSource(
            pageLoader = { _, p -> pages.add(p); rateLimitBody },
            urlLoader = { id, _ -> urlJson(id) }
        )
        src.nowMsProviderForTest = { fakeNow }
        val t0 = System.nanoTime()
        assertNull(src.accompaniment(Song("fivesing", "r1", "野草", "金志文")))
        val wallMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals(listOf(1), pages) // 限流体不是数组：绝不继续翻 2、3 页
        assertNull(src.accompaniment(Song("fivesing", "r2", "晴天", "周杰伦")))
        assertEquals(listOf(1), pages) // 60s 冷却期内直接快速回落，0 新上游请求

        fakeNow += 60_001L
        assertNull(src.accompaniment(Song("fivesing", "r3", "晴天", "周杰伦")))
        assertEquals(listOf(1, 1), pages) // 冷却结束后允许恢复请求（假页仍限流也只打 1 次）
        assertTrue(wallMs < 500)
        println("RATE_LIMIT_COOLDOWN_METRICS callsBeforeAdvance=${pages.size - 1} cooldownBlocksExtraCalls=true wallMs=$wallMs")
    }

    @Test
    fun fiveSingLocalSlidingBudgetNeverExceedsNineRequestsPerMinute() {
        var fakeNow = 2_000_000L
        var httpCalls = 0
        val missPage = pageJson(listOf(FSpec("x", "完全不相关歌曲 伴奏")))
        val src = FivesingSource(pageLoader = { _, _ -> httpCalls++; missPage }, urlLoader = { id, _ -> urlJson(id) })
        src.nowMsProviderForTest = { fakeNow }
        // 每条无匹配曲目会尝试最多 3 页，但所有请求共用 60s 滑动预算，上限严格 9 次
        repeat(10) { i -> src.accompaniment(Song("fivesing", "b$i", "不存在歌$i", "歌手")) }
        assertEquals(9, httpCalls)
        val beforeAdvance = httpCalls
        fakeNow += 60_001L
        src.accompaniment(Song("fivesing", "b-next", "新窗口", "歌手"))
        assertEquals(13, httpCalls) // 窗口过期释放旧额度，新一次最多 4 页（两组关键词合计上限 4 页）
        println("LOCAL_RATE_BUDGET_METRICS beforeWindowAdvance=$beforeAdvance afterAdvance=$httpCalls maxPerMin=9")
    }

    // ---------------- B 站搜索、排序、兜底、流选型与故障分类 ----------------

    private fun biliObj(bvid: String, cid: String, title: String, author: String, tag: String = "", desc: String = ""): JsonObject =
        JsonObject().apply {
            addProperty("bvid", bvid)
            addProperty("cid", cid)
            addProperty("title", title)
            addProperty("author", author)
            addProperty("tag", tag)
            addProperty("description", desc)
            addProperty("duration", "4:10")
        }

    private fun dashPlayJson(hlsUrl: String? = null, badPrimaryGoodBackup: Boolean = false, token: String = "old"): String {
        val deadline = (System.currentTimeMillis() / 1000 + 3600).toString()
        val d = JsonObject()
        val outerData = JsonObject().apply { addProperty("duration", 250) }
        if (hlsUrl != null) {
            val du = JsonObject().apply { addProperty("url", hlsUrl) }
            outerData.add("durl", JsonArray().apply { add(du) })
        }
        fun track(id: Int, codecId: Int, codec: String, w: Int, h: Int, hostTag: String) = JsonObject().apply {
            addProperty("id", id); addProperty("codecid", codecId); addProperty("codecs", codec)
            addProperty("width", w); addProperty("height", h); addProperty("bandwidth", 1_000_000)
            addProperty("baseUrl", "https://upos-sz-estgoss.bilivideo.com/$hostTag-$token.m4s?deadline=$deadline")
            if (badPrimaryGoodBackup) add("backupUrl", JsonArray().apply {
                add("https://upos-sz-estgoss.bilivideo.com/good-$token.m4s?deadline=$deadline")
            })
            add("SegmentBase", JsonObject().apply {
                addProperty("Initialization", "0-991"); addProperty("indexRange", "992-1635")
            })
        }
        d.addProperty("duration", 250)
        d.add("video", JsonArray().apply {
            add(track(13, 13, "av01.0.08M.08", 1920, 1080, "av1"))
            add(track(80, 12, "hev1.1.6.L150.90", 1920, 1080, "hevc"))
            add(track(80, 7, "avc1.640032", 1920, 1080, "bad-main"))
            add(track(64, 7, "avc1.64001f", 1280, 720, "avc720"))
        })
        outerData.add("dash", d)
        return JsonObject().apply {
            addProperty("code", 0)
            add("data", outerData)
        }.toString()
    }

    @Test
    fun biliPriorityOrderAliasAndFallbackPool() {
        val song = Song("netease", "1", "唯一", "G.E.M.")
        val official = biliObj("BVoff", "11", "邓紫棋《唯一》官方MV", "邓紫棋")
        val program = biliObj("BVprog", "12", "【时光音乐会】邓紫棋《唯一》", "咪咕音乐官方")
        val fan = biliObj("BVfan", "13", "邓紫棋《唯一》粉丝自制MV", "音乐私藏馆")
        val review = biliObj("BVrev", "14", "邓紫棋《唯一》官方MV 音高对比锐评解析", "邓紫棋")
        val wrongArtist = biliObj("BVwrong", "15", "王力宏 唯一 MV", "王力宏")

        val so = biliScoreOf(official, song)
        val sp = biliScoreOf(program, song)
        val sf = biliScoreOf(fan, song)
        val sr = biliScoreOf(review, song)
        println("BILI_SCORES official=$so program=$sp fan=$sf review=$sr wrong=$wrongArtist")
        assertTrue(so > sp)
        assertTrue(sp > sf)
        assertTrue(sr < sf)
        assertTrue(sr > -999)
        assertTrue(MVResolver.biliEligible(official, song))

        // 新定稿：明确同名异歌手绝不进入兜底池，无合格候选返回 null 由播放页切内置
        val searched = mutableListOf<String>()
        MVResolver.searchLoaderForTest = { kw -> searched.add(kw); JsonArray().apply { add(wrongArtist) } }
        MVResolver.playUrlLoaderForTest = { _, _, _ -> dashPlayJson(badPrimaryGoodBackup = true) }
        val probedUrls = mutableListOf<String>()
        MVResolver.probeLoaderForTest = { url, _ -> probedUrls.add(url); url.contains("good-") }
        val clip = MVResolver.findMv(song, context.cacheDir)
        assertNull("明确是王力宏的同名视频不得串给邓紫棋，实际 clip=$clip", clip)
        assertEquals("邓紫棋 唯一", searched.first())
        assertEquals(MVResolver.FailureType.NO_CANDIDATE, MVResolver.lastFailureType)
    }

    private fun biliScoreOf(o: JsonObject, s: Song) = MVResolver.biliScore(o, s)

    @Test
    fun biliStreamSelectionSkipsHevcAv1UsesBackupAndBuildsSingleTrackMpd() {
        val song = Song("fivesing", "1", "唯一", "邓紫棋")
        MVResolver.searchLoaderForTest = { JsonArray().apply { add(biliObj("BV1", "101", "邓紫棋 唯一 官方MV", "邓紫棋")) } }
        MVResolver.playUrlLoaderForTest = { _, _, dash -> if (dash) dashPlayJson(badPrimaryGoodBackup = true) else null }
        val probedHeaders = mutableListOf<Map<String, String>>()
        MVResolver.probeLoaderForTest = { url, h ->
            probedHeaders.add(h)
            url.contains("good-")
        }
        val clip = MVResolver.findMv(song, context.cacheDir)
        assertNotNull("MV_FAILURE=${MVResolver.lastFailureType}:${MVResolver.lastFailureDetail}", clip)
        assertEquals(MVResolver.StreamKind.DASH_H264, clip!!.streamKind)
        assertEquals(7, clip.codecId)
        assertEquals(1920, clip.width)
        assertEquals(1080, clip.height)
        assertTrue(clip.url.contains("good-old.m4s"))
        assertEquals(MVResolver.BILI_MEDIA_UA, clip.headers["User-Agent"])
        assertEquals("https://www.bilibili.com/video/BV1", clip.headers["Referer"])
        assertTrue(probedHeaders.first()["User-Agent"]!!.startsWith("BiliTV"))
        val mpd = File(clip.manifestUri!!.removePrefix("file://")).readText()
        assertEquals(1, mpd.split("<Representation ").size - 1)
        assertTrue(mpd.contains("avc1.640032"))
        assertFalse(mpd.contains("hev1"))
        assertFalse(mpd.contains("av01"))

        val t720 = JsonObject().apply { addProperty("id", 64); addProperty("width", 1280); addProperty("height", 720); addProperty("bandwidth", 2) }
        val t1080 = JsonObject().apply { addProperty("id", 80); addProperty("width", 1920); addProperty("height", 1080); addProperty("bandwidth", 1) }
        val tracks = listOf(t720, t1080)
        assertEquals(64, MVResolver.chooseAvcTrack(tracks) { w, _ -> w <= 1280 }!!.get("id").asInt)
        assertEquals(80, MVResolver.chooseAvcTrack(tracks) { _, _ -> false }!!.get("id").asInt)
    }

    @Test
    fun biliHlsPreferredWhenProvided() {
        val song = Song("fivesing", "1", "唯一", "邓紫棋")
        val hls = "https://example.bilivideo.com/live/index.m3u8?deadline=${System.currentTimeMillis() / 1000 + 600}"
        MVResolver.searchLoaderForTest = { JsonArray().apply { add(biliObj("BVH", "102", "邓紫棋 唯一 MV", "邓紫棋")) } }
        MVResolver.playUrlLoaderForTest = { _, _, _ -> dashPlayJson(hlsUrl = hls) }
        val clip = MVResolver.findMv(song, context.cacheDir)
        assertNotNull("MV_FAILURE=${MVResolver.lastFailureType}:${MVResolver.lastFailureDetail}", clip)
        assertEquals(MVResolver.StreamKind.HLS, clip!!.streamKind)
        assertEquals(hls, clip.url)
        assertEquals(MVResolver.BILI_MEDIA_UA, clip.headers["User-Agent"])
    }

    @Test
    fun biliUrlExpiryRetryOnceWithoutResearchAndFaultClassesDistinct() {
        val song = Song("fivesing", "1", "唯一", "邓紫棋")
        var searchCalls = 0
        var playCalls = 0
        val nowSec = System.currentTimeMillis() / 1000
        val future = nowSec + 3600
        MVResolver.searchLoaderForTest = {
            searchCalls++
            JsonArray().apply { add(biliObj("BV1", "101", "邓紫棋 唯一 官方MV", "邓紫棋")) }
        }
        MVResolver.playUrlLoaderForTest = { _, _, _ ->
            playCalls++
            dashPlayJson(token = "tok$playCalls").replace("deadline=", "x=1&deadline=")
        }
        MVResolver.probeLoaderForTest = { _, _ -> true }
        val clip = MVResolver.findMv(song, context.cacheDir)
        assertNotNull("MV_FAILURE=${MVResolver.lastFailureType}:${MVResolver.lastFailureDetail}", clip)
        clip!!
        assertTrue(clip.url.contains("tok1.m4s"))
        val refreshed = MVResolver.refreshClip(clip, context.cacheDir)
        assertNotNull(refreshed)
        assertTrue(refreshed!!.url.contains("tok2.m4s"))
        assertEquals(1, searchCalls)
        assertEquals(2, playCalls)
        // refresh 后再次请求同歌应命中缓存（identity 键未丢失），不再搜索或取流
        val again = MVResolver.findMv(song, context.cacheDir)
        assertNotNull(again)
        assertTrue(again!!.url.contains("tok2.m4s"))
        assertEquals(1, searchCalls)
        assertEquals(2, playCalls)

        assertFalse(MVResolver.isUrlFresh("https://a/b.m4s?deadline=${nowSec - 10}", nowSec))
        assertTrue(MVResolver.isUrlFresh("https://a/b.m4s?deadline=$future", nowSec))
        assertTrue(MVResolver.isUrlFresh("https://a/b.m4s", nowSec))
        assertEquals(3, setOf(MVResolver.MV_FAULT_NO_CANDIDATE, MVResolver.MV_FAULT_RESOLVE_FAILED, MVResolver.MV_FAULT_RENDER_OR_OOM).size)

        MVResolver.clearMvCache()
        MVResolver.searchLoaderForTest = { JsonArray() }
        assertNull(MVResolver.findMv(song, context.cacheDir))
        assertEquals(MVResolver.FailureType.NO_CANDIDATE, MVResolver.lastFailureType)

        MVResolver.clearMvCache()
        MVResolver.searchLoaderForTest = { JsonArray().apply { add(biliObj("BVX", "109", "邓紫棋 唯一 MV", "邓紫棋")) } }
        MVResolver.playUrlLoaderForTest = { _, _, _ -> "{\"code\":-400}" }
        assertNull(MVResolver.findMv(song, context.cacheDir))
        assertEquals(MVResolver.FailureType.RESOLVE_FAILED, MVResolver.lastFailureType)
    }

    @Test
    fun edgeLongDirtyLrcAndMultiWordEnglishSearchTerm() {
        assertEquals("Taylor Swift Love Story", MVResolver.buildSearchKeywordForTest(Song("netease", "1", "Love Story", "Taylor Swift")))
        assertEquals("邓紫棋 唯一", MVResolver.buildSearchKeywordForTest(Song("netease", "1", "唯一", "G.E.M.")))
        val raw = buildString {
            append("[offset:-5000]\n")
            for (i in 0 until 2_000) {
                when (i % 4) {
                    0 -> append("[$i:99.999]坏行:带冒号\n")
                    1 -> append("[00:01.00]重复时间句$i\n")
                    2 -> append("[00:02.00]【括号标签】行$i\n")
                    else -> append("[01:05.50]第${i}句正常歌词\n")
                }
            }
        }
        val t0 = System.nanoTime()
        val l = LrcParser.parse(raw)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(l.lines.size <= 800)
        assertTrue(l.lines.all { it.timeMs >= 0L && LrcParser.isSingable(it.text) })
        assertTrue(l.lines.zipWithNext().all { (a, b) -> a.timeMs <= b.timeMs })
        println("EDGE_LONG_LRC_METRICS inputLines=2001 kept=${l.lines.size} parseMs=$ms")
    }

    @Test
    fun cacheIdentityUsesNormalizedSingerAndNameOnly() {
        val a = Song("netease", "1", "唯一（Live）", "G.E.M.")
        val b = Song("fivesing", "2", "唯一", "邓紫棋")
        val c = Song("fivesing", "3", "唯一", "王力宏")
        assertEquals(SongMatch.cacheIdentity(a), SongMatch.cacheIdentity(b))
        assertNotEquals(SongMatch.cacheIdentity(a), SongMatch.cacheIdentity(c))
    }
}
