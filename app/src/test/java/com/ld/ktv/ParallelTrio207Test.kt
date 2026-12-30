package com.ld.ktv

import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.net.Async
import com.ld.ktv.net.Http
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.player.MVResolver
import com.ld.ktv.ui.PlayerActivity
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.source.QrState
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.util.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 2.0.7 歌词、MV、伴奏三路同启同屏回归。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class ParallelTrio207Test {

    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val controllers = mutableListOf<org.robolectric.android.controller.ActivityController<PlayerActivity>>()
    private lateinit var wav: File

    @Before
    fun setUp() {
        Prefs.init(context)
        CacheManager.init(context)
        CacheManager.clearAll()
        SourceManager.init(context)
        PlaybackHub.reset()
        Async.directForTest = false
        MVResolver.clearMvCache()
        wav = File(context.cacheDir, "trio207_${System.nanoTime()}.wav").apply {
            writeBytes(ByteArray(4096) { i -> (i % 120).toByte() })
        }
    }

    @After
    fun tearDown() {
        controllers.forEach { runCatching { it.pause()?.stop()?.destroy() } }
        controllers.clear()
        Async.cancelAll()
        SourceManager.init(context)
        PlaybackHub.reset()
        Async.directForTest = false
        MVResolver.searchLoaderForTest = null
        MVResolver.clearMvCache()
        wav.delete()
    }

    @Test
    fun asyncPoolRunsTrackLyricMvThreeGroupsAtTheSameTime() {
        val allStarted = CountDownLatch(3)
        val release = CountDownLatch(1)
        val groups = listOf("track", "lyric", "mv")
        groups.forEach { g ->
            Async.runInGroup(g, {
                allStarted.countDown()
                release.await(3, TimeUnit.SECONDS)
                1
            }) {}
        }
        try {
            assertTrue("伴奏/歌词/MV 三路后台任务必须同时开跑，不能因 2 线程池互排", allStarted.await(1_500, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            groups.forEach { Async.cancelGroup(it) }
        }
    }

    @Test
    fun rangeProbeDoesNotStealMetadataPermitsFromLyricAndTrack() {
        val ss = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        val slowIn = CountDownLatch(2)
        val running = AtomicBoolean(true)
        val acceptThread = Thread {
            while (running.get()) {
                val sock = try { ss.accept() } catch (_: Throwable) { break }
                Thread {
                    runCatching {
                        sock.soTimeout = 4_000
                        val reader = java.io.BufferedReader(java.io.InputStreamReader(sock.getInputStream()))
                        val reqLine = reader.readLine() ?: return@runCatching
                        var line: String?
                        do { line = reader.readLine() } while (line != null && line.isNotEmpty())
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        if (path.startsWith("/slow")) {
                            slowIn.countDown()
                            Thread.sleep(1_200L)
                            val out = sock.getOutputStream()
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                            out.flush()
                        } else {
                            val body = ByteArray(64) { 1 }
                            val out = sock.getOutputStream()
                            out.write("HTTP/1.1 206 Partial Content\r\nContent-Length: 64\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(body)
                            out.flush()
                        }
                    }
                    runCatching { sock.close() }
                }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; start() }

        val port = ss.localPort
        repeat(2) {
            Thread {
                runCatching { Http.get("http://127.0.0.1:$port/slow", emptyMap(), 2_000, 4_000) }
            }.apply { isDaemon = true }.start()
        }
        try {
            assertTrue("两路慢元数据请求应已占满 metaPermits", slowIn.await(2, TimeUnit.SECONDS))
            Thread.sleep(150L)
            assertEquals("元数据闸门上限保持 2 不变", 2, Http.maxMetaInFlight())
            val t0 = System.currentTimeMillis()
            val ok = Http.probeMedia("http://127.0.0.1:$port/range", timeoutMs = 1_500)
            val cost = System.currentTimeMillis() - t0
            assertTrue("metaPermits 被占满时，视频 Range 探针也应独立放行", ok)
            assertTrue("探针不应排队等待元数据 permit（耗时 ${cost}ms）", cost < 1_000L)
        } finally {
            running.set(false)
            runCatching { ss.close() }
        }
    }

    @Test
    fun lyricSearchRunsWhileAccompanimentStillResolvingAndLyricsViewStaysVisible() {
        val accompEntered = CountDownLatch(1)
        val accompGate = CountDownLatch(1)
        val neSearchStarted = CountDownLatch(1)
        val cand = Song("netease", "101", "并行测试", "歌手", durationMs = 200_000L)
        val matchedLrc = Lyric(listOf(LyricLine(12_000L, "第一句"), LyricLine(16_000L, "第二句")))

        val five = object : MusicSource {
            override val id = "fivesing"
            override val label = "fivesing"
            override fun cookie(): String? = null
            override fun nickname(): String? = null
            override fun saveCookieAndVerify(cookie: String): String? = null
            override fun clearLogin() = Unit
            override fun search(keyword: String, limit: Int): List<Song> = emptyList()
            override fun lyric(song: Song): Lyric? = null
            override fun coverUrl(song: Song): String? = null
            override fun original(song: Song): Track = Track(wav.absolutePath, TrackKind.ORIGINAL, localFile = wav, sourceId = id)
            override fun accompaniment(song: Song): Track {
                accompEntered.countDown()
                try { accompGate.await(3, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
                return Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, sourceId = id)
            }
            override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
            override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(QrState.WAITING)
        }
        val ne = object : MusicSource {
            override val id = "netease"
            override val label = "netease"
            override fun cookie(): String? = null
            override fun nickname(): String? = null
            override fun saveCookieAndVerify(cookie: String): String? = null
            override fun clearLogin() = Unit
            override fun search(keyword: String, limit: Int): List<Song> {
                neSearchStarted.countDown()
                return listOf(cand)
            }
            override fun lyric(song: Song): Lyric? = matchedLrc
            override fun coverUrl(song: Song): String? = null
            override fun original(song: Song): Track = Track(wav.absolutePath, TrackKind.ORIGINAL, localFile = wav, sourceId = id)
            // 网易云伴奏优先未命中后立即转 5sing，使 5sing 阻塞桩仍能检验「伴奏解析中歌词并行」
            override fun accompaniment(song: Song): Track? = null
            override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
            override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(QrState.WAITING)
        }
        SourceManager.register(five)
        SourceManager.register(ne)
        // 禁用 MV 网络搜索，走内置背景不占用测试线程
        MVResolver.searchLoaderForTest = { null }

        try {
            val song = Song("fivesing", "fs-p1", "并行测试", "歌手", durationMs = 200_000L)
            val c = Robolectric.buildActivity(
                PlayerActivity::class.java,
                PlayerActivity.intentOf(context, song)
            ).setup()
            controllers.add(c)
            val activity = c.get()

            assertTrue("伴奏解析应已进入阻塞", accompEntered.await(1_500, TimeUnit.MILLISECONDS))
            assertTrue(
                "伴奏仍在解析时，歌词搜索必须已经并行启动（旧逻辑要等伴奏完才找词）",
                neSearchStarted.await(2_000, TimeUnit.MILLISECONDS)
            )
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.lyricsView).visibility)
        } finally {
            accompGate.countDown()
        }
    }
}
