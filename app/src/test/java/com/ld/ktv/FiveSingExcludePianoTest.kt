package com.ld.ktv

import com.ld.ktv.data.Song
import com.ld.ktv.source.FivesingSource
import com.ld.ktv.source.SongMatch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 伴奏排除钢琴版（歌名 歌手(钢琴版) 等直接去掉）；纯功能测试，不依赖模拟器。 */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33])
class FiveSingExcludePianoTest {

    private fun item(id: String, title: String, type: String): JSONObject =
        JSONObject().put("songId", id).put("typeEname", type).put("songName", title).put("originSinger", "")

    private fun page(arr: List<JSONObject>): String =
        JSONObject().put("list", JSONArray(arr)).toString()

    private fun okUrl(id: String, type: String): String =
        JSONObject().put("code", 1000).put("data", JSONObject().put("hqurl", "https://cdn.test/$id-$type.mp3")).toString()

    @Test
    fun pianoVersionTitlesAreRejectedAcrossFormats() {
        val banned = listOf(
            "江南 林俊杰(钢琴版)",
            "林俊杰 - 江南 (钢琴版)",
            "江南(钢琴版) 原版伴奏",
            "江南 - 林俊杰 钢琴伴奏",
            "江南 纯钢琴曲 林俊杰",
            "江南 林俊杰 钢琴独奏",
            "江南 - JJ Lin (Piano Ver.)",
            "江南 林俊杰 Piano伴奏",
            "江南 piano cover instrumental"
        )
        for (t in banned) {
            assertTrue("应识别为钢琴版: $t", SongMatch.isPianoVersion(t, "江南"))
            assertEquals("钢琴版打分必须直接拒绝: $t", Int.MIN_VALUE, SongMatch.fivesingAccompanimentScore(t, "江南", "林俊杰"))
        }
        assertEquals(-1, SongMatch.accompanimentScore("江南 林俊杰(钢琴版)", "林俊杰", "江南", "林俊杰"))

        // 正常伴奏不误杀；歌名本身含「钢琴」二字时不把歌名误杀
        assertFalse(SongMatch.isPianoVersion("江南 - 林俊杰 原版伴奏", "江南"))
        assertFalse(SongMatch.isPianoVersion("钢琴家 周杰伦 原版伴奏", "钢琴家"))
        assertTrue(SongMatch.fivesingAccompanimentScore("钢琴家 周杰伦 原版伴奏", "钢琴家", "周杰伦") >= 30)
        assertTrue(SongMatch.fivesingAccompanimentScore("江南 - 林俊杰 原版伴奏", "江南", "林俊杰") >= 30)
    }

    @Test
    fun accompanimentSearchSkipsHighScorePianoAndPicksNormalAccompaniment() {
        val resolvedIds = mutableListOf<String>()
        val src = FivesingSource(
            pageLoader = { kw, _ ->
                assertEquals("江南 林俊杰", kw)
                page(
                    listOf(
                        // 满分 100 的钢琴版排在第一，也必须被直接去掉
                        item("piano-top", "江南 林俊杰(钢琴版) 原版伴奏", "bz"),
                        item("piano-2", "江南 林俊杰(钢琴版) 伴奏", "bz"),
                        item("normal-bz", "江南 - 林俊杰 原版伴奏", "bz")
                    )
                )
            },
            urlLoader = { id, type ->
                resolvedIds.add(id)
                okUrl(id, type)
            }
        )
        val t = src.accompaniment(Song("netease", "108914", "江南", "林俊杰"))
        assertNotNull(t)
        assertEquals("normal-bz", t!!.lyricHint?.id)
        assertEquals(listOf("normal-bz"), resolvedIds) // 钢琴版连取链请求都不发出
    }

    @Test
    fun onlyPianoResultsReturnsNullInsteadOfPlayingPiano() {
        var urlCalls = 0
        val src = FivesingSource(
            pageLoader = { _, _ -> page(listOf(item("p1", "江南 林俊杰(钢琴版)", "bz"), item("p2", "江南(钢琴版)", "bz"))) },
            urlLoader = { id, type -> urlCalls++; okUrl(id, type) }
        )
        val t = src.accompaniment(Song("netease", "108914", "江南", "林俊杰"))
        assertNull("只有钢琴版时必须返回 null 让上层回落原曲，不能拿钢琴版当伴奏", t)
        assertEquals(0, urlCalls)
    }
}
