package com.ld.ktv

import com.ld.ktv.data.Song
import com.ld.ktv.source.FivesingSource
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 2.0.8 伴奏检索规则：优先「歌名 歌手」→「歌名 歌手 原版伴奏」，只在伴奏栏(type=bz)里筛。 */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33])
class FiveSingBz208Test {

    private fun item(id: String, title: String, type: String): JSONObject =
        JSONObject()
            .put("songId", id)
            .put("typeEname", type)
            .put("songName", title)
            .put("originSinger", "")

    private fun page(arr: List<JSONObject>): String =
        JSONObject().put("list", JSONArray(arr)).toString()

    private fun okUrl(id: String, type: String): String =
        JSONObject().put("code", 1000).put(
            "data", JSONObject().put("hqurl", "https://cdn.test/$id-$type.mp3")
        ).toString()

    @Test
    fun primaryKeywordIsTitleThenSingerAndOnlyBzColumnIsUsed() {
        val keywords = mutableListOf<String>()
        val askedUrlTypes = mutableListOf<String>()
        val src = FivesingSource(
            pageLoader = { kw, _ ->
                keywords.add(kw)
                page(
                    listOf(
                        // yc 翻唱条目标题带“原版伴奏”满分 100，但不在伴奏栏，必须排除
                        item("yc1", "林俊杰 江南 原版伴奏", "yc"),
                        // fc 翻唱标题带 instrumental 也必须排除
                        item("fc1", "江南 林俊杰 instrumental", "fc"),
                        // 伴奏栏 bz 条目：标题不含“伴奏”二字，但属于伴奏栏且歌名/歌手命中(80分)
                        item("bz-clean", "林俊杰 - 江南 (2013年巡演立体声版)", "bz")
                    )
                )
            },
            urlLoader = { id, type ->
                askedUrlTypes.add("$id:$type")
                okUrl(id, type)
            }
        )
        val t = src.accompaniment(Song("netease", "108914", "江南", "林俊杰"))
        assertNotNull(com.ld.ktv.util.DiagLog.snapshotLines().takeLast(12).joinToString("\n"), t)
        assertEquals(listOf("江南 林俊杰"), keywords)
        assertEquals(listOf("bz-clean:bz"), askedUrlTypes)
        assertEquals("bz-clean", t!!.lyricHint?.id)
        assertEquals("bz", t.lyricHint?.extra?.get("type"))
        assertEquals("fivesing", t.sourceId)
    }

    @Test
    fun fallsBackToOriginalAccompanimentKeywordWhenPrimaryBzColumnMisses() {
        val calls = mutableListOf<String>()
        val src = FivesingSource(
            pageLoader = { kw, page ->
                calls.add("$kw@p$page")
                if (kw == "野草 金志文") {
                    // 第 1 页伴奏栏无达标候选（混大量翻唱与另一首歌）
                    page(
                        listOf(
                            item("u1", "野草 金志文 翻唱", "yc"),
                            item("b1", "远走高飞 原版伴奏", "bz"),
                            item("b2", "野草 男声版翻唱 原唱", "bz") // score = 50-40 = 10 < 30
                        )
                    )
                } else {
                    page(listOf(item("real-bz", "金志文《野草》原版伴奏", "bz")))
                }
            },
            urlLoader = { id, type -> okUrl(id, type) }
        )
        val t = src.accompaniment(Song("netease", "1", "野草", "金志文"))
        assertNotNull(com.ld.ktv.util.DiagLog.snapshotLines().takeLast(12).joinToString("\n"), t)
        assertEquals("real-bz", t!!.lyricHint?.id)
        // kw1 翻完最多 3 页（此处 3 页均为未命中）后切到 kw2 第 1 页立即命中
        assertTrue(calls.first().startsWith("野草 金志文@p1"))
        assertTrue(calls.contains("野草 金志文 原版伴奏@p1"))
        assertEquals("real-bz", calls.last().substringBefore("@").let { it; t.lyricHint!!.id })
    }

    @Test
    fun totalPagesPerCallBoundedSoSecondKeywordCannotDrainSearchBudget() {
        var http = 0
        val src = FivesingSource(
            pageLoader = { _, _ ->
                http++
                page(listOf(item("x", "完全不相关歌曲", "yc")))
            },
            urlLoader = { id, type -> okUrl(id, type) }
        )
        var fakeNow = 1_000_000L
        src.nowMsProviderForTest = { fakeNow }
        // 连续 10 首不同无匹配歌曲：受 9 次/分钟预算和单次页数上限双重约束，上游 HTTP 绝不超 9
        repeat(10) { i ->
            src.accompaniment(Song("netease", "s$i", "冷门歌$i", "某歌手"))
        }
        assertEquals(9, http)
    }
}
