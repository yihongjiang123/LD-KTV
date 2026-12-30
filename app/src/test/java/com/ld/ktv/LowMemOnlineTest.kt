package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.player.LyricsFlow
import com.ld.ktv.player.MVResolver
import com.ld.ktv.source.FivesingSource
import com.ld.ktv.source.LrcParser
import com.ld.ktv.source.SongMatch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64

/** 真实外网链路测试：只在第 5、6、9、11 轮显式点名运行，不放进普通离线全量回归以免网络抖动误判。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LowMemOnlineTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun before() {
        MVResolver.clearMvCache()
        MVResolver.searchLoaderForTest = null
        MVResolver.playUrlLoaderForTest = null
        MVResolver.probeLoaderForTest = null
    }

    @After
    fun after() = before()

    private fun sharedFive(): FivesingSource =
        com.ld.ktv.source.SourceManager.all().filterIsInstance<FivesingSource>().first()

    @Test
    fun onlineFiveSingCoreSetSpeedAccuracyAudioAndLyrics() {
        val source = sharedFive()
        val targets = listOf(
            Triple("金志文", "野草", true),
            Triple("邓紫棋", "唯一", true),
            Triple("周杰伦", "晴天", false),
            Triple("林俊杰", "江南", false),
            Triple("薛之谦", "演员", false),
            Triple("陈奕迅", "十年", false),
            Triple("张杰", "逆战", false),
            Triple("张碧晨", "光的方向", false)
        )
        val searchTimes = ArrayList<Long>()
        val probeTimes = ArrayList<Long>()
        var hits = 0
        var firstLyric: com.ld.ktv.source.Lyric? = null

        for ((singer, name, required) in targets) {
            val s = Song("netease", "online-$singer-$name", name, singer)
            val t0 = System.nanoTime()
            val track = source.accompaniment(s)
            val searchMs = (System.nanoTime() - t0) / 1_000_000
            searchTimes.add(searchMs)
            assertTrue("每次 5sing 解析都必须有界 (<12s)，实际 $searchMs", searchMs < 12_000L)

            var score = -1
            var chosenTitle = ""
            var probeMs = -1L
            var probeOk = false
            if (track != null) {
                hits++
                val hint = track.lyricHint
                chosenTitle = hint?.name.orEmpty()
                score = SongMatch.fivesingAccompanimentScore(chosenTitle, name, singer)
                val p0 = System.nanoTime()
                probeOk = Http.probeMedia(track.url, track.headers, 4_500)
                probeMs = (System.nanoTime() - p0) / 1_000_000
                probeTimes.add(probeMs)
                println("AUDIO_PROBE_ROW name=$name url=${track.url} probeMs=$probeMs ok=$probeOk logs=${com.ld.ktv.util.DiagLog.snapshotLines().takeLast(3)}")
                assertTrue("伴奏直链 Range 必须可达 song=$name probeMs=$probeMs url=${track.url}", probeOk)
                assertTrue("得分必须>=30 title=$chosenTitle score=$score", score >= 30)
                val lowTarget = name.lowercase()
                if (!lowTarget.contains("女")) assertFalse("非女声目标不应串到女版/女声版：$chosenTitle", chosenTitle.contains("女版") || chosenTitle.contains("女声版"))
                if (!lowTarget.contains("男")) assertFalse("非男声目标不应串到男版/男声版：$chosenTitle", chosenTitle.contains("男版") || chosenTitle.contains("男声版"))
                if (name == "唯一") {
                    val l0 = System.nanoTime()
                    val lyr = hint?.let { source.lyric(it) }
                    val lrcMs = (System.nanoTime() - l0) / 1_000_000
                    println("ONLINE_LRC_ROW name=$name hasLrc=${lyr != null && !lyr.isEmpty} lines=${lyr?.lines?.size ?: 0} lrcMs=$lrcMs")
                    if (lyr != null && !lyr.isEmpty) {
                        assertTrue(lyr.lines.all { LrcParser.isSingable(it.text) })
                        assertTrue(lyr.lines.zipWithNext().all { (a, b) -> a.timeMs <= b.timeMs })
                        if (firstLyric == null) firstLyric = lyr
                    }
                }
            }
            println(
                "ONLINE_5SING_ROW singer=$singer name=$name hit=${track != null} score=$score " +
                    "searchMs=$searchMs audioProbeMs=$probeMs probeOk=$probeOk chosen=$chosenTitle"
            )
            if (required) assertNotNull("指定必命中曲目失败：$singer《$name》", track)
        }

        assertEquals("8 首热门曲必须 8/8 命中，不允许用 7/8 掩盖漏配", 8, hits)
        assertTrue(searchTimes.average() < 4_000.0)
        if (firstLyric == null) {
            val l0 = System.nanoTime()
            firstLyric = com.ld.ktv.source.LyricFallback.lyric(Song("netease", "0", "唯一", "邓紫棋"))
            println("ONLINE_LYRIC_FALLBACK_ROW hasLrc=${firstLyric != null && !firstLyric!!.isEmpty} lines=${firstLyric?.lines?.size ?: 0} costMs=${(System.nanoTime() - l0) / 1_000_000}")
        }
        assertNotNull("伴奏 LRC 为空时歌词兜底链也必须给出清洗后 LRC", firstLyric)
        val lines = firstLyric!!.lines
        assertTrue(lines.all { LrcParser.isSingable(it.text) })
        val idx = minOf(3, lines.lastIndex)
        val mid = lines[idx]
        val fBefore = LyricsFlow.frame(lines, (mid.timeMs - 50L).coerceAtLeast(0L))
        val fAt = LyricsFlow.frame(lines, mid.timeMs + 10L)
        assertTrue(fAt.left != null || fAt.right != null)
        assertTrue("音频时钟前进时当前句下标必须单调推进", fAt.currentIndex >= fBefore.currentIndex)
        println("LYRIC_AUDIO_CLOCK_CHECK t=${mid.timeMs} activeBefore=${fBefore.currentIndex} activeAt=${fAt.currentIndex}")
        println("ONLINE_5SING_SUMMARY hits=$hits/8 avgSearchMs=${searchTimes.average()} maxSearchMs=${searchTimes.max()} avgProbeMs=${probeTimes.average()}")
    }

    @Test
    fun onlineBilibiliOriginalResolutionH264Streams() {
        val songs = listOf(
            Song("netease", "1", "唯一", "邓紫棋"),
            Song("netease", "2", "晴天", "周杰伦"),
            Song("netease", "3", "江南", "林俊杰"),
            Song("netease", "4", "演员", "薛之谦"),
            Song("netease", "5", "光的方向", "张碧晨")
        )
        val outFile = File(System.getProperty("ldktv.clipOut", "/tmp/ldktv-rounds/online-clips.tsv"))
        outFile.parentFile?.mkdirs()
        val linesOut = ArrayList<String>()
        val times = ArrayList<Long>()
        var okCount = 0

        for (s in songs) {
            MVResolver.clearMvCache()
            val t0 = System.nanoTime()
            val clip = MVResolver.findMv(s, context.cacheDir)
            val ms = (System.nanoTime() - t0) / 1_000_000
            times.add(ms)
            println(
                "ONLINE_MV_ROW singer=${s.singer} name=${s.name} ok=${clip != null} ms=$ms " +
                    "kind=${clip?.streamKind} size=${clip?.width}x${clip?.height} q=${clip?.quality} " +
                    "err=${MVResolver.lastFailureType}:${MVResolver.lastFailureDetail}"
            )
            assertTrue("B站取流总耗时必须有界 (<25s): $ms", ms < 25_000L)
            assertNotNull("B站有候选不应直接无 MV：${s.name} err=${MVResolver.lastFailureDetail}", clip)
            clip!!
            assertEquals(7, clip.codecId)
            assertTrue(clip.headers["User-Agent"].orEmpty().startsWith("BiliTV"))
            assertTrue(clip.headers["Referer"].orEmpty().contains("bilibili.com/video/"))
            if (clip.streamKind == MVResolver.StreamKind.DASH_H264) {
                assertNotNull(clip.manifestUri)
                val mpd = File(clip.manifestUri!!.removePrefix("file://")).readText()
                assertEquals(1, mpd.split("<Representation ").size - 1)
                assertFalse(mpd.contains("hev1"))
                assertFalse(mpd.contains("av01"))
            }
            val okProbe = Http.probeMedia(clip.url, clip.headers, 4_500)
            assertTrue("选中的 MV 地址二次探针必须可达", okProbe)
            okCount++
            val b64u = Base64.getEncoder().encodeToString(clip.url.toByteArray())
            val b64ua = Base64.getEncoder().encodeToString((clip.headers["User-Agent"] ?: "").toByteArray())
            val b64ref = Base64.getEncoder().encodeToString((clip.headers["Referer"] ?: "").toByteArray())
            val b64cookie = Base64.getEncoder().encodeToString((clip.headers["Cookie"] ?: "").toByteArray())
            linesOut.add("${s.singer}-${s.name}\t${clip.streamKind}\t${clip.width}x${clip.height}\t$b64u\t$b64ua\t$b64ref\t$b64cookie\t$ms")
        }
        outFile.writeText(linesOut.joinToString("\n") + "\n", Charsets.UTF_8)
        assertEquals(5, okCount)
        println("ONLINE_MV_SUMMARY ok=$okCount/5 avgMs=${times.average()} maxMs=${times.max()}")
    }

    @Test
    fun onlineBoundarySongsEnglishAndAliases() {
        val source = sharedFive()
        val cases = listOf(
            Triple("G.E.M.", "唯一", "邓紫棋"),
            Triple("Taylor Swift", "Love Story", "Taylor Swift"),
            Triple("林俊杰", "江南", "林俊杰")
        )
        for ((singer, name, expectedArtist) in cases) {
            val t0 = System.nanoTime()
            val t = source.accompaniment(Song("netease", "b-$name", name, singer))
            val ms = (System.nanoTime() - t0) / 1_000_000
            val title = t?.lyricHint?.name.orEmpty()
            val sc = SongMatch.fivesingAccompanimentScore(title, name, expectedArtist)
            println("ONLINE_BOUNDARY singer=$singer name=$name hit=${t != null} ms=$ms score=$sc title=$title")
            assertTrue(ms < 12_000)
            assertNotNull(t)
            assertTrue(sc >= 30)
        }
    }
}
