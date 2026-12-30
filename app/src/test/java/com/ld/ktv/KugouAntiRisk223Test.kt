package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.net.HttpError
import com.ld.ktv.source.KugouSource
import com.ld.ktv.util.Prefs
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KugouAntiRisk223Test {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Prefs.init(context)
    }

    @Test
    fun riskDetectorDistinguishesRealRateLimitFromNormalVipMiss() {
        assertTrue(KugouSource.isRiskBody("{}", httpCode = 429))
        assertTrue(KugouSource.isRiskBody("{}", httpCode = 403))
        assertTrue(KugouSource.isRiskBody("<html><body>请完成安全验证 captcha</body></html>"))
        assertTrue(KugouSource.isRiskBody("{\"status\":0,\"error\":\"操作过于频繁，请稍后重试\"}"))
        assertFalse(KugouSource.isRiskBody("{\"status\":0,\"error\":\"需要付费\"}"))
        assertFalse(KugouSource.isRiskBody("{\"status\":1,\"url\":\"http://x/a.mp3\"}"))
        assertFalse(KugouSource.isRiskBody("{\"data\":{\"lists\":[]}}"))
    }

    @Test
    fun searchPoolAFailsOnHttp429AndInstantlyUsesPoolBAndSkipsCooledPoolA() {
        val v2Calls = AtomicInteger(0)
        val mcdnCalls = AtomicInteger(0)
        val src = KugouSource { url, _ ->
            when {
                url.contains("songsearch.kugou.com") -> {
                    v2Calls.incrementAndGet()
                    throw HttpError(429) // A 池被限流
                }
                url.contains("api/v3/search/song") -> {
                    mcdnCalls.incrementAndGet()
                    JSONObject().put("data", JSONObject().put("info", org.json.JSONArray().put(
                        JSONObject().put("hash", "abc123").put("songname", "江南").put("singername", "林俊杰").put("duration", 267).put("pay_type", 0)
                    ))).toString()
                }
                else -> "{}"
            }
        }
        val first = src.search("江南", 10)
        assertEquals(1, first.size)
        assertEquals("abc123", first[0].id)
        assertEquals(1, v2Calls.get())
        assertEquals(1, mcdnCalls.get())

        // 第二次搜索：A 池在冷却期内直接跳过，不再产生任何网络请求，B 池照样出结果
        val second = src.search("江南", 10)
        assertEquals(1, second.size)
        assertEquals(1, v2Calls.get())
        assertEquals(2, mcdnCalls.get())
    }

    @Test
    fun mkuRiskSwitchesToTrackerSameCallAndSkipsCooledMkuNextSong() {
        var gwCalls = 0
        var trackerCalls = 0
        var hashIdx = 0
        val src = KugouSource { url, _ ->
            when {
                url.contains("search/song") || url.contains("songsearch.kugou.com") -> {
                    // mcdn 池返回搜索结果（让 v2 第一次触发风控冷却或直接构造 v2 格式）
                    val h = "songhash${hashIdx++}"
                    JSONObject().put("data", JSONObject().put("lists", org.json.JSONArray()
                        .put(JSONObject().put("FileHash", "songhashA${hashIdx}").put("SongName", "测试曲 (伴奏)").put("SingerName", "歌手").put("Duration", 200).put("PayType", 0))
                        .put(JSONObject().put("FileHash", "songhashB${hashIdx}").put("SongName", "测试曲B (伴奏)").put("SingerName", "歌手").put("Duration", 200).put("PayType", 0))
                    )).toString()
                }
                url.contains("gateway.kugou.com/v5/url") -> {
                    gwCalls++
                    "{\"status\":0,\"error\":\"操作频繁，请稍后再试\"}" // 真风控文案
                }
                url.contains("trackercdn.kugou.com/i/v2/") -> {
                    trackerCalls++
                    val keyParam = url.substringAfter("hash=").substringBefore("&")
                    JSONObject().put("status", 1).put("timeLength", 200)
                        .put("url", org.json.JSONArray()
                            .put("http://fspc.kugou.com/$keyParam-1.mp3")
                            .put("http://fspc.tx.kugou.com/$keyParam-2.mp3")).toString()
                }
                else -> "{}"
            }
        }
        val song = com.ld.ktv.data.Song("kugou", "orig", "测试曲", "歌手")
        val t1 = src.accompaniment(song)
        assertNotNull(t1)
        assertTrue(t1!!.url.startsWith("http://fspc.kugou.com/songhash"))
        assertEquals(1, gwCalls)
        assertEquals(1, trackerCalls)

        // 下一首：mku 冷却中 0 请求跳过，直接命中 tracker
        val t2 = src.accompaniment(song.copy(name = "测试曲B", id = "other"))
        assertNotNull(t2)
        assertEquals(1, gwCalls) // 仍然为 1，证明冷却通道零网络请求
        assertEquals(2, trackerCalls)
    }

    @Test
    fun avoidUrlOnAudioRetrySwitchesToMirrorOrNextCandidate() {
        val src = KugouSource { url, _ ->
            when {
                url.contains("songsearch.kugou.com") -> JSONObject().put("data", JSONObject().put("lists", org.json.JSONArray().put(
                    JSONObject().put("FileHash", "hashaaaa0001").put("SongName", "江南 (伴奏)").put("SingerName", "林俊杰").put("Duration", 260).put("PayType", 0)
                ))).toString()
                url.contains("gateway.kugou.com/v5/url") -> JSONObject().put("status", 1).put("url", "http://sharefs.kugou.com/main.mp3").put("timeLength", 260).toString()
                url.contains("trackercdn.kugou.com/i/v2/") -> JSONObject().put("status", 1).put("timeLength", 260)
                    .put("url", org.json.JSONArray().put("http://fspc.kugou.com/m1.mp3").put("http://fspc.tx.kugou.com/m2.mp3")).toString()
                else -> "{}"
            }
        }
        val song = com.ld.ktv.data.Song("kugou", "h", "江南", "林俊杰")
        val first = src.accompaniment(song)!!
        assertEquals("http://sharefs.kugou.com/main.mp3", first.url)

        // 模拟 main.mp3 播放失败重试：冷却 mku 并避开旧 URL，本次走 tracker 的镜像池
        // 直接触发一次 mku 风控后重试
        val badSrc = KugouSource { url, _ ->
            when {
                url.contains("songsearch.kugou.com") -> JSONObject().put("data", JSONObject().put("lists", org.json.JSONArray().put(
                    JSONObject().put("FileHash", "hashaaaa0001").put("SongName", "江南 (伴奏)").put("SingerName", "林俊杰").put("Duration", 260).put("PayType", 0)
                ))).toString()
                url.contains("gateway.kugou.com/v5/url") -> "{\"status\":0,\"error\":\"访问受限\"}"
                url.contains("trackercdn.kugou.com/i/v2/") -> JSONObject().put("status", 1).put("timeLength", 260)
                    .put("url", org.json.JSONArray().put("http://fspc.kugou.com/m1.mp3").put("http://fspc.tx.kugou.com/m2.mp3")).toString()
                else -> "{}"
            }
        }
        val r1 = badSrc.accompaniment(song)!!
        assertEquals("http://fspc.kugou.com/m1.mp3", r1.url)
        val r2 = badSrc.accompanimentAvoiding(song, avoidUrl = r1.url, skipCache = true)!!
        assertEquals("http://fspc.tx.kugou.com/m2.mp3", r2.url) // 同 hash 的第二镜像，避开坏 CDN
        assertTrue(r2.url != r1.url)
    }
}
