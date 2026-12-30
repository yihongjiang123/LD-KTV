package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.data.Song
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.source.TrackKind
import com.ld.ktv.source.Track
import com.ld.ktv.player.TrackResolver
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.MusicSource
import com.ld.ktv.util.Prefs
import com.ld.ktv.source.SongMatch
import com.ld.ktv.source.SourceManager
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SongSwitchAnd5Sing2220Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class FakeSrc(override val id: String) : MusicSource {
        override val label: String = id
        var originalTrack: Track? = null
        var originalCalls = 0
        override fun cookie(): String? = null
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> = emptyList()
        override fun lyric(song: Song): Lyric? = null
        override fun coverUrl(song: Song): String? = null
        override fun original(song: Song): Track? { originalCalls++; return originalTrack }
        override fun accompaniment(song: Song): Track? = null
        override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
        override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(com.ld.ktv.source.QrState.WAITING)
    }

    @Before
    fun setUp() {
        SourceManager.init(context)
    }

    @Test
    fun fivesingExactNameRejectsSubstringSongsLikeZhai() {
        assertEquals(Int.MIN_VALUE, SongMatch.fivesingExactAccompanimentScore("电子琴伴奏《摘石榴》", "代兵", "摘", "某歌手"))
        assertEquals(Int.MIN_VALUE, SongMatch.fivesingExactAccompanimentScore("民间小调 摘石榴", "戈帅", "摘", "某歌手"))
        assertEquals(Int.MIN_VALUE, SongMatch.fivesingExactAccompanimentScore("摘下满天星", "某歌手", "摘", "某歌手"))
        assertTrue(SongMatch.fivesingExactAccompanimentScore("摘 (原版伴奏)", "某歌手", "摘", "某歌手") > 0)
    }

    @Test
    fun fivesingRequiresSingerMatchAndPrioritizesYuanban() {
        assertTrue(SongMatch.fivesingExactAccompanimentScore("张杰 - 月亮之上 (伴奏)", "张杰", "月亮之上", "张杰") > 0)
        assertEquals(Int.MIN_VALUE, SongMatch.fivesingExactAccompanimentScore("月亮之上 (伴奏)", "凤凰传奇", "月亮之上", "张杰"))
        // originSinger 为引流字样且标题未带目标歌手时拒选；标题明确「歌名+歌手」时 originSinger 填错也不影响
        assertEquals(Int.MIN_VALUE, SongMatch.fivesingExactAccompanimentScore("月亮之上Live 伴奏 时光音乐会", "听伴奏点进来", "月亮之上", "张杰"))
        assertTrue(SongMatch.fivesingExactAccompanimentScore("张杰 - 月亮之上 (原版伴奏)", "完全错误原唱", "月亮之上", "张杰") > 0)
        val yuan = SongMatch.fivesingExactAccompanimentScore("月亮之上 张杰 原版伴奏", "张杰", "月亮之上", "张杰")
        val hq = SongMatch.fivesingExactAccompanimentScore("月亮之上 张杰 高音质伴奏", "张杰", "月亮之上", "张杰")
        val plain = SongMatch.fivesingExactAccompanimentScore("张杰 - 月亮之上 (纯伴奏)", "张杰", "月亮之上", "张杰")
        assertTrue("原版伴奏 > 高音质 > 普通伴奏 yuan=$yuan hq=$hq plain=$plain", yuan > hq && hq > plain)
        assertTrue("歌名+歌手 必须高于纯歌名", plain > SongMatch.fivesingExactAccompanimentScore("月亮之上 (伴奏)", "", "月亮之上", "张杰"))
    }

    @Test
    fun originalModeUsesKugouFirstWithoutCallingOtherSourceWhenKugouHits() {
        CacheManager.init(context)
        CacheManager.clearAll()
        Prefs.init(context)
        val kg = FakeSrc("kugou")
        val ne = FakeSrc("netease")
        kg.originalTrack = Track("https://example.test/kg_orig.mp3", TrackKind.ORIGINAL, sourceId = "kugou")
        ne.originalTrack = Track("https://example.test/ne_orig.mp3", TrackKind.ORIGINAL, sourceId = "netease")
        SourceManager.register(kg)
        SourceManager.register(ne)

        val out = TrackResolver.resolve(context, Song("netease", "sw-orig-1", "测试原曲", "歌手"), false)
        assertNotNull(out)
        assertFalse(out!!.accompaniment)
        assertEquals("https://example.test/kg_orig.mp3", out.track.url)
        assertEquals("kugou", out.track.sourceId)
        assertEquals("酷狗原曲", out.note)
        assertEquals("酷狗原曲已命中时不应再请求当前源原曲", 0, ne.originalCalls)
    }
}
