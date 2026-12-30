package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import com.ld.ktv.data.Song
import com.ld.ktv.player.AccompanimentBlocklist
import com.ld.ktv.player.AccompanimentFingerprintStore
import com.ld.ktv.player.AccompanimentAudioAligner
import com.ld.ktv.player.BilibiliAccompaniment
import com.ld.ktv.source.AccompanimentAdFilter
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AdAndLyricAlign2218Test {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        AccompanimentBlocklist.clearAll(ctx)
        AccompanimentFingerprintStore.clearAll(ctx)
    }

    @After
    fun tearDown() {
        AccompanimentBlocklist.clearAll(ctx)
        AccompanimentFingerprintStore.clearAll(ctx)
        AccompanimentFingerprintStore.enabledInTests = false
    }

    @Test
    fun newAdKeywordsAndContactPatternsAreRejectedWithoutFalsePositives() {
        assertTrue(AccompanimentAdFilter.isAdAuthor("叮当V星zqs930"))
        assertTrue(AccompanimentAdFilter.isAdAuthor("账号已注销"))
        assertTrue(AccompanimentAdFilter.isAdBiliCandidate("倔强 五月天 歌曲伴奏背景视频 MP3+MP4舞台大屏幕LED动画素材", "叮当V星zqs930", "原视频无水印有偿分享，绿泡zqs930", "伴奏"))
        assertTrue(AccompanimentAdFilter.isAdBiliCandidate("孙燕姿-《我怀念的》伴奏版 原视频：dy：FrameAlchemy dy号：46780253106", "普通名", "-", ""))
        assertTrue(AccompanimentAdFilter.isAdBiliCandidate("平凡之路 伴奏", "伴奏制作室", "有偿提供无水印原版，绿泡泡 w123456", ""))

        // 评论引流 vs 免费分享区分
        assertTrue(AccompanimentAdFilter.isAdComment("需要完整伴奏的加V: abc12345 有偿提供"))
        assertTrue(AccompanimentAdFilter.isAdComment("定制伴奏联系绿泡 zqs930"))
        assertFalse(AccompanimentAdFilter.isAdComment("通过百度网盘分享的文件：倔强-五月天 链接：https://pan.baidu.com/s/1lx6 免费自取"))
        assertFalse(AccompanimentAdFilter.isAdComment("这首歌歌词写得真好，谢谢UP分享"))

        // 正常伴奏不误伤
        assertFalse(AccompanimentAdFilter.isAdBiliCandidate("孙燕姿-我怀念的（伴奏）", "伴奏丫头", "-", "歌词,伴奏"))
        assertFalse(AccompanimentAdFilter.isAdBiliCandidate("刘若英《后来》高品质立体声原版伴奏", "霞起雲飛音樂", "视频来源网络，音频自制", "伴奏"))
    }

    @Test
    fun biliCandidateFiltersStructuralMismatchAndMixedVocals() {
        fun scoreJson(title: String, author: String = "某UP", desc: String = "") = BilibiliAccompaniment.scoreCandidate(
            JsonParser.parseString(org.json.JSONObject().apply {
                put("bvid", "BV1xx411c7mD"); put("title", title); put("duration", "4:13")
                put("author", author); put("description", desc); put("tag", "邓紫棋,唯一,伴奏")
                put("play", 100000)
            }.toString()).asJsonObject,
            "唯一", "邓紫棋", 253_000L, "唯一"
        )
        assertNotNull(scoreJson("邓紫棋《唯一》原版伴奏"))
        assertNull(scoreJson("【孙燕姿】唯一伴奏（含低音量原声）"))
        assertNull(scoreJson("【IAG.伴奏】唯一 伪原曲/伴奏"))
        assertNull(scoreJson("唯一 音乐节伴奏（全新编曲｜演出背景）"))
        assertNull(scoreJson("唯一 伴奏 舞台LED动画素材"))
        assertNull(scoreJson("邓紫棋 唯一 伴奏", author = "账号已注销"))
    }

    @Test
    fun biliCommentParserHandlesNullAndMissingFields() {
        val body = """{"code":0,"data":{"upper":{"top":null},"top_replies":[{"content":{"message":"置顶广告加微信 abc12345"}}],"replies":[{"content":{"message":"好听"}},null]}}"""
        val texts = BilibiliAccompaniment.extractBiliCommentTexts(body)
        assertTrue(texts.any { it.contains("abc12345") })
        assertTrue(texts.any { it == "好听" })
        assertTrue(BilibiliAccompaniment.extractBiliCommentTexts("""{"code":-352}""").isEmpty())
        assertTrue(BilibiliAccompaniment.extractBiliCommentTexts("not json").isEmpty())
    }

    @Test
    fun sourceKeyBlocksAcrossSignedUrlsAndLocalCopies() {
        val online = Track("https://cdn/bv.m4s?sign=111", TrackKind.PLATFORM_ACCOMP,
            lyricHint = Song("bilibili", "BV1AbC123456", "唯一伴奏", "邓紫棋", extra = mapOf("bvid" to "BV1AbC123456")), sourceId = "bilibili")
        val sameBvNewUrl = online.copy(url = "https://cdn2/other.m4s?sign=999")
        val localCopy = online.copy(localFile = java.io.File(ctx.cacheDir, "bili_cache.mp3"), url = "/cache/bili_cache.mp3")
        assertEquals("bilibili:BV1AbC123456", AccompanimentBlocklist.sourceKeyOf(online))
        AccompanimentBlocklist.blockKey(ctx, AccompanimentBlocklist.sourceKeyOf(online))
        val blocked = AccompanimentBlocklist.blockedKeys(ctx)
        assertTrue(AccompanimentBlocklist.isBlocked(online, blocked))
        assertTrue(AccompanimentBlocklist.isBlocked(sameBvNewUrl, blocked))
        assertTrue(AccompanimentBlocklist.isBlocked(localCopy, blocked))
    }

    private fun synthWave(seconds: Double, seed: Int): FloatArray {
        val n = (seconds * 12_000).toInt()
        val rnd = Random(seed)
        val freqs = DoubleArray(64) { 90.0 + rnd.nextDouble() * 900.0 }
        val amps = DoubleArray(64) { 0.2 + rnd.nextDouble() }
        return FloatArray(n) { i ->
            val t = i / 12_000.0
            var v = 0.0
            for (k in 0 until 16) {
                val f = freqs[(k + (t * 0.7).toInt() * 3) % freqs.size]
                v += amps[k] * sin(2.0 * PI * f * t)
            }
            (v * 0.15 + (rnd.nextDouble() - 0.5) * 0.05).toFloat()
        }
    }

    @Test
    fun fingerprintRecognizesReencodeAndShiftButRejectsVoiceTag() {
        val base12 = synthWave(26.0, 7)
        val pcm4k = AccompanimentFingerprintStore.downsampleTo4k(base12)
        // gain scaled + slight noise
        val variant4k = pcm4k.map { it * 0.6f + (Random.nextFloat() - 0.5f) * 0.002f }.toFloatArray()
        val sim1 = AccompanimentFingerprintStore.waveformSimilarity(pcm4k, variant4k)
        assertTrue("同波形缩放+微噪 NCC 应接近1: $sim1", sim1.first > 0.97 && sim1.second > 0.96)

        // 1.3s silence prepend shift
        val padN = (1.3 * 4_000).toInt()
        val shifted4k = FloatArray(pcm4k.size) { i -> if (i < padN) 0f else pcm4k[i - padN] }
        val simShift = AccompanimentFingerprintStore.waveformSimilarity(pcm4k, shifted4k)
        assertTrue("片头多1.3s静音仍应识别同一音频: $simShift", simShift.first > 0.95 && simShift.second > 0.93)

        // voice-band signal mixed in first 7 seconds
        val speechLike = synthWave(8.0, 999).map { it * 1.8f }.toFloatArray()
        val withTag12 = base12.copyOf()
        for (i in 0 until minOf(withTag12.size, speechLike.size)) withTag12[i] += speechLike[i]
        val tag4k = AccompanimentFingerprintStore.downsampleTo4k(withTag12)
        val simTag = AccompanimentFingerprintStore.waveformSimilarity(pcm4k, tag4k)
        assertTrue("混入不同人声段最低子段NCC应明显下降: $simTag", simTag.second < 0.75)

        // persist roundtrip
        AccompanimentFingerprintStore.save(ctx, "bilibili:BV_AD_1", 250_000L, pcm4k)
        assertTrue(AccompanimentFingerprintStore.hasAny(ctx))
        val hit = AccompanimentFingerprintStore.findMatch(ctx, variant4k, 251_000L)
        assertEquals("bilibili:BV_AD_1", hit)
        val other4k = AccompanimentFingerprintStore.downsampleTo4k(synthWave(26.0, 1234))
        assertNull(AccompanimentFingerprintStore.findMatch(ctx, other4k, 250_000L))
        // duration differs by 30s -> skipped
        assertNull(AccompanimentFingerprintStore.findMatch(ctx, variant4k, 280_000L))
    }

    @Test
    fun legacyBlocklistClearedOnceAndNeverAutoRefilledByFingerprint() {
        // 预置旧版本长按拉黑留下的黑名单和声纹库
        AccompanimentBlocklist.blockKey(ctx, "bilibili:BV_OLD_BLOCKED")
        AccompanimentFingerprintStore.save(ctx, "bilibili:BV_OLD_BLOCKED", 250_000L, FloatArray(4_000 * 20))
        assertTrue(AccompanimentBlocklist.blockedKeys(ctx).isNotEmpty())
        assertTrue(AccompanimentFingerprintStore.hasAny(ctx))

        com.ld.ktv.player.TrackResolver.clearLegacyBlocklistOnce(ctx)
        assertTrue("升级后首次清理旧持久黑名单", AccompanimentBlocklist.blockedKeys(ctx).isEmpty())
        assertFalse("升级后首次清理旧声纹库", AccompanimentFingerprintStore.hasAny(ctx))

        // 清理后用户后续再手动往旧 API 写也不会被 TrackResolver 的清理逻辑二次清空（幂等只清一次）
        AccompanimentBlocklist.blockKey(ctx, "kugou:ABCDEF123")
        com.ld.ktv.player.TrackResolver.clearLegacyBlocklistOnce(ctx)
        assertTrue("kugou:ABCDEF123" in AccompanimentBlocklist.blockedKeys(ctx))
        // 但伴奏解析已不再读取持久黑名单（只读会话临时排除键），且无任何指纹自动拉黑路径
        val resolverCode = java.io.File("src/main/java/com/ld/ktv/player/TrackResolver.kt").readText()
        assertFalse(resolverCode.contains("AccompanimentBlocklist.blockedKeys(context)"))
        assertFalse(resolverCode.contains("isFingerprintRejected"))
        val playerCode = java.io.File("src/main/java/com/ld/ktv/ui/PlayerActivity.kt").readText()
        assertFalse(playerCode.contains("btnSwitchTrack.setOnLongClickListener"))
    }

}
