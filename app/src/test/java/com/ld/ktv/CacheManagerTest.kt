package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.source.TrackKind
import com.ld.ktv.util.Prefs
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
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.Executors

/**
 * 缓存层验收：私有目录路径、歌词读写、真实 HTTP 下载（本地服务端）、容量统计与 LRU 清理、一键清空。
 * 不申请任何存储权限，全部落在 context.filesDir 下。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CacheManagerTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val song = Song("netease", "cache-1", "缓存测试", "歌手", durationMs = 200_000)
    private val payload = ByteArray(64 * 1024) { (it % 251).toByte() }

    private lateinit var server: ServerSocket

    @Before
    fun setUp() {
        Prefs.init(context)
        CacheManager.init(context)
        CacheManager.clearAll()
        Prefs.setCacheLimitMb(500)
        server = ServerSocket(0)
        Executors.newSingleThreadExecutor().execute {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    val reader = client.getInputStream().bufferedReader()
                    val requestLine = reader.readLine() ?: return@runCatching
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = client.getOutputStream()
                    if (requestLine.contains("/ok")) {
                        out.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\n" +
                                "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n").toByteArray()
                        )
                        out.write(payload)
                    } else {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                    out.flush()
                }
                runCatching { client.close() }
            }
        }
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    private fun urlFor(path: String) = "http://127.0.0.1:${server.localPort}$path"

    @Test
    fun cacheFilesLiveInPrivateDirAndAreKeyedPerSong() {
        val audio = CacheManager.audioFile(song, TrackKind.ORIGINAL)
        assertTrue(audio.absolutePath.startsWith(context.filesDir.absolutePath))
        assertTrue(audio.absolutePath.contains("ktv_cache"))
        val other = Song("netease", "cache-2", "另一首", "其它")
        assertFalse(audio.absolutePath == CacheManager.audioFile(other, TrackKind.ORIGINAL).absolutePath)
        assertFalse(
            CacheManager.audioFile(song, TrackKind.ORIGINAL).absolutePath ==
                CacheManager.audioFile(song, TrackKind.PLATFORM_ACCOMP).absolutePath
        )
        assertTrue(CacheManager.vocalsFile(song).absolutePath.endsWith(".wav"))
    }

    @Test
    fun lyricRoundTrip() {
        assertEquals(null, CacheManager.readLyric(song))
        CacheManager.writeLyric(song, "[00:01.00]测试歌词")
        assertEquals("[00:01.00]测试歌词", CacheManager.readLyric(song))
    }

    @Test
    fun downloadFromRealHttpWritesExactBytes() {
        val target = CacheManager.audioFile(song, TrackKind.ORIGINAL)
        val ok = CacheManager.download(urlFor("/ok"), emptyMap(), target)
        assertTrue(ok)
        assertTrue(target.exists())
        assertEquals(payload.size.toLong(), target.length())
        assertEquals(payload.toList(), target.readBytes().toList())
        // 临时文件不应残留
        assertFalse(File(target.parentFile, target.name + ".part").exists())
    }

    @Test
    fun downloadFailureLeavesNoFile() {
        val target = CacheManager.audioFile(song, TrackKind.PLATFORM_ACCOMP)
        val ok = CacheManager.download(urlFor("/missing"), emptyMap(), target)
        assertFalse(ok)
        assertFalse(target.exists())
        assertFalse(File(target.parentFile, target.name + ".part").exists())
    }

    @Test
    fun totalSizeCountsAllSubDirs() {
        CacheManager.download(urlFor("/ok"), emptyMap(), CacheManager.audioFile(song, TrackKind.ORIGINAL))
        CacheManager.writeLyric(song, "x".repeat(1024))
        assertTrue(CacheManager.totalSize() >= payload.size + 1024L)
    }

    @Test
    fun trimToLimitDeletesOldestFirst() {
        // 生成 3 个稀疏文件各 40MB，共 120MB，超过 100MB 上限（setter 最小 100）
        val files = (1..3).map { i ->
            val f = CacheManager.audioFile(Song("netease", "trim-$i", "T$i", "S"), TrackKind.ORIGINAL)
            f.parentFile?.mkdirs()
            java.io.RandomAccessFile(f, "rw").use { it.setLength(40L * 1024 * 1024) }
            f.setLastModified(System.currentTimeMillis() - (4 - i) * 100_000L)
            f
        }
        Prefs.setCacheLimitMb(100)
        assertTrue(CacheManager.totalSize() > 100L * 1024 * 1024)
        CacheManager.trimToLimit()
        assertTrue("超出上限后应被裁剪", CacheManager.totalSize() <= 100L * 1024 * 1024)
        assertFalse("最旧的文件应被删除", files[0].exists())
        assertTrue("最新的文件应保留", files[2].exists())
    }

    @Test
    fun clearAllRemovesEverything() {
        CacheManager.download(urlFor("/ok"), emptyMap(), CacheManager.audioFile(song, TrackKind.ORIGINAL))
        CacheManager.writeLyric(song, "歌词")
        assertTrue(CacheManager.totalSize() > 0)
        val freed = CacheManager.clearAll()
        assertEquals(0L, CacheManager.totalSize())
        assertTrue(freed > 0)
    }

    @Test
    fun cacheSurvivesProcessRestart() {
        CacheManager.writeLyric(song, "[00:02.00]重启后仍在")
        // 模拟应用重启：重新初始化
        CacheManager.init(context)
        assertNotNull(CacheManager.readLyric(song))
        assertEquals("[00:02.00]重启后仍在", CacheManager.readLyric(song))
    }
}
