package com.ld.ktv

import com.google.gson.JsonParser
import com.ld.ktv.data.Song
import com.ld.ktv.player.BilibiliAccompaniment
import com.ld.ktv.player.KugouMv
import com.ld.ktv.player.MVResolver
import com.ld.ktv.player.MangoTvMv
import com.ld.ktv.source.KugouSource
import com.ld.ktv.source.LrcParser
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.SongMatch
import com.ld.ktv.source.VersionMatch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.URLDecoder
import java.util.Base64
import java.util.zip.Deflater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LyricAndProgramMv229Test {

    @Before
    fun setUp() {
        KugouMv.resetForTest()
        MangoTvMv.resetForTest()
        BilibiliAccompaniment.httpGetForTest = null
        MVResolver.neteaseHttpGetForTest = null
        MVResolver.clearMvCache()
    }

    @After
    fun tearDown() {
        KugouMv.resetForTest()
        MangoTvMv.resetForTest()
        BilibiliAccompaniment.httpGetForTest = null
        MVResolver.neteaseHttpGetForTest = null
        MVResolver.clearMvCache()
    }

    // ---------------- 1. 版本/节目与子版本识别 ----------------

    @Test
    fun programYearTagsKeepSinger2025SeparateFromSinger2024AndWoshiGeshou() {
        val tags = VersionMatch.programTags("闪闪惹人爱 (Live) 歌手2025 第9期")
        assertTrue(tags.contains("歌手2025"))
        assertFalse(tags.contains("歌手2024"))
        assertFalse(tags.contains("我是歌手"))
        assertTrue(VersionMatch.isMangoProgram("歌手2025 第9期"))
        assertFalse(VersionMatch.programTags("张惠妹 我是歌手第二季").contains("歌手2025"))
        assertTrue(VersionMatch.programTags("歌手2024 第3期").contains("歌手2024"))
        // 错年份节目在歌词亲和分里被重罚
        assertTrue(VersionMatch.lyricVersionScore("歌手2025 闪闪惹人爱 Live", "歌手2025 闪闪惹人爱 Live") >
            VersionMatch.lyricVersionScore("歌手2025 闪闪惹人爱 Live", "歌手2024 闪闪惹人爱 Live"))
        // 典藏与非典藏子版本分开
        assertEquals(0, VersionMatch.editionScore("闪闪惹人爱 (Live)", "闪闪惹人爱 (Live)") )
        assertTrue(VersionMatch.editionScore("闪闪惹人爱 (Live)", "闪闪惹人爱 (Live|典藏)") < 0)
        // 版本缓存键按节目/时长桶隔离
        assertNotEquals(
            VersionMatch.versionCacheKey("张杰", "月亮之上", "时光音乐会", 222_000L),
            VersionMatch.versionCacheKey("张杰", "月亮之上", "时光音乐会", 286_000L)
        )
    }

    @Test
    fun graceAliasesAndContextualGegeDisambiguation() {
        assertTrue(SongMatch.textMentionsSinger("纯享版：格瑞丝·金斯勒《闪闪惹人爱》", "Grace Kinstler"))
        assertTrue(SongMatch.textMentionsSinger("【纯享】闪闪惹人爱 - Grace\u00A0Kinstler", "Grace Kinstler"))
        assertTrue(SongMatch.textMentionsSinger("纯享版：格瑞丝·金斯勒《闪闪惹人爱》", "格格", "闪闪惹人爱 歌手2025"))
        assertEquals("Grace Kinstler", SongMatch.resolveEffectiveSinger("格格", "闪闪惹人爱 歌手2025 第9期"))
        // 另一位蒙古歌手「格格」在非歌手2025上下文绝不能被改名
        assertEquals("格格", SongMatch.resolveEffectiveSinger("格格", "火苗 很有味道"))
        assertNotEquals(SongMatch.canonicalSinger("格格"), SongMatch.canonicalSinger("格瑞丝·金斯勒"))
        assertEquals("Grace Kinstler", SongMatch.searchSingerTerm("格格", "歌手2025"))
        assertEquals("格格", SongMatch.searchSingerTerm("格格", "火苗"))
    }

    // ---------------- 2. 歌词清洗与完整性门槛 ----------------

    @Test
    fun fragmentLyricFailsCompletenessAndHeaderLinesDroppedWithoutBreakingRules() {
        val frag = (0 until 10).map { LyricLine(it * 1_300L, "片段第${it}句") }
        assertFalse(LrcParser.isCompleteForAudio(frag, 222_000L))
        val full = (0 until 30).map { LyricLine(19_000L + it * 6_000L, "正唱第${it}句", 19_000L + it * 6_000L + 5_000L) }
        assertTrue(LrcParser.isCompleteForAudio(full, 222_000L))

        val dirty = listOf(
            LyricLine(0L, "月亮之上 (2021时光音乐会第3期现场) - 张杰"),
            LyricLine(107L, "张杰 - 月亮之上"),
            LyricLine(300L, "月亮之上张杰"),
            LyricLine(3_190L, "词：何沐阳"),
            LyricLine(5_116L, "主题歌音乐专辑工作团队"),
            LyricLine(19_177L, "我在仰望月亮之上"),
            LyricLine(26_417L, "男: 这一句有《书名号》仍屏蔽"),
            LyricLine(30_000L, "正文含《歌名》继续屏蔽"),
            LyricLine(36_000L, "女: 女生这句正常保留")
        )
        // 手造行未经 parse，cleanForSong 不重复剥离角色前缀（角色前缀由 parse 阶段剥离）
        val cleaned = LrcParser.cleanForSong(dirty, "月亮之上", "张杰")
        assertEquals(listOf("我在仰望月亮之上", "女: 女生这句正常保留"), cleaned.map { it.text })

        // 经真实 parse 解析时：男:/女: 剥离前缀并保留正文与角色，含《》行仍整行屏蔽
        val parsedDirty = LrcParser.parse(
            "[00:00.00]月亮之上张杰\n[00:19.17]我在仰望月亮之上\n[00:26.41]男: 这一句有《书名号》仍屏蔽\n[00:36.00]女: 女生这句正常保留"
        ).lines
        val cleanedParsed = LrcParser.cleanForSong(parsedDirty, "月亮之上", "张杰")
        assertEquals(listOf("我在仰望月亮之上", "女生这句正常保留"), cleanedParsed.map { it.text })
        assertEquals('F', cleanedParsed.last().role)
    }

    // ---------------- 3. lyricFor 多关键词合并召回 + 典藏避让 + 片段曲目过滤 ----------------

    private fun krcB64(firstStartMs: Long, firstText: String, lineCount: Int = 20): String {
        val sb = StringBuilder()
        for (i in 0 until lineCount) {
            val st = firstStartMs + i * 4_000L
            val text = if (i == 0) firstText else "第${i + 1}句演唱内容"
            sb.append("[$st,3200]")
            text.forEachIndexed { idx, ch -> sb.append("<${idx * 180},160,0>$ch") }
            sb.append('\n')
        }
        val plain = sb.toString().toByteArray(Charsets.UTF_8)
        val def = Deflater(Deflater.DEFAULT_COMPRESSION)
        def.setInput(plain); def.finish()
        val buf = ByteArray(plain.size * 2 + 64)
        val n = def.deflate(buf); def.end()
        val key = byteArrayOf(64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206.toByte(), 210.toByte(), 110, 105)
        val out = ByteArray(4 + n)
        out[0] = 'k'.code.toByte(); out[1] = 'r'.code.toByte(); out[2] = 'c'.code.toByte(); out[3] = '1'.code.toByte()
        for (i in 0 until n) out[4 + i] = (buf[i].toInt() xor (key[i % 16].toInt() and 0xff)).toByte()
        return Base64.getEncoder().encodeToString(out)
    }

    private fun songListJson(vararg rows: Triple<String, String, Pair<String, Long>>): String {
        // rows: (hash, singer, (title, durSec))
        val arr = JSONArray()
        for ((h, s, pair) in rows) {
            arr.put(JSONObject().put("FileHash", h).put("SingerName", s).put("SongName", pair.first).put("Duration", pair.second).put("PayType", 0))
        }
        return JSONObject().put("data", JSONObject().put("lists", arr).put("info", JSONArray())).toString()
    }

    private fun lrcSearchAndDownload(id: String, krcB64: String): Pair<String, String>? = null

    @Test
    fun lyricForMergesKeywordsDoesNotStopAtSixIrrelevantItemsAndPicksExactDurationVersion() {
        val h222 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa01"
        val h286 = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbb02"
        val hFrag = "cccccccccccccccccccccccccccccc03"
        val b64_222 = krcB64(19_177L, "222版第一句")
        val b64_286 = krcB64(80_894L, "286版第一句")
        val hashUrls = mutableListOf<String>()

        val src = KugouSource { url, _ ->
            when {
                url.contains("song_search_v2") || url.contains("api/v3/search/song") -> {
                    val kw = URLDecoder.decode(url.substringAfter("keyword=").substringBefore("&"), "UTF-8")
                    if (kw == "张杰 月亮之上") {
                        songListJson(
                            Triple(h222, "张杰", "月亮之上 (2021时光音乐会第3期现场)" to 222L),
                            Triple(hFrag, "张杰", "月亮之上 (Live改编版片段)" to 13L),
                            Triple(h286, "张杰", "月亮之上 (2021湖南卫视时光音乐会第3期现场)" to 286L)
                        )
                    } else {
                        // 模拟主关键词灌进 12 条凤凰传奇结果 + 1 条 222 秒张杰，旧逻辑 itemMap>=6 直接 break 丢掉 286s
                        val list = JSONArray()
                        for (i in 0 until 11) list.put(JSONObject().put("FileHash", "f%028d".format(i)).put("SingerName", "凤凰传奇").put("SongName", "月亮之上").put("Duration", 235))
                        list.put(JSONObject().put("FileHash", h222).put("SingerName", "张杰").put("SongName", "月亮之上 (2021时光音乐会第3期现场)").put("Duration", 222))
                        JSONObject().put("data", JSONObject().put("lists", list).put("info", JSONArray())).toString()
                    }
                }
                url.contains("/search?") && url.contains("hash=") -> {
                    val h = url.substringAfter("hash=").substringBefore("&")
                    hashUrls.add(h)
                    val arr = when (h) {
                        h222 -> JSONObject().put("id", "L222").put("accesskey", "K222").put("singer", "张杰").put("duration", 222_200).let { JSONArray().put(it) }
                        h286 -> JSONObject().put("id", "L286").put("accesskey", "K286").put("singer", "张杰").put("duration", 286_464).let { JSONArray().put(it) }
                        else -> JSONArray()
                    }
                    JSONObject().put("candidates", arr).toString()
                }
                url.contains("/download?") -> {
                    val body = when {
                        url.contains("id=L286") -> b64_286
                        url.contains("id=L222") -> b64_222
                        else -> ""
                    }
                    if (body.isBlank() || !url.contains("fmt=krc")) JSONObject().toString()
                    else JSONObject().put("content", body).toString()
                }
                else -> "{}"
            }
        }
        val ly = src.lyricFor("月亮之上 (2021湖南卫视时光音乐会第3期现场)", "张杰", 286_464L)
        assertNotNull(ly)
        assertEquals(80_894L, ly!!.lines.first().timeMs)
        assertEquals("286版第一句", ly.lines.first().text)
        assertFalse("13秒片段曲目绝不能进入歌词 hash 拉取", hashUrls.contains(hFrag))
    }

    @Test
    fun lyricForGegeContextMatchesGraceAndAvoidsDiancangMasterForLive() {
        val hLive = "dddddddddddddddddddddddddddddd04"
        val hDian = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeee05"
        val b64Live = krcB64(9_349L, "不奇怪")
        val b64Dian = krcB64(10_220L, "典藏不奇怪")

        val src = KugouSource { url, _ ->
            when {
                url.contains("song_search_v2") || url.contains("api/v3/search/song") -> songListJson(
                    Triple(hLive, "Grace Kinstler", "闪闪惹人爱 (Live)" to 253L),
                    Triple(hDian, "Grace Kinstler", "闪闪惹人爱 (Live|典藏)" to 250L)
                )
                url.contains("/search?") && url.contains("hash=") -> {
                    val h = url.substringAfter("hash=").substringBefore("&")
                    val c = if (h == hLive) JSONObject().put("id", "LV").put("accesskey", "1").put("singer", "Grace Kinstler").put("duration", 252_891)
                    else JSONObject().put("id", "DIAN").put("accesskey", "2").put("singer", "Grace Kinstler").put("duration", 250_000)
                    JSONObject().put("candidates", JSONArray().put(c)).toString()
                }
                url.contains("/download?") -> {
                    if (!url.contains("fmt=krc")) return@KugouSource "{}"
                    val c = when {
                        url.contains("id=LV") -> b64Live
                        url.contains("id=DIAN") -> b64Dian
                        else -> ""
                    }
                    if (c.isBlank()) JSONObject().toString() else JSONObject().put("content", c).toString()
                }
                else -> "{}"
            }
        }
        // 歌手写「格格」+ 专辑歌手2025，且伴奏实际时长 245.8s（更接近 250s 典藏）：也必须按子版本选中 252s 正唱的 9349 时间轴
        val ly = src.lyricFor("闪闪惹人爱 (Live)", "格格", 245_806L, albumHint = "歌手2025 第9期")
        assertNotNull(ly)
        assertEquals(9_349L, ly!!.lines.first().timeMs)
        assertEquals("不奇怪", ly.lines.first().text)
    }

    // ---------------- 4. 伴奏同母版/时长/节目权重 ----------------

    private fun biliItem(bvid: String, title: String, dur: String, author: String = "up主", tag: String = ""): JSONObject =
        JSONObject().put("bvid", bvid).put("title", title).put("duration", dur).put("author", author).put("tag", tag).put("is_pay", 0).put("play", 1000)

    private fun mockBiliAccompHttp(items: JSONArray, chosenUrl: MutableList<String>): (String, Map<String, String>) -> String =
        { url, _ ->
            when {
                url.contains("search/all/v2") -> JSONObject().put("code", 0).put("data", JSONObject().put("result", JSONArray().put(
                    JSONObject().put("result_type", "video").put("data", items)
                ))).toString()
                url.contains("view?bvid=") -> {
                    val bv = url.substringAfter("view?bvid=").substringBefore("&")
                    JSONObject().put("code", 0).put("data", JSONObject().put("cid", "123").put("pages", JSONArray().put(JSONObject().put("cid", "123").put("part", "伴奏")))).toString()
                }
                url.contains("playurl") -> {
                    chosenUrl.add(url)
                    JSONObject().put("code", 0).put("data", JSONObject().put("dash", JSONObject()
                        .put("audio", JSONArray().put(JSONObject().put("bandwidth", 128_000).put("baseUrl", "https://cdn.example.com/${chosenUrl.size}.m4s"))))).toString()
                }
                else -> "{}"
            }
        }

    @Test
    fun biliAccompanimentPicksFullLengthSameMasterOverTrimmedPureKaraoke() {
        val items = JSONArray()
            .put(biliItem("BV_TRIM", "【无损纯伴奏】闪闪惹人爱 - Grace Kinstler 歌手2025", "4:6", "伴奏君", "歌手2025,GraceKinstler"))
            .put(biliItem("BV_HP", "【卡拉OK伴奏】闪闪惹人爱(伴奏) | Grace Kinstler格瑞丝·金斯勒 | 歌手2025", "4:13", "ChengZon", "歌手2025,和声伴奏"))
            .put(biliItem("BV_OTHER", "萧亚轩 闪闪惹人爱 原版伴奏", "3:19", "老伴奏", "萧亚轩,伴奏"))
        val tried = mutableListOf<String>()
        BilibiliAccompaniment.httpGetForTest = mockBiliAccompHttp(items, tried)
        val song = Song("kugou", "g", "闪闪惹人爱 (Live)", "Grace Kinstler", album = "歌手2025 第9期", durationMs = 252_891L)
        val tr = BilibiliAccompaniment.find(song, budgetMs = 5_000L)
        assertNotNull(tr)
        assertTrue("应选与原版同长 253s 的 BV_HP，而不是剪短到 246s 的 BV_TRIM", tr!!.lyricHint?.id == "BV_HP")
        assertEquals("BV_HP", tr.lyricHint?.id)
    }

    @Test
    fun biliAccompanimentGegeContextAndZhangJieProgramKeywordPickProgramMaster() {
        // 歌手写「格格」+ 歌手2025：伴奏歌手证据也要认 Grace/格瑞丝 标题
        val gegeItems = JSONArray()
            .put(biliItem("BV_HP2", "【卡拉OK伴奏】闪闪惹人爱(伴奏) | Grace Kinstler格瑞丝·金斯勒 | 歌手2025", "4:13", "ChengZon"))
        BilibiliAccompaniment.httpGetForTest = mockBiliAccompHttp(gegeItems, mutableListOf())
        val trGege = BilibiliAccompaniment.find(Song("kugou", "g2", "闪闪惹人爱 (Live)", "格格", album = "歌手2025 第9期", durationMs = 252_891L), budgetMs = 5_000L)
        assertNotNull(trGege)
        assertEquals("BV_HP2", trGege!!.lyricHint?.id)

        // 张杰：带「时光音乐会」且 223s 的伴奏应压过无节目标签且偏 225s 的带和声原版伴奏
        // 注：原夹具作者曾用真实卖家号名（伴奏珈/山丘音乐伴奏），2.2.21 起这些号已被 UID/昵称硬封，改用中性名
        val zjItems = JSONArray()
            .put(biliItem("BV_UP", "月亮之上（张杰带和声原版伴奏）", "3:45", "某伴奏UP"))
            .put(biliItem("BV_AC", "张杰 - 月亮之上 时光音乐会_高质量 和声伴奏", "3:43", "时光音乐棚", "和声,张杰,伴奏"))
        BilibiliAccompaniment.httpGetForTest = mockBiliAccompHttp(zjItems, mutableListOf())
        val trZj = BilibiliAccompaniment.find(Song("kugou", "z", "月亮之上 (2021时光音乐会第3期现场)", "张杰", album = "时光音乐会", durationMs = 222_200L), budgetMs = 5_000L)
        assertNotNull(trZj)
        assertEquals("BV_AC", trZj!!.lyricHint?.id)
    }

    // ---------------- 5. MV 严筛：酷狗 90 秒短片、B 站海报/音准/预告 ----------------

    @Test
    fun kugouMvRejects90sShortClipForSinger2025AndDoesNotFetchItsStream() {
        val arr = JSONArray()
            .put(JSONObject().put("hash", "mv_90").put("filename", "闪闪惹人爱(Live)").put("singername", "Grace Kinstler").put("duration", 90))
            .put(JSONObject().put("hash", "mv_other").put("filename", "闪闪惹人爱 (歌手2024 第9期现场)").put("singername", "Grace Kinstler").put("duration", 253))
        val json = JSONObject().put("data", JSONObject().put("info", arr)).toString()
        val song = Song("kugou", "g", "闪闪惹人爱 (Live)", "Grace Kinstler", album = "歌手2025 第9期", durationMs = 252_891L)
        val ranked = KugouMv.scoreSearchCandidates(json, song)
        assertTrue(ranked.none { it.hash == "mv_90" })
        assertTrue(ranked.none { it.hash == "mv_other" })

        val playUrls = mutableListOf<String>()
        KugouMv.httpGetForTest = { url, _ ->
            if (url.contains("search/mv")) json else {
                playUrls.add(url)
                JSONObject().put("status", 1).put("mvdata", JSONObject().put("hd", JSONObject().put("downurl", "http://x/a.mkv"))).toString()
            }
        }
        val clips = KugouMv.findClips(song)
        assertTrue(clips.isEmpty())
        assertTrue("90 秒短片 MV 绝不能进入取流尝试", playUrls.isEmpty())
    }

    @Test
    fun biliMvRejectsLyricSlideshowPitchAnalysisAnd91sTeaserButAcceptsFullStage() {
        val song = Song("kugou", "g", "闪闪惹人爱 (Live)", "Grace Kinstler", album = "歌手2025 第9期", durationMs = 252_891L)
        fun o(bvid: String, title: String, dur: String, author: String = "up", tag: String = "歌手2025,Grace Kinstler") =
            JsonParser.parseString(JSONObject().put("bvid", bvid).put("title", title).put("duration", dur).put("author", author).put("tag", tag).put("description", "").toString()).asJsonObject

        assertFalse(MVResolver.biliEligible(o("BV1kZxqzbErF", "【纯享】闪闪惹人爱(live) | Grace Kinstler格瑞丝·金斯勒 | 歌手2025 | 动态歌词 |高音质", "4:13", "ChengZon橙总"), song))
        assertFalse(MVResolver.biliEligible(o("BV1auu7zkEcd", "【歌手第九期】格瑞丝·金斯勒《闪闪惹人爱》实时音准动态", "4:15", "不是学长是学弟"), song))
        assertFalse(MVResolver.biliEligible(o("BV1u6MZzDEVA", "Grace Kinstler｜《歌手2025》EP09「闪闪惹人爱」", "1:31", "GraceKinstler", "歌手2025,我是歌手"), song))
        // 跨年等其他节目也不能因高分混入歌手2025
        assertFalse(MVResolver.biliEligible(o("BV_NY", "Grace Kinstler《闪闪惹人爱》跨年演唱会现场", "4:13", "湖南卫视", "跨年,Grace Kinstler"), song))

        assertTrue(MVResolver.biliEligible(o("BV_FULL", "【歌手2025】Grace Kinstler《闪闪惹人爱》舞台纯享完整现场", "4:13", "芒果TV", "歌手2025,Grace Kinstler,舞台"), song))
    }

    // ---------------- 6. 芒果 TV 官方 MV 纯函数与端到端 mock ----------------

    private fun mangoSearchJson(): String {
        val contents = JSONArray()
        fun item(vid: String, title: String, update: String, corner: String = "") {
            val d = JSONObject().put("vid", vid).put("title", title).put("updateInfo", update)
                .put("url", "//www.mgtv.com/b/753011/$vid.html")
                .put("rightTopCorner", if (corner.isBlank()) JSONObject() else JSONObject().put("text", corner))
            contents.put(JSONObject().put("type", "video").put("data", d))
        }
        item("23191511", "直拍：格瑞丝·金斯勒《闪闪惹人爱》", "00:47")
        item("23188862", "纯享版：格瑞丝·金斯勒《闪闪惹人爱》", "04:23")
        item("23193623", "竖屏纯享 格瑞丝·金斯勒《闪闪惹人爱》", "04:19", "VIP")
        item("18027541", "宋茜演唱《闪闪惹人爱》点燃全场", "03:04")
        return JSONObject().put("code", 200).put("data", JSONObject().put("contents", contents)).toString()
    }

    @Test
    fun mangoSignatureMatchesMd5RuleAndSearchScoringKeepsOnlyPureFullStage() {
        val url = MangoTvMv.buildSignedSearchUrl("歌手2025 闪闪惹人爱 格瑞丝", did = "d".repeat(32), nonce = "a".repeat(32), nowIso = "2026-12-29T06:00:00Z")
        assertTrue(url.startsWith("https://mobileso.bz.mgtv.com/pc/search/v2?"))
        val query = url.substringAfter("?")
        val pairs = query.split("&")
        val sig = pairs.first { it.startsWith("signature=") }.substringAfter("=")
        val rawPairs = pairs.filter { !it.startsWith("signature=") }
        val md5 = java.security.MessageDigest.getInstance("MD5").digest("xHAa3YZflWLogZUOzl${rawPairs.joinToString("&")}xHAa3YZflWLogZUOzl".toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals(md5, sig)
        assertEquals("%E6%AD%8C%E6%89%8B2025", MangoTvMv.encodeUriJs("歌手2025"))
        assertEquals("2026-12-29T06:00:00Z", MangoTvMv.encodeUriJs("2026-12-29T06:00:00Z"))

        val song = Song("kugou", "g", "闪闪惹人爱 (Live)", "格格", album = "歌手2025 第9期", durationMs = 252_891L)
        val ranked = MangoTvMv.scoreSearchCandidates(mangoSearchJson(), song, "闪闪惹人爱", "${song.name} ${song.album}")
        assertEquals(1, ranked.size)
        assertEquals("23188862", ranked.first().vid)
    }

    @Test
    fun mangoFindClipsVerifiesVinfoProgramSkipsVerticalAndPaysNoVipAndSupportsRefresh() {
        val searchedVinfo = mutableListOf<String>()
        var atclCount = 0
        val streamListBody = JSONObject().put("code", 200).put("data", JSONObject()
            .put("paymark", "0").toString()).let { _ ->
            // 直接用 JSONObject 构造规范结构
            JSONObject().put("code", 200).put("data", JSONObject()
                .put("stream", JSONArray()
                    .put(JSONObject().put("needPay", "1").put("url", "").put("videoFormat", "H264").put("fileEx", ".m3u8").put("definition", "4").put("videoWidth", "1920").put("videoHeight", "1080"))
                    .put(JSONObject().put("needPay", "0").put("url", "/atcl?pm2=good720").put("videoFormat", "H264").put("fileEx", ".m3u8").put("definition", "3").put("videoWidth", "1276").put("videoHeight", "720").put("filebitrate", "1931"))
                    .put(JSONObject().put("needPay", "0").put("url", "/atcl?pm2=vert").put("videoFormat", "H264").put("fileEx", ".m3u8").put("definition", "2").put("videoWidth", "720").put("videoHeight", "1280"))
                )
                .put("stream_domain", JSONArray().put("https://disp.example.com"))
            ).toString()
        }

        MangoTvMv.httpGetForTest = { url, _ ->
            when {
                url.contains("mobileso.bz.mgtv.com/pc/search/v2") -> mangoSearchJson()
                url.contains("/player/vinfo") -> {
                    val vid = url.substringAfter("video_id=").substringBefore("&")
                    searchedVinfo.add(vid)
                    val clipName = if (vid == "23188862") "歌手2025" else "其他综艺"
                    val dur = if (vid == "23188862") "263" else "91"
                    JSONObject().put("code", 200).put("data", JSONObject().put("clip_name", clipName).put("title", "格瑞丝·金斯勒《闪闪惹人爱》").put("duration", dur)).toString()
                }
                url.contains("/video/streamList") -> streamListBody
                url.startsWith("https://disp.example.com/atcl?pm2=good720") -> {
                    atclCount++
                    JSONObject().put("info", "https://cdn.example.com/full_stage.m3u8?pm=v$atclCount").toString()
                }
                else -> error("不应请求地址: $url")
            }
        }

        val song = Song("kugou", "g", "闪闪惹人爱 (Live)", "格格", album = "歌手2025 第9期", durationMs = 252_891L)
        val clips = MangoTvMv.findClips(song)
        assertEquals(1, clips.size)
        assertEquals(MVResolver.StreamKind.HLS, clips.first().streamKind)
        assertEquals("mgtv", clips.first().sourceTag)
        assertEquals(720, clips.first().height)
        assertTrue(clips.first().url.startsWith("https://cdn.example.com/full_stage.m3u8"))
        assertTrue("竖屏流绝不能去兑换 m3u8", clips.none { it.height == 1280 })
        assertTrue(searchedVinfo.first() == "23188862")

        val refreshed = MangoTvMv.refreshStream(clips.first())
        assertNotNull(refreshed)
        assertTrue(refreshed!!.url.contains("pm=v$atclCount"))
        assertTrue(atclCount >= 2)
    }

    // ---------------- 7. 恢复网易云 MV 与 酷狗→B站→网易云 优先级 ----------------

    private fun neteaseMvItem(id: Long, name: String, artist: String, durMs: Long) =
        JSONObject().put("id", id).put("name", name).put("artistName", artist).put("duration", durMs)
            .put("artists", JSONArray().put(JSONObject().put("name", artist)))

    @Test
    fun neteaseMvRejectsWrongSingerCoverShortAndWrongProgramAndFetchesOfficialMp4() {
        fun score(o: JSONObject, song: Song): Int? =
            MVResolver.neteaseMvCandidateScore(com.google.gson.JsonParser.parseString(o.toString()).asJsonObject, song)

        val zj = Song("kugou", "z1", "月亮之上", "张杰", durationMs = 222_000L)
        assertNull(score(neteaseMvItem(1L, "月亮之上", "凤凰传奇", 220_000L), zj))
        assertNull(score(neteaseMvItem(2L, "月亮之上【原唱：凤凰传奇】（Cover：张杰）", "杨浩", 223_000L), zj))
        assertNull(score(neteaseMvItem(3L, "这就是爱", "张杰", 19_000L), zj))
        assertNull(score(neteaseMvItem(4L, "最美的太阳", "张杰", 259_000L), zj))
        assertNull(score(neteaseMvItem(5L, "张韶涵、肖战-Faded(live)", "张韶涵官方后援会", 260_000L), Song("kugou", "f", "Faded", "张韶涵", durationMs = 260_000L)))
        assertNotNull(score(neteaseMvItem(6L, "月亮之上", "张杰", 221_000L), zj))

        val zjLive = Song("kugou", "z2", "月亮之上 (Live)", "张杰", album = "时光音乐会", durationMs = 222_000L)
        assertNull("指定时光音乐会 Live 时，网易云无节目信息的录音室 MV 不得混入", score(neteaseMvItem(7L, "月亮之上", "张杰", 222_000L), zjLive))

        MVResolver.neteaseHttpGetForTest = { url, _ ->
            when {
                url.contains("type=1004") -> JSONObject().put("code", 200).put(
                    "result",
                    JSONObject().put(
                        "mvs",
                        JSONArray()
                            .put(neteaseMvItem(101L, "月亮之上", "凤凰传奇", 220_000L))
                            .put(neteaseMvItem(102L, "月亮之上", "张杰", 221_000L))
                    )
                ).toString()
                url.contains("/api/song/enhance/play/mv/url") && url.contains("id=102") ->
                    JSONObject().put("code", 200).put("data", JSONObject().put("url", "http://vod.126.net/official_102.mp4")).toString()
                else -> error("意外地址: $url")
            }
        }
        val clips = MVResolver.findNeteaseClips(zj)
        assertEquals(1, clips.size)
        assertEquals("netease", clips.first().sourceTag)
        assertEquals(MVResolver.StreamKind.PROGRESSIVE_H264, clips.first().streamKind)
        assertEquals("https://vod.126.net/official_102.mp4", clips.first().url)
    }

    @Test
    fun mvChainFollowsKugouThenBilibiliThenNeteaseAndNeverLetsMangoJumpBilibili() {
        val appCtx = org.robolectric.RuntimeEnvironment.getApplication()
        val song = Song("kugou", "mv_prio", "光的方向", "张碧晨", durationMs = 210_000L)
        val controller = org.robolectric.Robolectric.buildActivity(
            com.ld.ktv.ui.PlayerActivity::class.java,
            com.ld.ktv.ui.PlayerActivity.intentOf(appCtx, song)
        ).create()
        val activity = controller.get()
        try {
            val m = activity.javaClass.getDeclaredMethod("resolveMvPlanFrom", Song::class.java, Int::class.javaPrimitiveType)
            m.isAccessible = true
            fun plan(fromStage: Int): Pair<List<MVResolver.MvClip>, Int> {
                val p = m.invoke(activity, song, fromStage)!!
                val cf = p.javaClass.getDeclaredField("clips").apply { isAccessible = true }
                val sf = p.javaClass.getDeclaredField("stage").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                return Pair(cf.get(p) as List<MVResolver.MvClip>, sf.getInt(p))
            }

            val kugouClip = MVResolver.MvClip("https://kg.example/kg.mkv", emptyMap(), sourceTag = "kugou")
            val mangoClip = MVResolver.MvClip("https://mg.example/mg.m3u8", emptyMap(), sourceTag = "mgtv")
            KugouMv.findClipsLoaderForTest = { listOf(kugouClip) }
            MangoTvMv.findClipsLoaderForTest = { listOf(mangoClip) }
            var biliSearchCount = 0
            MVResolver.searchLoaderForTest = {
                biliSearchCount++
                com.google.gson.JsonArray().apply {
                    add(
                        com.google.gson.JsonObject().apply {
                            addProperty("bvid", "BV_BILI_PRIO"); addProperty("cid", "11")
                            addProperty("title", "张碧晨《光的方向》官方MV"); addProperty("author", "张碧晨")
                            addProperty("duration", "3:30"); addProperty("tag", "张碧晨,光的方向"); addProperty("description", "")
                        }
                    )
                }
            }
            MVResolver.playUrlLoaderForTest = { _, _, _ ->
                val u = "https://upos-sz-estgoss.bilivideo.com/test_prio.m3u8?deadline=${System.currentTimeMillis() / 1000 + 3600}"
                "{\"code\":0,\"data\":{\"quality\":80,\"format\":\"m4s\",\"durl\":[{\"url\":\"$u\"}]}}"
            }
            var neteaseCalled = false
            MVResolver.neteaseHttpGetForTest = { _, _ -> neteaseCalled = true; "{}" }

            // 1. 酷狗有货：只用酷狗
            MVResolver.clearMvCache()
            val p0 = plan(0)
            assertEquals(0, p0.second)
            assertEquals("kugou", p0.first.first().sourceTag)
            assertEquals(0, biliSearchCount)

            // 2. 酷狗空、B 站有货：必须落 B 站，芒果绝不能插队，网易云也不触发
            KugouMv.findClipsLoaderForTest = { emptyList() }
            MVResolver.clearMvCache()
            val p1 = plan(0)
            assertEquals(1, p1.second)
            assertEquals("bilibili", p1.first.first().sourceTag)
            assertTrue(biliSearchCount >= 1)
            assertFalse(neteaseCalled)

            // 3. 酷狗、B 站都空：落网易云音乐，网易云直链真实解析成功
            MVResolver.clearMvCache()
            MVResolver.searchLoaderForTest = { com.google.gson.JsonArray() }
            neteaseCalled = false
            MVResolver.neteaseHttpGetForTest = { url, _ ->
                neteaseCalled = true
                when {
                    url.contains("type=1004") -> JSONObject().put(
                        "result", JSONObject().put("mvs", JSONArray().put(neteaseMvItem(201L, "光的方向", "张碧晨", 210_000L)))
                    ).toString()
                    url.contains("/api/song/enhance/play/mv/url") ->
                        JSONObject().put("code", 200).put("data", JSONObject().put("url", "https://vod.126.net/zbc_guang.mp4")).toString()
                    else -> "{}"
                }
            }
            val p2 = plan(0)
            assertTrue(neteaseCalled)
            assertEquals(2, p2.second)
            assertEquals("netease", p2.first.first().sourceTag)
        } finally {
            controller.destroy()
            KugouMv.findClipsLoaderForTest = null
            MangoTvMv.findClipsLoaderForTest = null
            MVResolver.searchLoaderForTest = null
            MVResolver.playUrlLoaderForTest = null
            MVResolver.neteaseHttpGetForTest = null
            MVResolver.clearMvCache()
        }
    }

    @Test
    fun singerAvatarThumbUrlAndWebCutButtonLabel() {
        val u = "https://p1.music.126.net/abc/123.jpg"
        assertEquals("$u?param=160y160", com.ld.ktv.util.ImageLoader.thumbUrlForTest(u, 160))
        assertEquals("$u?param=320y320", com.ld.ktv.util.ImageLoader.thumbUrlForTest(u, 999))
        assertEquals("$u?param=120y120", com.ld.ktv.util.ImageLoader.thumbUrlForTest(u, 60))
        assertEquals("$u?param=100y100", com.ld.ktv.util.ImageLoader.thumbUrl("$u?param=100y100", 160))
        assertEquals("https://example.com/a.jpg", com.ld.ktv.util.ImageLoader.thumbUrl("https://example.com/a.jpg", 160))

        val html = org.robolectric.RuntimeEnvironment.getApplication().assets.open("web/index.html").bufferedReader().use { it.readText() }
        assertTrue(html.contains("<button id=\"btnNext\">切歌</button>"))
        assertFalse(html.contains("<button id=\"btnNext\">下一首</button>"))
    }
}
