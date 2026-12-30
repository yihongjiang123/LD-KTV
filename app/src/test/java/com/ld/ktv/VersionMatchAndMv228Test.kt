package com.ld.ktv

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.google.gson.JsonParser
import com.ld.ktv.data.Song
import com.ld.ktv.player.BilibiliAccompaniment
import com.ld.ktv.player.KugouMv
import com.ld.ktv.source.KugouKrc
import com.ld.ktv.source.KugouSource
import com.ld.ktv.source.SongMatch
import com.ld.ktv.source.VersionMatch
import com.ld.ktv.ui.EndingVideoActivity
import com.ld.ktv.ui.MarqueeTextView
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64
import java.util.zip.Deflater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VersionMatchAndMv228Test {

    @Before
    fun setUp() {
        KugouMv.resetForTest()
        BilibiliAccompaniment.httpGetForTest = null
    }

    private fun krcB64(lines: List<Pair<Long, String>>): String {
        val sb = StringBuilder()
        for ((st, text) in lines) {
            sb.append("[$st,${(text.length * 200).toLong()}]")
            text.forEachIndexed { idx, ch -> sb.append("<${idx * 200},200,0>$ch") }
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

    @Test
    fun krcDropsTitleSingerHeaderLineSoIntroAndBubbleStartAtRealSungLine() {
        val b64 = krcB64(listOf(
            356L to "沉默的羔羊 (Live) - 周深",
            2492L to "词：芪静典",
            35811L to "失落的雨飘向何处",
            39717L to "骄傲的花也会无助"
        ))
        val ly = KugouKrc.decodeAndParse(b64)
        assertNotNull(ly)
        assertEquals(listOf("失落的雨飘向何处", "骄傲的花也会无助"), ly!!.lines.map { it.text })
        assertEquals(35811L, ly.lines.first().timeMs)
        assertTrue(ly.lines.all { it.krcCurve != null })
    }

    @Test
    fun lyricForPrefersMatchingLiveOrStudioVersionOverDurationOnlyMatch() {
        // 目标时长 255s 更接近录音室 253s，但目标版本是时光音乐会 Live -> 必须选 Live LRC；反之录音室目标选录音室 LRC
        val lrcStudio = (1..22).joinToString("\n") { "[00:%02d.00]录音室歌词第%d句".format(it, it) }
        val lrcLive = (1..22).joinToString("\n") { "[00:%02d.00]时光音乐会歌词第%d句".format(it, it) }
        val studioHash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val liveHash = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

        val src = KugouSource { url, _ ->
            when {
                url.contains("song_search_v2") || url.contains("api/v3/search/song") -> {
                    JSONObject().put("data", JSONObject()
                        .put("lists", JSONArray()
                            .put(JSONObject().put("FileHash", studioHash).put("SongName", "唯一").put("SingerName", "G.E.M.邓紫棋").put("Duration", 253).put("AlbumName", "T.I.M.E."))
                            .put(JSONObject().put("FileHash", liveHash).put("SongName", "唯一 (2023时光音乐会·老友记现场)").put("SingerName", "G.E.M.邓紫棋").put("Duration", 257).put("AlbumName", "时光音乐会"))
                        )
                        .put("info", JSONArray())
                    ).toString()
                }
                url.contains("hash=$liveHash") -> JSONObject().put("candidates", JSONArray()
                    .put(JSONObject().put("id", "LIVE_LRC").put("accesskey", "K1").put("singer", "G.E.M.邓紫棋").put("song", "唯一").put("duration", 257000))).toString()
                url.contains("hash=$studioHash") -> JSONObject().put("candidates", JSONArray()
                    .put(JSONObject().put("id", "STU_LRC").put("accesskey", "K2").put("singer", "G.E.M.邓紫棋").put("song", "唯一").put("duration", 253000))).toString()
                url.contains("id=LIVE_LRC") -> JSONObject().put("content", Base64.getEncoder().encodeToString(lrcLive.toByteArray())).toString()
                url.contains("id=STU_LRC") -> JSONObject().put("content", Base64.getEncoder().encodeToString(lrcStudio.toByteArray())).toString()
                else -> "{}"
            }
        }
        // mock download 走 fmt=krc 失败再 fmt=lrc：确保假返回区分 fmt
        val src2 = KugouSource { url, _ ->
            when {
                url.contains("fmt=krc") -> "{}"
                url.contains("id=LIVE_LRC") -> JSONObject().put("content", Base64.getEncoder().encodeToString(lrcLive.toByteArray())).toString()
                url.contains("id=STU_LRC") -> JSONObject().put("content", Base64.getEncoder().encodeToString(lrcStudio.toByteArray())).toString()
                else -> src.let {
                    // 委托除 download 外的请求：用直接 mock 重发逻辑
                    when {
                        url.contains("song_search_v2") || url.contains("api/v3/search/song") -> JSONObject().put("data", JSONObject()
                            .put("lists", JSONArray()
                                .put(JSONObject().put("FileHash", studioHash).put("SongName", "唯一").put("SingerName", "G.E.M.邓紫棋").put("Duration", 253).put("AlbumName", "T.I.M.E."))
                                .put(JSONObject().put("FileHash", liveHash).put("SongName", "唯一 (2023时光音乐会·老友记现场)").put("SingerName", "G.E.M.邓紫棋").put("Duration", 257).put("AlbumName", "时光音乐会"))
                            ).put("info", JSONArray())).toString()
                        url.contains("hash=$liveHash") -> JSONObject().put("candidates", JSONArray()
                            .put(JSONObject().put("id", "LIVE_LRC").put("accesskey", "K1").put("singer", "G.E.M.邓紫棋").put("song", "唯一").put("duration", 257000))).toString()
                        url.contains("hash=$studioHash") -> JSONObject().put("candidates", JSONArray()
                            .put(JSONObject().put("id", "STU_LRC").put("accesskey", "K2").put("singer", "G.E.M.邓紫棋").put("song", "唯一").put("duration", 253000))).toString()
                        else -> "{}"
                    }
                }
            }
        }
        val liveLy = src2.lyricFor("唯一 (2023时光音乐会·老友记现场)", "G.E.M.邓紫棋", 255_000L)
        assertNotNull(liveLy)
        assertTrue(liveLy!!.lines.first().text.contains("时光音乐会歌词"))

        val stuLy = src2.lyricFor("唯一", "G.E.M.邓紫棋", 255_000L, albumHint = "T.I.M.E.")
        assertNotNull(stuLy)
        assertTrue(stuLy!!.lines.first().text.contains("录音室歌词"))
    }

    @Test
    fun kugouMvStudioUniqueFallsToTimeConcertMvAndNotOtherMvs() {
        val json = mvJson(
            Triple("mv_80s", "唯一", "G.E.M.邓紫棋") to 80,
            Triple("mv_mix", "G.E.M.邓紫棋《唯一》混剪现场完整版", "长达") to 250,
            Triple("mv_time", "G.E.M. 邓紫棋《唯一》2023时光音乐会·老友记第4期", "奋斗") to 251,
            Triple("mv_other", "邓紫棋《唯一》", "请宝贝转身") to 251
        )
        val song = Song("kugou", "h", "唯一", "G.E.M.邓紫棋", album = "T.I.M.E.", durationMs = 253_000L)
        val ranked = KugouMv.scoreSearchCandidates(json, song)
        assertEquals("mv_time", ranked.first().hash)
        assertTrue(ranked.none { it.hash == "mv_80s" })

        val mvphpHashes = mutableListOf<String>()
        KugouMv.httpGetForTest = { url, _ ->
            when {
                url.contains("search/mv") -> json
                url.contains("mv.php") -> {
                    mvphpHashes.add(url.substringAfter("hash=").substringBefore("&"))
                    playJson()
                }
                else -> "{}"
            }
        }
        val clips = KugouMv.findClips(song)
        assertEquals(2, clips.size)
        assertTrue(mvphpHashes.isNotEmpty() && mvphpHashes.all { it == "mv_time" })
    }

    @Test
    fun kugouMvShenshenStrictlyPicksMusicYuanPlanNotNewYearGala() {
        val json = mvJson(
            Triple("mv_ny", "沉默的羔羊(更好2025江苏卫视跨年演唱会现场)", "周深") to 228,
            Triple("mv_fan", "《沉默的羔羊》饭拍 周深#音乐缘计划", "豆豆果") to 46,
            Triple("mv_pure", "《沉默的羔羊》周深（纯享版） ——音乐缘计划", "Iamaprince") to 235,
            Triple("mv_tag", "沉默的羔羊 周深（音乐缘计划）", "時間") to 233
        )
        val song = Song("kugou", "s", "沉默的羔羊", "周深", album = "音乐缘计划 第1期", durationMs = 235_000L)
        val mvphpHashes = mutableListOf<String>()
        KugouMv.httpGetForTest = { url, _ ->
            when {
                url.contains("search/mv") -> json
                url.contains("mv.php") -> {
                    val h = url.substringAfter("hash=").substringBefore("&")
                    mvphpHashes.add(h)
                    playJson()
                }
                else -> "{}"
            }
        }
        val clips = KugouMv.findClips(song)
        assertEquals(2, clips.size)
        assertTrue(mvphpHashes.isNotEmpty())
        assertTrue("只能取音乐缘计划 MV，跨年 MV 绝不能被尝试: $mvphpHashes", mvphpHashes.none { it == "mv_ny" || it == "mv_fan" })
        assertTrue(mvphpHashes.first() in setOf("mv_pure", "mv_tag"))
    }

    @Test
    fun fadedDuetSingerKeywordAndBilibiliSingerGatePreventAlanWalkerSubstitution() {
        assertEquals("张韶涵 肖战", SongMatch.searchSingerTerm("张韶涵、肖战"))
        assertEquals("张韶涵 肖战", SongMatch.searchSingerTerm("张韶涵和肖战"))

        // B站 Alan Walker 版 Faded 伴奏不能被当成张韶涵肖战版伴奏
        val alanItem = JSONObject().put("bvid", "BV_ALAN").put("title", "Alan Walker - Faded 原版伴奏").put("duration", "3:33").put("author", "欧美伴奏王").put("is_pay", 0)
        assertNull(BilibiliAccompaniment.scoreCandidate(JsonParser.parseString(alanItem.toString()).asJsonObject, "Faded", "张韶涵、肖战", 263_000L))

        // 酷狗伴奏第一关键词直接是「歌名 + 分歌手空格词 + 伴奏」，命中「Faded (Live|伴奏) 张韶涵、肖战」
        val searchedUrls = mutableListOf<String>()
        val src = KugouSource { url, _ ->
            searchedUrls.add(url)
            when {
                url.contains("song_search_v2") || url.contains("api/v3/search/song") -> JSONObject().put("data", JSONObject()
                    .put("lists", JSONArray().put(JSONObject()
                        .put("FileHash", "fadedacc1").put("SongName", "Faded (Live|伴奏)").put("SingerName", "张韶涵、肖战").put("Duration", 263).put("PayType", 3)))
                    .put("info", JSONArray())
                ).toString()
                url.contains("hash=fadedacc1") || url.contains("Hash=fadedacc1") || url.contains("hash=FADEDACC1") -> JSONObject()
                    .put("status", 1).put("url", "http://cdn.kugou.com/faded_live_acc.mp3").put("timeLength", 263).toString()
                url.contains("trackercdn.kugou.com/i/v2/") -> JSONObject().put("status", 2).toString()
                else -> "{}"
            }
        }
        val tr = src.accompaniment(Song("kugou", "f1", "Faded (Live)", "张韶涵、肖战", durationMs = 263_000L))
        assertNotNull(tr)
        assertEquals("http://cdn.kugou.com/faded_live_acc.mp3", tr!!.url)
        // 多关键词并发搜索追加顺序不确定，验证候选关键词中存在「歌名+双歌手」首关键词即可
        val kws = searchedUrls.filter { "keyword=" in it }.map {
            java.net.URLDecoder.decode(it.substringAfter("keyword=").substringBefore("&"), "UTF-8")
        }
        assertTrue("并发搜索未发出带双歌手的关键词: $kws", kws.any { it.contains("Faded") && it.contains("张韶涵") && it.contains("肖战") })
    }

    @Test
    fun kugouMvFadedPicksProgramDuetMvNotAccompanimentVersionMv() {
        val json = mvJson(
            Triple("mv_acc_mv", "Faded(伴奏版)", "张韶涵、肖战") to 263,
            Triple("mv_dj", "2020抖音最火爆美女dj《Faded》张韶涵/肖战 版", "音乐潮资讯") to 209,
            Triple("mv_ok", "中国梦之声 张韶涵、肖战 - Faded 神仙组合第一次合作", "大大怪") to 264,
            Triple("mv_ok2", "Faded（中国梦之声·我们的歌 第9期）", "张韶涵、肖战") to 264
        )
        val song = Song("kugou", "f", "Faded (Live)", "张韶涵、肖战", album = "中国梦之声·我们的歌第一季 第9期", durationMs = 263_000L)
        val ranked = KugouMv.scoreSearchCandidates(json, song)
        assertTrue(ranked.none { it.hash == "mv_acc_mv" || it.hash == "mv_dj" })
        assertTrue(ranked.first().hash in setOf("mv_ok", "mv_ok2"))
    }

    @Test
    fun psaMarqueeHasNoBackgroundBoxAndFullWidth() {
        val act = Robolectric.buildActivity(EndingVideoActivity::class.java).setup().get()
        val root = act.window.decorView
        val mq = findMarquee(root)
        assertNotNull(mq)
        assertNull("公益广告跑马灯不能带背景框", mq!!.background)
        val d = act.resources.displayMetrics.density
        val lp = mq.layoutParams as FrameLayout.LayoutParams
        assertEquals("公益跑马灯范围应与 MV 跑马灯一致（440dp 居中）", (440 * d).toInt(), lp.width)
        assertEquals((44 * d).toInt(), lp.height)
        assertEquals((12 * d).toInt(), lp.topMargin)
        assertTrue(lp.gravity and android.view.Gravity.CENTER_HORIZONTAL != 0)
        assertTrue(mq.gravity and android.view.Gravity.START != 0 || mq.gravity == (android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL))
    }

    private fun findMarquee(v: View): MarqueeTextView? {
        if (v is MarqueeTextView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findMarquee(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun mvJson(vararg items: Pair<Triple<String, String, String>, Int>): String {
        val arr = JSONArray()
        for ((t, dur) in items) arr.put(JSONObject().put("hash", t.first).put("filename", t.second).put("singername", t.third).put("duration", dur))
        return JSONObject().put("data", JSONObject().put("info", arr)).toString()
    }

    private fun playJson(): String = JSONObject()
        .put("status", 1).put("errcode", 0)
        .put("mvdata", JSONObject().put("hd", JSONObject().put("downurl", "http://fsmvpc.kugou.com/a/hd.mkv").put("bitrate", 1_000_000)).put("sd", JSONObject().put("downurl", "http://fsmvpc.kugou.com/a/sd.mkv").put("bitrate", 500_000)))
        .toString()
}
