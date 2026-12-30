package com.ld.ktv

import android.content.Context
import android.graphics.Bitmap
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonArray
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.net.Async
import com.ld.ktv.net.Http
import com.ld.ktv.player.LyricsFlow
import com.ld.ktv.player.LyricsView
import com.ld.ktv.player.MVResolver
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.source.QrState
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.ui.PlayerActivity
import com.ld.ktv.util.DiagLog
import com.ld.ktv.util.ImageLoader
import com.ld.ktv.util.MemoryMonitor
import com.ld.ktv.util.Prefs
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class LowMemRuntimeTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private var httpServer: ServerSocket? = null

    private class FakeSource(override val id: String) : MusicSource {
        override val label = id
        var accomp: Track? = null
        var orig: Track? = null
        var lyricOut: Lyric? = Lyric(listOf(LyricLine(1_000, "第一句"), LyricLine(5_000, "第二句")))
        var accompCalls = 0
        val accompCounter = AtomicInteger(0)
        var accompDelayMs: Long = 0L
        override fun cookie(): String? = null
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> = emptyList()
        override fun lyric(song: Song): Lyric? = lyricOut
        override fun coverUrl(song: Song): String? = null
        override fun original(song: Song): Track? = orig
        override fun accompaniment(song: Song): Track? {
            accompCalls++
            accompCounter.incrementAndGet()
            if (accompDelayMs > 0) Thread.sleep(accompDelayMs)
            return accomp
        }
        override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
        override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(QrState.WAITING)
    }

    @Before
    fun setUp() {
        Prefs.init(context)
        CacheManager.init(context)
        CacheManager.clearAll()
        SourceManager.init(context)
        DiagLog.init(context)
        MVResolver.clearMvCache()
        Async.directForTest = false
    }

    @After
    fun tearDown() {
        MVResolver.searchLoaderForTest = null
        MVResolver.playUrlLoaderForTest = null
        MVResolver.probeLoaderForTest = null
        Async.directForTest = false
        runCatching { httpServer?.close() }
    }

    @Test
    fun imageCacheIsByteBoundedAndMemoryCleanupCancelsBackgroundTasks() {
        assertTrue(ImageLoader.maxCacheBytesForTest() <= 4 * 1024 * 1024)
        val bmp = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        assertTrue(bmp.byteCount > 0)
        bmp.recycle()

        val bgStarted = java.util.concurrent.CountDownLatch(1)
        val h = Async.runInGroup("background", {
            bgStarted.countDown()
            try { Thread.sleep(10_000) } catch (_: InterruptedException) { }
            1
        }) {}
        assertTrue(bgStarted.await(2, TimeUnit.SECONDS))
        assertTrue(Async.activeTaskCount() >= 1)
        MemoryMonitor.triggerCleanup("unitTestLowMem", critical = false)
        Thread.sleep(150)
        assertTrue(h.cancelled)
        assertTrue(DiagLog.snapshotLines().any { it.contains("MEM_CLEANUP") })

        val snap = MemoryMonitor.Snapshot(30, 400, false, 10, 128, 20, 90)
        assertTrue(MemoryMonitor.isLow(snap))
        val okSnap = MemoryMonitor.Snapshot(220, 400, false, 30, 128, 10, 80)
        assertFalse(MemoryMonitor.isLow(okSnap))
    }

    @Test
    fun metadataNetworkGateNeverExceedsTwoConcurrentRequestsAndTasksCancelCalls() {
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val server = ServerSocket(0)
        httpServer = server
        val pool = Executors.newCachedThreadPool()
        val acceptThread = Thread {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                pool.execute {
                    val now = active.incrementAndGet()
                    maxActive.updateAndGet { m -> maxOf(m, now) }
                    try {
                        val input = client.getInputStream().bufferedReader()
                        input.readLine()
                        while (true) { if (input.readLine().isNullOrEmpty()) break }
                        Thread.sleep(350)
                        val body = "{\"ok\":1}"
                        val out = client.getOutputStream()
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n").toByteArray())
                        out.write(body.toByteArray()); out.flush()
                    } catch (_: Throwable) {
                    } finally {
                        active.decrementAndGet()
                        runCatching { client.close() }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val url = "http://127.0.0.1:${server.localPort}/json"
        val threads = (1..8).map {
            Thread { runCatching { Http.get(url, emptyMap(), 2_000, 3_000) } }
        }
        val start = System.nanoTime()
        threads.forEach { it.start() }
        threads.forEach { it.join(10_000) }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("最大并发元数据请求应<=2，实际 $maxActive", maxActive.get() <= 2)
        assertTrue("应真实并发到2路，实际 $maxActive", maxActive.get() == 2)
        println("HTTP_GATE_METRICS threads=8 maxConcurrent=${maxActive.get()} elapsedMs=$elapsedMs gateMax=${Http.maxMetaInFlight()}")

        // 任务取消时 OkHttp Call 被 cancel，不回调旧结果
        val calledBack = AtomicInteger(0)
        val h = Async.runInGroup("lyric", {
            Http.get(url + "?slow=1", emptyMap(), 4_000, 4_000)
            1
        }) { calledBack.incrementAndGet() }
        Thread.sleep(120)
        h.cancel()
        Thread.sleep(700)
        assertEquals("取消的旧任务不得回调 UI", 0, calledBack.get())
        assertTrue(h.cancelled)
    }

    private fun localWav(): File {
        val pcm = ByteArray(44 + 8_000)
        "RIFF".toByteArray().copyInto(pcm, 0)
        java.nio.ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            putInt(36 + 8_000, 4)
        }
        "WAVEfmt ".toByteArray().copyInto(pcm, 8)
        "data".toByteArray().copyInto(pcm, 36)
        java.nio.ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            position(16); putInt(16); putShort(1); putShort(1); putInt(8_000); putInt(16_000); putShort(2); putShort(16)
            position(40); putInt(8_000)
        }
        val f = File(context.cacheDir, "lowmem_test_${System.nanoTime()}.wav")
        f.writeBytes(pcm)
        return f
    }

    @Test
    fun repeatedPlayerActivityCreateDestroyLeavesNoTaskOrManifestLeak() {
        val wav = localWav()
        val five = FakeSource("fivesing").apply {
            accomp = Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, sourceId = "fivesing")
            orig = Track(wav.absolutePath, TrackKind.ORIGINAL, localFile = wav, sourceId = "fivesing")
        }
        SourceManager.register(five)
        fun oneCycle(idx: Int) {
            val song = Song("netease", "life-$idx", "生命周期$idx", "歌手")
            val controller = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intentOf(context, song)).setup()
            val activity = controller.get()
            assertTrue(activity.videoPlayerCountForTest() <= 1)
            controller.pause().stop().destroy()
            assertEquals(0, activity.videoPlayerCountForTest())
        }
        // 先跑 1 次预热 LanWeb 扫码服务器单例和连接池，再测连续 20 次是否存在随次数线性增长的泄漏
        oneCycle(0)
        Thread.sleep(300)
        val namesBefore = Thread.getAllStackTraces().keys.map { it.name }.toSet()
        val threadsBefore = Thread.activeCount()
        val rt = Runtime.getRuntime()
        val beforeMem = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        println("ACTIVITY_LEAK_BEFORE threads=$threadsBefore javaMb=$beforeMem ${DiagLog.memorySummary(context)}")

        repeat(20) { i -> oneCycle(i + 1) }
        Thread.sleep(600)
        val afterThreadObjs = Thread.getAllStackTraces().keys
        val threadsAfter = Thread.activeCount()
        val addedNames = afterThreadObjs.map { it.name }.filter { it !in namesBefore }.distinct()
        val afterMem = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        val orphanMpd = context.cacheDir.listFiles()?.count { it.name.startsWith("mv_fixed_") } ?: 0
        println("ACTIVITY_LEAK_AFTER threads=$threadsAfter javaMb=$afterMem orphanMpd=$orphanMpd activeAsync=${Async.activeTaskCount()} addedThreadNames=$addedNames ${DiagLog.memorySummary(context)}")
        assertTrue("Activity 反复创建销毁后线程增长异常: $threadsBefore -> $threadsAfter", threadsAfter - threadsBefore <= 8)
        assertEquals(0, orphanMpd)
        assertTrue(Async.activeTaskCount() <= 2)
        wav.delete()
    }

    @Test
    fun hubDoubleDispatchCoalescedAnd400MbJavaHeapPressureDetected() {
        assertTrue(MemoryMonitor.isLow(MemoryMonitor.Snapshot(90, 400, false, 100, 128, 20, 150)))
        assertFalse(MemoryMonitor.isLow(MemoryMonitor.Snapshot(90, 400, false, 60, 128, 20, 120)))

        com.ld.ktv.play.PlaybackHub.reset()
        val wav = localWav()
        val five = FakeSource("fivesing").apply {
            accompDelayMs = 300L
            accomp = Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, sourceId = "fivesing")
            orig = Track(wav.absolutePath, TrackKind.ORIGINAL, localFile = wav, sourceId = "fivesing")
        }
        SourceManager.register(five)
        SourceManager.register(FakeSource("netease").apply {
            orig = Track(wav.absolutePath, TrackKind.ORIGINAL, localFile = wav, sourceId = "netease")
        })
        val song1 = Song("netease", "hub-1", "中枢第一首", "歌手")
        val song2 = Song("netease", "hub-2", "中枢第二首", "歌手")
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intentOf(context, song1)).setup()
        val activity = controller.get()
        Thread.sleep(500) // 等首曲解析完成
        val baseCount = five.accompCounter.get()

        // 一次 PlaybackHub.playNow 内部既 reportLoading 通知 switchSong，又调用 hostPlay，只能真正解析一次
        activity.runOnUiThread { com.ld.ktv.play.PlaybackHub.playNow(song2) }
        Thread.sleep(750)
        assertEquals("playNow 双路径只能触发 1 次 5sing 解析，实际新增 ${five.accompCounter.get() - baseCount}",
            baseCount + 1, five.accompCounter.get())

        // 一次 setAccompaniment 同样 publish + hostAccompaniment 双路径，只允许 1 次解析
        activity.runOnUiThread { com.ld.ktv.play.PlaybackHub.setAccompaniment(false) }
        Thread.sleep(500)
        val beforeTrue = five.accompCounter.get()
        activity.runOnUiThread { com.ld.ktv.play.PlaybackHub.setAccompaniment(true) }
        Thread.sleep(750)
        assertEquals("setAccompaniment(true) 双路径只能触发 1 次 5sing 解析", beforeTrue + 1, five.accompCounter.get())

        controller.pause().stop().destroy()
        com.ld.ktv.play.PlaybackHub.reset()
        wav.delete()
    }

    @Test
    fun cacheIdentityDirtyLyricPartFilesAndProtectedTrim() {
        val a = Song("netease", "n1", "唯一", "G.E.M.")
        val b = Song("fivesing", "f2", "唯一", "邓紫棋")
        assertEquals(CacheManager.lyricFile(a).absolutePath, CacheManager.lyricFile(b).absolutePath)
        assertEquals(CacheManager.audioFile(a, TrackKind.PLATFORM_ACCOMP).absolutePath,
            CacheManager.audioFile(b, TrackKind.PLATFORM_ACCOMP).absolutePath)

        CacheManager.writeLyric(a, "[00:00.00]词:曲声明\n[00:01.00]月光[照]进来\n[00:02.00]干净演唱句")
        val parsed = com.ld.ktv.source.LrcParser.parse(CacheManager.readLyric(a))
        assertEquals(listOf("干净演唱句"), parsed.lines.map { it.text })

        val protected = CacheManager.audioFile(Song("netease", "p1", "受保护", "歌手"), TrackKind.ORIGINAL)
        val rand = java.io.RandomAccessFile(protected, "rw")
        rand.setLength(20L * 1024 * 1024); rand.close()
        protected.setLastModified(System.currentTimeMillis() - 999_000_000L)
        CacheManager.protectFile(protected)

        val recentPart = java.io.File(protected.parentFile, "inflight.mp3.part")
        recentPart.writeBytes(ByteArray(1024))
        recentPart.setLastModified(System.currentTimeMillis() - 10_000L)
        val orphanPart = java.io.File(protected.parentFile, "dead-orphan.mp3.part")
        orphanPart.writeBytes(ByteArray(1024))
        orphanPart.setLastModified(System.currentTimeMillis() - 11 * 60_000L)

        Prefs.setCacheLimitMb(100)
        val files = (1..4).map { i ->
            val f = CacheManager.audioFile(Song("netease", "big$i", "大$i", "歌手"), TrackKind.ORIGINAL)
            val r = java.io.RandomAccessFile(f, "rw"); r.setLength(30L * 1024 * 1024); r.close()
            f.setLastModified(System.currentTimeMillis() - (4 - i) * 100_000L)
            f
        }
        CacheManager.trimToLimit()
        assertTrue("受保护在播文件不得被 LRU 删除", protected.exists())
        assertTrue("近期在途 .part 不得被删", recentPart.exists())
        assertFalse("孤儿超时 .part 应被清理", orphanPart.exists())
        assertTrue("未保护旧缓存应被裁剪", !files[0].exists())
        CacheManager.unprotectAll()
    }

    @Test
    fun lyricsViewKeepsFixedBaselinesAndClearsAllTextBuffers() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val lv = LyricsView(activity)
        lv.layout(0, 0, 1920, 1080)
        val lines = (0..4).map { LyricLine(it * 5_000L, "固定句$it") }
        lv.setLyric(Lyric(lines), "")
        lv.updatePosition(5_100L)
        val f1 = lv.currentFrameForTest()
        assertEquals(LyricsFlow.Slot.LEFT_TOP, f1.left!!.slot)
        assertEquals("固定句2", f1.left!!.text)
        assertEquals(LyricsFlow.Slot.RIGHT_BOTTOM, f1.right!!.slot)
        assertEquals("固定句1", f1.right!!.text)
        assertTrue(f1.right!!.singing)
        assertEquals(3, lv.preloadQueueSizeForTest())
        lv.draw(android.graphics.Canvas(Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)))
        lv.clearLyric()
        assertEquals(0, lv.preloadQueueSizeForTest())
        assertTrue(lv.currentFrameForTest().preloadWindow.isEmpty())
    }

    @Test
    fun playerActivitySwitchReleaseAndFiveSingBubbleBranch() {
        val wav = localWav()
        val five = FakeSource("fivesing").apply {
            accomp = Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, sourceId = "fivesing")
            orig = Track(wav.absolutePath, TrackKind.ORIGINAL, localFile = wav, sourceId = "fivesing")
        }
        val ne = FakeSource("netease").apply {
            orig = Track(wav.absolutePath, TrackKind.ORIGINAL, localFile = wav, sourceId = "netease")
        }
        SourceManager.register(five)
        SourceManager.register(ne)

        MVResolver.searchLoaderForTest = {
            JsonArray().apply {
                val o = com.google.gson.JsonObject().apply {
                    addProperty("bvid", "BVmock"); addProperty("cid", "123")
                    addProperty("title", "歌手 测试歌 官方MV"); addProperty("author", "歌手"); addProperty("duration", "0:03")
                }
                add(o)
            }
        }
        val mp4Url = "https://example.bilivideo.com/video.mp4?deadline=${System.currentTimeMillis() / 1000 + 3600}"
        MVResolver.playUrlLoaderForTest = { _, _, _ ->
            "{\"code\":0,\"data\":{\"quality\":64,\"video_codecid\":7,\"durl\":[{\"url\":\"$mp4Url\"}]}}"
        }
        MVResolver.probeLoaderForTest = { _, _ -> true }

        val song1 = Song("netease", "s1", "测试歌", "歌手")
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intentOf(context, song1)).setup()
        val activity = controller.get()

        val applyTrack = PlayerActivity::class.java.getDeclaredMethod("applyTrack", Track::class.java, String::class.java, java.lang.Long::class.java)
        applyTrack.isAccessible = true
        applyTrack.invoke(activity, Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, lyricHint = Song("fivesing", "bz1", "测试歌 伴奏", "歌手"), sourceId = "fivesing"), "5sing伴奏", 0L)
        assertTrue(activity.bubbleEnabledForTest())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.welcomeBubble).visibility)

        applyTrack.invoke(activity, Track(wav.absolutePath, TrackKind.ORIGINAL, localFile = wav, sourceId = "netease"), "网易云原曲", 0L)
        assertTrue(activity.bubbleEnabledForTest())

        // 模拟旧歌词加载完成后立即切歌，清理方法必须断开 View 内文本和时间数组
        val lv = activity.findViewById<LyricsView>(R.id.lyricsView)
        lv.setLyric(Lyric(listOf(LyricLine(0, "旧歌词"))), "")
        val cleanup = PlayerActivity::class.java.getDeclaredMethod("cleanupPlaybackResources", Boolean::class.javaPrimitiveType)
        cleanup.isAccessible = true
        cleanup.invoke(activity, false)
        assertEquals(0, activity.videoPlayerCountForTest())
        assertEquals(0, lv.preloadQueueSizeForTest())
        val lyricField = LyricsView::class.java.getDeclaredField("lyric")
        lyricField.isAccessible = true
        assertTrue((lyricField.get(lv) as Lyric).isEmpty)
        val timesField = LyricsView::class.java.getDeclaredField("timeArray")
        timesField.isAccessible = true
        assertEquals(0, (timesField.get(lv) as LongArray).size)

        // 强断言：每次都真实创建出 1 个视频 ExoPlayer 实例，再释放到 0，且不会叠加成 2 个
        val clip = MVResolver.MvClip(
            mp4Url, mapOf("User-Agent" to MVResolver.BILI_MEDIA_UA),
            streamKind = MVResolver.StreamKind.PROGRESSIVE_H264
        )
        val playVideo = PlayerActivity::class.java.getDeclaredMethod("playVideo", MVResolver.MvClip::class.java)
        playVideo.isAccessible = true
        val stopVideo = PlayerActivity::class.java.getDeclaredMethod("stopVideoPlayback")
        stopVideo.isAccessible = true
        repeat(15) {
            playVideo.invoke(activity, clip)
            assertEquals(1, activity.videoPlayerCountForTest())
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.videoSurface).visibility)
            stopVideo.invoke(activity)
            assertEquals(0, activity.videoPlayerCountForTest())
            assertEquals(View.GONE, activity.findViewById<View>(R.id.videoSurface).visibility)
        }

        // 真实 switchSong 切歌循环也不允许超过 1 个实例
        val switch = PlayerActivity::class.java.getDeclaredMethod("switchSong", Song::class.java)
        switch.isAccessible = true
        repeat(15) { i ->
            switch.invoke(activity, Song("netease", "sx$i", "切歌${i}号", "歌手"))
            assertTrue(activity.videoPlayerCountForTest() <= 1)
        }
        cleanup.invoke(activity, false)
        controller.pause().stop().destroy()
        assertEquals(0, activity.videoPlayerCountForTest())
        wav.delete()
    }
}
