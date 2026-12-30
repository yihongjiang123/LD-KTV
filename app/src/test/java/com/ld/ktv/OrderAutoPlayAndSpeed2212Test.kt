package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.player.TrackResolver
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.source.QrState
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.source.Lyric
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OrderAutoPlayAndSpeed2212Test {

    private lateinit var context: Context
    private var savedLauncher: ((Song) -> Unit)? = null

    private class HostRecorder : PlaybackHub.Host {
        val played = ArrayList<String>()
        override fun hostPlay(song: Song, accompaniment: Boolean) { played.add(song.id) }
        override fun hostPause() {}
        override fun hostResume() {}
        override fun hostAccompaniment(enabled: Boolean) {}
        override fun hostVolume(value: Int) {}
        override fun hostKey(value: Int) {}
        override fun hostRetry() {}
        override fun hostRestart() {}
        override fun hostExit() {}
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PlaybackHub.reset()
        savedLauncher = PlaybackHub.launcher
        PlaybackHub.launcher = null
        CacheManager.init(context)
        com.ld.ktv.util.Prefs.init(context)
        com.ld.ktv.util.Prefs.setWifiOnlyCache(false)
        com.ld.ktv.util.Prefs.setCacheLimitMb(500)
    }

    @After
    fun tearDown() {
        PlaybackHub.reset()
        PlaybackHub.launcher = savedLauncher
        SourceManager.register(com.ld.ktv.source.KugouSource())
        SourceManager.register(com.ld.ktv.source.NeteaseSource())
    }

    private fun s(id: String, name: String = "歌$id") = Song("kugou", id, name, "歌手", durationMs = 200_000L)

    @Test
    fun webOrderAutoPlaysWhenIdleAndQueuesWithoutCuttingWhilePlaying() {
        val host = HostRecorder()
        PlaybackHub.host = host

        val r1 = PlaybackHub.orderFromWeb(s("a"))
        assertTrue(r1.added && r1.autoPlayed)
        assertEquals(listOf("a"), host.played)
        assertEquals(0, PlaybackHub.queueSize())

        // 播放页汇报正在演唱后，再点第二首进入队列排队，不打断当前演唱
        PlaybackHub.report(song = s("a"), phase = PlaybackHub.Phase.READY, playing = true)
        val r2 = PlaybackHub.orderFromWeb(s("b"))
        assertTrue(r2.added)
        assertFalse(r2.autoPlayed)
        assertEquals(listOf("a"), host.played)
        assertEquals(1, PlaybackHub.queueSize())

        // 重复点正在唱的歌或已排队的歌都拒绝
        assertFalse(PlaybackHub.orderFromWeb(s("a")).added)
        assertFalse(PlaybackHub.orderFromWeb(s("b")).added)

        // 本首暂停后再点新歌，自动播放接管
        PlaybackHub.report(phase = PlaybackHub.Phase.READY, playing = false)
        val r3 = PlaybackHub.orderFromWeb(s("c"))
        assertTrue(r3.autoPlayed)
        assertEquals("b", host.played.last())
    }

    @Test
    fun webOrderLaunchesPlayerWhenNoHostAndDoesNotInterruptDuringStartupGrace() {
        val launched = ArrayList<String>()
        PlaybackHub.launcher = { launched.add(it.id) }
        val r1 = PlaybackHub.orderFromWeb(s("x1"))
        assertTrue(r1.autoPlayed)
        val r2 = PlaybackHub.orderFromWeb(s("x2"))
        assertFalse("拉起后 6 秒宽限期内连点不抢切", r2.autoPlayed)
        assertEquals(1, PlaybackHub.queueSnapshot().size)

        // 模拟加载卡死超过 10 秒：下一首点歌允许救场切走
        val f = PlaybackHub::class.java.getDeclaredField("loadingSinceMs")
        f.isAccessible = true
        f.setLong(PlaybackHub, System.currentTimeMillis() - 12_000L)
        PlaybackHub.report(phase = PlaybackHub.Phase.LOADING)
        f.setLong(PlaybackHub, System.currentTimeMillis() - 12_000L)
        val r3 = PlaybackHub.orderFromWeb(s("x3"))
        assertTrue("卡死超 10 秒后点新歌应自动救场播放", r3.autoPlayed)
        assertTrue(PlaybackHub.state.song?.id == "x2" || PlaybackHub.state.song?.id == "x3")
    }

    @Test
    fun webPageHidesHistoryAfterSearchAndClosesMixerOnBlankWithNoInsetShorthand() {
        val html = context.assets.open("web/index.html").bufferedReader().use { it.readText() }
        assertTrue(html.contains("id=\"histSection\""))
        assertTrue(html.contains("byId('histSection').style.display = 'none';"))
        assertTrue(html.contains("byId('histSection').style.display = 'block';"))
        assertFalse("CSS 不应再用兼容差的 inset:0 简写", html.contains("inset:0"))
        assertTrue(html.contains("document.addEventListener('click'"))
        assertTrue(html.contains("r.autoPlayed"))
    }

    @Test
    fun directHttpUsesIndependentDispatcherSoMetaTrafficCannotStarveAccompaniment() {
        val dd = Http.directDispatcherForTest()
        assertTrue(dd.maxRequests >= 8)
        assertTrue(dd.maxRequestsPerHost >= 4)
    }

    private class HangSource(override val id: String, private val hangOnOriginal: Boolean) : MusicSource {
        override val label: String = id
        val finishedLatch = CountDownLatch(1)
        @Volatile var startedAt = 0L
        override fun cookie(): String? = null
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> = emptyList()
        override fun lyric(song: Song): Lyric? = null
        override fun coverUrl(song: Song): String? = null
        override fun original(song: Song): Track? {
            if (!hangOnOriginal) return null
            startedAt = System.currentTimeMillis()
            // 模拟完全无视中断的挂死网络调用（顽固 Socket 阻塞），验证外层硬预算依然按时脱身
            val end = System.currentTimeMillis() + 15_000L
            while (System.currentTimeMillis() < end) {
                try { Thread.sleep(200L) } catch (_: InterruptedException) { }
            }
            finishedLatch.countDown()
            return null
        }
        override fun accompaniment(song: Song): Track? = null
        override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
        override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(QrState.WAITING)
    }

    @Test
    fun originalModeHardBudgetReturnsEvenWhenInnerCallIgnoresInterruption() {
        SourceManager.init(context)
        val hang = HangSource("netease", hangOnOriginal = true)
        SourceManager.register(hang)
        val t0 = System.currentTimeMillis()
        val out = TrackResolver.resolve(context, Song("netease", "hang-orig-1", "测试歌", "歌手"), false)
        val cost = System.currentTimeMillis() - t0
        assertEquals(null, out)
        assertTrue("原曲卡死 15s 时外层 5s 硬预算未生效 cost=${cost}ms", cost in 4_800L until 6_800L)
    }

    @Test
    fun kugouCancelledRequestsNeverPoisonSearchCooldown() {
        var calls = 0
        val kg = com.ld.ktv.source.KugouSource { _, _ ->
            calls++
            throw java.io.InterruptedIOException("Canceled")
        }
        runCatching { kg.search("泡沫", 10) }
        val afterFirst = calls
        assertTrue(afterFirst > 0)
        // 第二次搜索必须仍然实际发出 HTTP 请求（若误触 20s 冷却，searchRaw 会 0 请求直接返回空）
        runCatching { kg.search("泡沫", 10) }
        assertTrue("取消请求误触发了酷狗搜索冷却", calls > afterFirst)
    }

    @Test
    fun completenessEligibilityMatches2211Baseline() {
        // 恢复 2.2.11 准入门槛：10 行碎片拒绝；正常完整词与 Live 短尾版放行；尾句残缺在选词阶段比较替换
        val fragment = (0 until 10).map { com.ld.ktv.source.LyricLine(10_000L + it * 3_000L, "第${it}句", 12_000L + it * 3_000L) }
        assertFalse(com.ld.ktv.source.LrcParser.isCompleteForAudio(fragment, 263_000L))
        val liveEdit = (0 until 26).map {
            val st = 17_872L + it * 5_000L
            com.ld.ktv.source.LyricLine(st, "第${it}句", st + 3_000L)
        }
        assertTrue(com.ld.ktv.source.LrcParser.isCompleteForAudio(liveEdit, 180_000L))
        val full = (0 until 34).map {
            val st = 20_000L + it * 8_000L
            com.ld.ktv.source.LyricLine(st, "第${it}句", st + 4_000L)
        }
        assertTrue(com.ld.ktv.source.LrcParser.isCompleteForAudio(full, 313_000L))
    }

    @Test
    fun lyricScopeIsKeyedBySpecificAccompanimentLike2211() {
        val act = org.robolectric.Robolectric.buildActivity(com.ld.ktv.ui.PlayerActivity::class.java).get()
        val m = com.ld.ktv.ui.PlayerActivity::class.java.getDeclaredMethod(
            "lyricScopeFor", Song::class.java, com.ld.ktv.source.Track::class.java, String::class.java, Long::class.javaPrimitiveType
        )
        m.isAccessible = true
        val target = Song("kugou", "h123", "我怀念的", "孙燕姿", album = "逆光", durationMs = 289_000L)
        val t1 = com.ld.ktv.source.Track(
            "https://cdn1/a.m4s", TrackKind.PLATFORM_ACCOMP, sourceId = "bilibili",
            lyricHint = Song("bilibili", "BV111", "我怀念的", "孙燕姿", durationMs = 290_000L)
        )
        val t2 = com.ld.ktv.source.Track(
            "https://cdn2/b.m4s", TrackKind.PLATFORM_ACCOMP, sourceId = "fivesing",
            lyricHint = Song("fivesing", "6789", "我怀念的伴奏", "孙燕姿", durationMs = 270_000L)
        )
        val s1 = m.invoke(act, target, t1, "bilibili", 290_000L) as String
        val s2 = m.invoke(act, target, t2, "fivesing", 270_000L) as String
        assertTrue(s1.startsWith("v2230_ac_"))
        assertTrue(s2.startsWith("v2230_ac_"))
        assertTrue("不同伴奏必须按各自 ID 隔离歌词缓存（恢复 2.2.11），防止换伴奏后套用旧时间轴", s1 != s2)
        assertEquals("同一伴奏重复点唱应命中同一精确缓存", s1, m.invoke(act, target, t1, "bilibili", 290_000L) as String)
    }
}
