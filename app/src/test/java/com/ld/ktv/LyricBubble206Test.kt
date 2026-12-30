package com.ld.ktv

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonArray
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.net.Async
import com.ld.ktv.player.MVResolver
import com.ld.ktv.source.Lyric
import com.ld.ktv.source.LyricLine
import com.ld.ktv.source.LyricFallback
import com.ld.ktv.source.LrcParser
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.QrHandle
import com.ld.ktv.source.QrPollResult
import com.ld.ktv.source.QrState
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.ui.PlayerActivity
import com.ld.ktv.util.Prefs
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class LyricBubble206Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val controllers = ArrayList<ActivityController<PlayerActivity>>()

    private class StubSource(
        override val id: String,
        private val wav: File,
        private val candidates: List<Song> = emptyList(),
        private val lyrics: Map<String, Lyric> = emptyMap(),
        private val accompTrack: Track? = null,
        private val defaultLyric: Lyric? = null
    ) : MusicSource {
        override val label = id
        override fun cookie(): String? = null
        override fun nickname(): String? = null
        override fun saveCookieAndVerify(cookie: String): String? = null
        override fun clearLogin() = Unit
        override fun search(keyword: String, limit: Int): List<Song> = candidates.take(limit)
        override fun lyric(song: Song): Lyric? = lyrics[song.id] ?: defaultLyric
        override fun coverUrl(song: Song): String? = null
        override fun original(song: Song): Track = accompTrack?.copy(kind = TrackKind.ORIGINAL)
            ?: Track(wav.absolutePath, TrackKind.ORIGINAL, localFile = wav, sourceId = id)
        override fun accompaniment(song: Song): Track = accompTrack
            ?: Track(wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav, sourceId = id)
        override fun qrCreate(): QrHandle = QrHandle(id, "k", "p")
        override fun qrPoll(handle: QrHandle): QrPollResult = QrPollResult(QrState.WAITING)
    }

    @Before
    fun setUp() {
        Prefs.init(context)
        CacheManager.init(context)
        CacheManager.clearAll()
        SourceManager.init(context)
        Async.directForTest = false
        MVResolver.clearMvCache()
        MVResolver.searchLoaderForTest = { JsonArray() }
    }

    @After
    fun tearDown() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        controllers.clear()
        MVResolver.searchLoaderForTest = null
        SourceManager.init(context)
        Async.directForTest = false
    }

    @Test
    fun lrcDropsBookTitleHeadersPlaceholdersAndSpacedTitleArtistLines() {
        val raw = """
            [00:00.00] 《野草》
            [00:01.00] 作词：椿乐队
            [00:04.00] 《兰花草》
            [00:06.00] 音乐总监：常石磊
            [00:31.30]把我
            [00:34.94]葬在群山之间
        """.trimIndent()
        val parsed = LrcParser.parse(raw)
        assertEquals(listOf("把我", "葬在群山之间"), parsed.lines.map { it.text })
        assertEquals(31_300L, parsed.lines[0].timeMs)

        // 纯音乐伴奏词清洗后必须为空，绝不能用“纯音乐，请欣赏”充数
        assertTrue(LrcParser.parse("[00:05.00]纯音乐，请欣赏\n[00:10.00]纯音乐").isEmpty)
        // 带空格连字符标题头在 0~5s 内丢弃
        assertEquals(listOf("正词第一句"), LrcParser.parse("[00:00.00]远走高飞 - 金志文\n[00:18.74]正词第一句").lines.map { it.text })
        // 指定目标清洗：无空格或歌手-歌名两种顺序的标题署名都剔除
        val cleaned = LrcParser.cleanForSong(
            listOf(
                LyricLine(0L, "远走高飞-金志文"),
                LyricLine(200L, "金志文 - 远走高飞"),
                LyricLine(18_740L, "我一路看过千山和万水")
            ),
            "远走高飞", "金志文"
        )
        assertEquals(listOf("我一路看过千山和万水"), cleaned.map { it.text })
    }

    @Test
    fun dirtyFivesingHintYieldsCleanBaseTitleSingerAndLiveFlag() {
        val song = Song("netease", "3414473442", "野草 (Live)", "金志文", durationMs = 272_625L)
        val dirtyHint = Song("fivesing", "3894107", "野草 Live - 金志文_原版 高质量 伴奏", "野草 Live")
        val ctx = LyricFallback.buildContext(song, dirtyHint, "fivesing", 272_690L)
        assertEquals("野草", ctx.baseTitle)
        assertEquals("金志文", ctx.singer)
        assertTrue(ctx.wantLive)

        val jnSong = Song("netease", "108914", "江南", "林俊杰", durationMs = 267_946L)
        val jnHint = Song("fivesing", "848222", "林俊杰 - 江南 - 伴奏", "林俊杰")
        val jnCtx = LyricFallback.buildContext(jnSong, jnHint, "fivesing", 259_740L)
        assertEquals("江南", jnCtx.baseTitle)
        assertEquals("林俊杰", jnCtx.singer)
        assertFalse(jnCtx.wantLive)
    }

    @Test
    fun lyricForTrackSeparatesLiveStudioAndInstrumentalVersions() {
        val wav = wavFile()
        val studio = Song("netease", "108914", "江南", "林俊杰", durationMs = 267_946L)
        val live = Song("netease", "108779", "江南 (Live)", "林俊杰", durationMs = 268_040L)
        val accomp = Song("netease", "999", "江南 (伴奏)", "林俊杰", durationMs = 268_000L)
        val wrongSinger = Song("netease", "888", "江南", "张学友", durationMs = 267_000L)
        val stub = StubSource(
            "netease", wav,
            candidates = listOf(live, accomp, wrongSinger, studio),
            lyrics = mapOf(
                "108914" to LrcParser.parse("[00:00.00] 作词 : 林秋离\n[00:37.010] 风到这里就是粘\n[00:40.534] 粘住过客的思念\n[00:44.795] 雨到了这里缠成线"),
                "108779" to LrcParser.parse("[00:00.00] 作词 : 李瑞洵\n[00:37.299] 风到这里就是粘（Live版）\n[00:41.990] 粘住过客的思念\n[00:44.640] 雨到了这里缠成线"),
                "999" to LrcParser.parse("[00:05.00]纯音乐，请欣赏")
            )
        )
        val target = studio
        val hint = Song("fivesing", "848222", "林俊杰 - 江南 - 伴奏", "林俊杰")
        val m = LyricFallback.lyricForTrack(target, hint, "fivesing", 259_740L, stub, tryLrclib = false)
        assertNotNull(m)
        assertEquals("108914", m!!.candidateId)
        assertEquals(37_010L, m.lyric.lines[0].timeMs)
        assertEquals("风到这里就是粘", m.lyric.lines[0].text)

        // Live 伴奏必须拿 Live 词，且不能拿“野草 (伴奏)”的纯音乐行
        val ycLive = Song("netease", "3414473442", "野草 (Live)", "金志文", durationMs = 272_625L)
        val ycAccomp = Song("netease", "3414472587", "野草 (伴奏)", "金志文", durationMs = 272_625L)
        val ycWrongSub = Song("netease", "3416330264", "野草 (致老狗)", "金志文", durationMs = 236_033L)
        val ycStub = StubSource(
            "netease", wav,
            candidates = listOf(ycAccomp, ycWrongSub, ycLive),
            lyrics = mapOf(
                "3414472587" to LrcParser.parse("[00:05.00]纯音乐，请欣赏"),
                "3414473442" to LrcParser.parse(
                    "[00:00.00] 《野草》\n[00:04.00] 《兰花草》\n[00:16.00] 唢呐：向笛\n[00:31.30]把我\n[00:34.94]葬在群山之间\n[00:40.00]风吹过来"
                )
            )
        )
        val ycSong = Song("netease", "3414473442", "野草", "金志文", durationMs = 272_625L)
        val ycHint = Song("fivesing", "3894107", "野草 Live - 金志文_原版 高质量 伴奏", "野草 Live")
        val ym = LyricFallback.lyricForTrack(ycSong, ycHint, "fivesing", 272_690L, ycStub, tryLrclib = false)
        assertNotNull(ym)
        assertEquals("3414473442", ym!!.candidateId)
        assertEquals(31_300L, ym.lyric.lines[0].timeMs)
        assertEquals("把我", ym.lyric.lines[0].text)
        assertTrue(ym.lyric.lines.none { it.text.contains("《") || it.text.contains("纯音乐") })
    }

    @Test
    fun gradientFollowsAudioPositionOverLrcSpanWhileSlotSwitchStaysFrozen() {
        // “心碎了才懂”115.506s 开唱，下一句 140.982s 进；渐变严格跟随伴奏音频位置在该 LRC 区间内的比例，不按字数估算
        val lines = listOf(
            LyricLine(112_247L, "当梦被埋在江南烟雨中"),
            LyricLine(115_506L, "心碎了才懂"),
            LyricLine(140_982L, "圈圈圆圆圈圈"),
            LyricLine(142_699L, "天天年年天天 的我")
        )
        val fInter = com.ld.ktv.player.LyricsFlow.frame(lines, 128_244L)
        assertEquals(115_506L, lines[fInter.currentIndex].timeMs)
        assertEquals("心碎了才懂", fInter.right?.text)
        assertEquals(com.ld.ktv.player.LyricsFlow.Slot.RIGHT_BOTTOM, fInter.activeSlot)
        // (128244 - 115506) / (140982 - 115506) = 0.5
        assertEquals(0.5f, fInter.right!!.progress, 0.0001f)
        assertEquals("圈圈圆圆圈圈", fInter.left?.text)
        assertFalse(fInter.left!!.singing)
    }

    @Test
    fun scopedLyricCacheIsolatesVersionsWhileLegacyOverloadStaysCompatible() {
        val s = Song("netease", "108914", "江南", "林俊杰")
        val liveS = Song("netease", "108779", "江南 (Live)", "林俊杰")
        assertNotEquals(CacheManager.lyricFile(s, "ne_exact_108914"), CacheManager.lyricFile(liveS, "ne_exact_108779"))
        assertNotEquals(CacheManager.lyricFile(s, "scopeA"), CacheManager.lyricFile(s, "scopeB"))
        CacheManager.writeLyric(s, "[00:37.01]录音棚句", "ne_exact_108914")
        CacheManager.writeLyric(liveS, "[00:37.29]现场句", "ne_exact_108779")
        assertEquals("[00:37.01]录音棚句", CacheManager.readLyric(s, "ne_exact_108914"))
        assertEquals("[00:37.29]现场句", CacheManager.readLyric(liveS, "ne_exact_108779"))
        // 旧接口兼容
        CacheManager.writeLyric(s, "[00:01.00]默认作用域")
        assertEquals("[00:01.00]默认作用域", CacheManager.readLyric(s))
    }

    @Test
    fun fiveSingTrackNaturallyEnablesBubbleDataAndRendersWithoutManualFlagOverride() {
        val wav = wavFile()
        val song = Song("netease", "108914", "江南", "林俊杰", durationMs = 267_946L)
        val hint = Song("fivesing", "848222", "林俊杰 - 江南 - 伴奏", "林俊杰")
        val fiveAccomp = Track(
            wav.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = wav,
            lyricHint = hint, sourceId = "fivesing"
        )
        SourceManager.register(StubSource("fivesing", wav, accompTrack = fiveAccomp))
        SourceManager.register(
            StubSource(
                "netease", wav,
                candidates = listOf(song),
                lyrics = mapOf(
                    "108914" to LrcParser.parse("[00:30.00]风到这里就是粘\n[00:35.00]粘住过客的思念\n[00:40.00]雨到了这里缠成线")
                )
            )
        )

        val c = Robolectric.buildActivity(PlayerActivity::class.java, PlayerActivity.intentOf(context, song)).setup()
        controllers.add(c)
        val a = c.get()

        // 等默认 5sing 伴奏音轨解析与歌词后台链路完成（绝不手动改 bubbleEnabled）
        val deadline = System.currentTimeMillis() + 20_000L
        while (System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            if (a.bubbleEnabledForTest() && a.bubbleLineCountForTest() > 0) break
            Thread.sleep(150L)
        }
        assertTrue("5sing 伴奏音轨必须自动开启气泡", a.bubbleEnabledForTest())
        assertTrue("5sing 歌词时间轴数组必须与歌词同步填充", a.bubbleLineCountForTest() >= 2)

        val times = a.bubbleTimesForTest()
        val firstMs = times[0]
        // 直接调用真实区间渲染：距首句 8s（在前奏区间内），应亮 5 个气泡
        val method = PlayerActivity::class.java.getDeclaredMethod("renderBubbleAt", java.lang.Long.TYPE).apply { isAccessible = true }
        method.invoke(a, (firstMs - 8_000L).coerceAtLeast(0L))
        val wb = a.findViewById<View>(R.id.welcomeBubble)
        val row = a.findViewById<LinearLayout>(R.id.countRow)
        val visible = if (row.visibility == View.VISIBLE) (0 until row.childCount).count { row.getChildAt(it).visibility == View.VISIBLE } else 0
        assertEquals(View.VISIBLE, wb.visibility)
        assertEquals(5, visible)
        assertEquals(true to false, a.bubbleFlagsForTest())
    }

    private fun wavFile(): File {
        val f = File(context.filesDir, "test206_${System.nanoTime()}.wav")
        val dataSize = 6 * 16_000
        val bytes = ByteArray(44 + dataSize)
        fun le32(o: Int, v: Int) { bytes[o] = v.toByte(); bytes[o + 1] = (v shr 8).toByte(); bytes[o + 2] = (v shr 16).toByte(); bytes[o + 3] = (v shr 24).toByte() }
        fun le16(o: Int, v: Int) { bytes[o] = v.toByte(); bytes[o + 1] = (v shr 8).toByte() }
        "RIFF".toByteArray().copyInto(bytes, 0); le32(4, 36 + dataSize); "WAVE".toByteArray().copyInto(bytes, 8)
        "fmt ".toByteArray().copyInto(bytes, 12); le32(16, 16); le16(20, 1); le16(22, 1)
        le32(24, 8000); le32(28, 16000); le16(32, 2); le16(34, 16); "data".toByteArray().copyInto(bytes, 36); le32(40, dataSize)
        f.writeBytes(bytes)
        return f
    }
}
