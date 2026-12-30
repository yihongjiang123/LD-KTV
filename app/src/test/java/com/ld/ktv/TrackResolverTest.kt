package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.player.TrackResolver
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.util.Prefs
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TrackResolverTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val song = Song("netease", "fake-1", "优先级测试", "歌手", durationMs = 180_000)

    private class FakeSource(override val id: String) : MusicSource {
        override val label: String = id
        var accompanimentTrack: Track? = null
        var originalTrack: Track? = null
        var lyricResult: Lyric? = null
        var accompCalls = 0
        var originalCalls = 0
        var originalFailFirst = false
        var originalAlwaysNull = false
        var accompSleepMs: Long = 0L

        override fun cookie(): String? = null
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> = emptyList()
        override fun lyric(song: Song): Lyric? = lyricResult
        override fun coverUrl(song: Song): String? = null
        override fun original(song: Song): Track? {
            originalCalls++
            if (originalAlwaysNull || (originalFailFirst && originalCalls == 1)) return null
            return originalTrack
        }
        override fun accompaniment(song: Song): Track? {
            accompCalls++
            if (accompSleepMs > 0L) {
                try { Thread.sleep(accompSleepMs) } catch (_: InterruptedException) { }
            }
            return accompanimentTrack
        }
        override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
        override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(com.ld.ktv.source.QrState.WAITING)
    }

    private lateinit var kgFake: FakeSource
    private lateinit var fiveFake: FakeSource
    private lateinit var neFake: FakeSource

    @Before
    fun setUp() {
        CacheManager.init(context)
        CacheManager.clearAll()
        Prefs.init(context)
        Prefs.setWifiOnlyCache(false)
        Prefs.setCacheLimitMb(500)
        SourceManager.init(context)
        kgFake = FakeSource("kugou")
        fiveFake = FakeSource("fivesing")
        neFake = FakeSource("netease")
        SourceManager.register(kgFake)
        SourceManager.register(fiveFake)
        SourceManager.register(neFake)
    }

    private fun deadUrl(name: String) = "http://127.0.0.1:1/$name.mp3"

    @Test
    fun kugouAccompanimentWinsFirstAndOthersAreNotCalled() {
        kgFake.accompanimentTrack = Track(deadUrl("kg-accomp"), TrackKind.PLATFORM_ACCOMP, sourceId = "kugou")
        fiveFake.accompanimentTrack = Track(deadUrl("five-accomp"), TrackKind.PLATFORM_ACCOMP, sourceId = "fivesing")
        neFake.accompanimentTrack = Track(deadUrl("netease-accomp"), TrackKind.PLATFORM_ACCOMP, sourceId = "netease")
        val outcome = TrackResolver.resolve(context, song, wantAccompaniment = true)
        assertNotNull(outcome)
        assertEquals(TrackKind.PLATFORM_ACCOMP, outcome!!.track.kind)
        assertEquals("kugou", outcome.track.sourceId)
        assertTrue(outcome.track.url.contains("kg-accomp"))
        assertEquals(1, kgFake.accompCalls)
        assertEquals("酷狗命中时靠后平台伴奏完全不调用", 0, fiveFake.accompCalls)
        assertEquals(0, neFake.accompCalls)
    }

    @Test
    fun fiveSingOrNeteaseFallbackRunsInParallelWhenKugouMisses() {
        kgFake.accompanimentTrack = null
        fiveFake.accompanimentTrack = Track(deadUrl("five-accomp"), TrackKind.PLATFORM_ACCOMP, sourceId = "fivesing")
        val out = TrackResolver.resolve(context, song, true)
        assertNotNull(out)
        assertEquals(TrackKind.PLATFORM_ACCOMP, out!!.track.kind)
        assertEquals("fivesing", out.track.sourceId)
        assertEquals(1, kgFake.accompCalls)
        assertEquals(1, fiveFake.accompCalls)

        // 网易云单独命中兜底
        CacheManager.clearAll()
        kgFake.accompCalls = 0
        fiveFake.accompanimentTrack = null
        neFake.accompanimentTrack = Track(deadUrl("ne-accomp"), TrackKind.PLATFORM_ACCOMP, sourceId = "netease")
        val out2 = TrackResolver.resolve(context, song.copy(id = "fake-fb2"), true)
        assertNotNull(out2)
        assertEquals("netease", out2!!.track.sourceId)
    }

    @Test
    fun slowKugouDoesNotBlockFastFallbackSwitchBeyondBudget() {
        // 酷狗模拟卡死 10s：主链硬预算 3s 后必须切到已出结果的兜底源
        kgFake.accompSleepMs = 10_000L
        fiveFake.accompanimentTrack = Track(deadUrl("five-fast"), TrackKind.PLATFORM_ACCOMP, sourceId = "fivesing")
        val t0 = System.currentTimeMillis()
        val out = TrackResolver.resolve(context, song.copy(id = "slow-kg"), true)
        val cost = System.currentTimeMillis() - t0
        assertNotNull(out)
        assertTrue("兜底切换耗时过长 cost=${cost}ms", cost < 4_800L)
        assertTrue("切换应明显早于酷狗自身 10s 卡死", cost < 9_000L)
        println("FAST_FALLBACK_BUDGET_OK costMs=$cost")
    }

    @Test
    fun fallbackRacePicksFasterSourceFirst() {
        // 5sing 慢（2s），网易云快（100ms）：并行竞速应在 1s 左右拿到网易云而不是串行等 5sing
        kgFake.accompanimentTrack = null
        fiveFake.accompSleepMs = 2_000L
        fiveFake.accompanimentTrack = Track(deadUrl("five-slow"), TrackKind.PLATFORM_ACCOMP, sourceId = "fivesing")
        neFake.accompSleepMs = 100L
        neFake.accompanimentTrack = Track(deadUrl("ne-fast"), TrackKind.PLATFORM_ACCOMP, sourceId = "netease")
        val t0 = System.currentTimeMillis()
        val out = TrackResolver.resolve(context, song.copy(id = "race-speed"), true)
        val cost = System.currentTimeMillis() - t0
        assertNotNull(out)
        assertEquals("netease", out!!.track.sourceId)
        assertTrue("并行竞速耗时异常 cost=${cost}ms", cost < 1_800L)
        println("PARALLEL_RACE_SPEED_OK costMs=$cost winner=netease")
    }

    @Test
    fun cachedKugouAudioIsNamespacedAndReusedWithoutNetwork() {
        val legacyFive = CacheManager.audioFile(song, TrackKind.PLATFORM_ACCOMP)
        val bytes = ByteArray(2048) { 0x11 }
        "ID3".toByteArray().copyInto(bytes, 0)
        legacyFive.writeBytes(bytes) // 旧 5sing 缓存存在也不能冒充酷狗缓存
        kgFake.accompanimentTrack = Track(deadUrl("kg-online"), TrackKind.PLATFORM_ACCOMP, sourceId = "kugou")
        val first = TrackResolver.resolve(context, song.copy(id = "cache-ns"), true)
        assertNotNull(first)
        assertEquals(deadUrl("kg-online"), first!!.track.url)

        // 旧命名空间缓存必须作废不复用
        val oldTagFile = CacheManager.audioFile(song.copy(id = "cache-ns"), TrackKind.PLATFORM_ACCOMP, "kugou_v227")
        oldTagFile.writeBytes(bytes)
        // 写入新版按歌曲版本隔离的酷狗专属缓存后离线命中
        val oldV229Tag = "kugou_v229_" + com.ld.ktv.source.VersionMatch.versionCacheKey(song)
        CacheManager.audioFile(song.copy(id = "cache-ns"), TrackKind.PLATFORM_ACCOMP, oldV229Tag).apply {
            parentFile?.mkdirs(); writeBytes(bytes)
        }
        val newTag = "kugou_${com.ld.ktv.player.TrackResolver.ACCOMP_CACHE_NS}_" + com.ld.ktv.source.VersionMatch.versionCacheKey(song)
        val kgFile = CacheManager.audioFile(song.copy(id = "cache-ns"), TrackKind.PLATFORM_ACCOMP, newTag)
        kgFile.parentFile?.mkdirs()
        kgFile.writeBytes(bytes)
        val kgCallsBefore = kgFake.accompCalls
        val second = TrackResolver.resolve(context, song.copy(id = "cache-ns"), true)
        assertEquals(kgFile.absolutePath, second!!.track.url)
        assertEquals("kugou", second.track.sourceId)
        assertEquals(kgCallsBefore, kgFake.accompCalls)
    }

    @Test
    fun fallsBackToOriginalWhenAllAccompanimentSourcesMiss() {
        kgFake.originalTrack = null
        neFake.originalTrack = Track(deadUrl("orig"), TrackKind.ORIGINAL, sourceId = "netease")
        val out = TrackResolver.resolve(context, song.copy(id = "all-miss"), true)
        assertNotNull(out)
        assertEquals(TrackKind.ORIGINAL, out!!.track.kind)
        assertFalse(out.accompaniment)
        assertTrue(out.note.contains("暂无平台伴奏"))
    }

    @Test
    fun returnsNullWhenNeitherFallbackNorSourceOriginalPlayable() {
        kgFake.originalTrack = null
        assertNull(TrackResolver.resolve(context, song, true))
        assertNull(TrackResolver.resolve(context, song, false))
    }

    @Test
    fun originalOnlyModeNeverFakesAccompaniment() {
        fiveFake.accompanimentTrack = Track(deadUrl("accomp"), TrackKind.PLATFORM_ACCOMP)
        neFake.originalTrack = Track(deadUrl("orig"), TrackKind.ORIGINAL, sourceId = "netease")
        val out = TrackResolver.resolve(context, song, false)
        assertEquals(TrackKind.ORIGINAL, out!!.track.kind)
        assertFalse(out.accompaniment)
        assertEquals(0, fiveFake.accompCalls)
        assertEquals(0, kgFake.accompCalls)
    }

    @Test
    fun lrcSerializationRoundTripsThroughParser() {
        val lyric = Lyric(listOf(com.ld.ktv.source.LyricLine(1_500, "第一句"), com.ld.ktv.source.LyricLine(62_250, "第二句")))
        val parsed = com.ld.ktv.source.LrcParser.parse(TrackResolver.toLrc(lyric))
        assertEquals(2, parsed.lines.size)
        assertEquals(1_500L, parsed.lines[0].timeMs)
        assertEquals("第二句", parsed.lines[1].text)
    }

    @Test
    fun originalRetryOnceThenSucceedAndCapAtTwoAttempts() {
        val out = Track(originalTrackUrl(), TrackKind.ORIGINAL, sourceId = "netease")
        neFake.originalTrack = out
        neFake.originalFailFirst = true
        val r1 = TrackResolver.resolve(context, song.copy(id = "orig-r1"), false)
        assertNotNull(r1)
        assertEquals(2, neFake.originalCalls)

        neFake.originalCalls = 0
        neFake.originalAlwaysNull = true
        val r2 = TrackResolver.resolve(context, song.copy(id = "orig-r2"), false)
        assertNull(r2)
        assertEquals(2, neFake.originalCalls)
    }

    private fun originalTrackUrl() = "https://example.test/original.mp3"
}
