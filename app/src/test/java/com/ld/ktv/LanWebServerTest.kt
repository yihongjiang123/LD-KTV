package com.ld.ktv

import com.ld.ktv.data.Song
import com.ld.ktv.net.LanWebServer
import com.ld.ktv.play.PlaybackHub
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 内网扫码点歌服务端联调：
 *  - 首页 HTML 可返回
 *  - token 校验（无 token 401）
 *  - 状态接口返回 JSON
 *  - 点歌 / 待唱 / 置顶 / 删除 / 控制 全部生效并反映到 /api/state
 *  - 关闭服务后端口不再可用
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class LanWebServerTest {

    private lateinit var server: LanWebServer

    private class Resp(val code: Int, val body: String)

    @Before
    fun setUp() {
        PlaybackHub.reset()
        server = LanWebServer()
        assertTrue("服务应能在本机随机端口启动", server.start())
    }

    @After
    fun tearDown() {
        server.stop()
        PlaybackHub.reset()
    }

    private fun get(path: String): Resp {
        val conn = URL("http://127.0.0.1:${server.port}$path").openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        return Resp(code, body)
    }

    private fun post(path: String, json: String): Resp {
        val conn = URL("http://127.0.0.1:${server.port}$path").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        return Resp(code, body)
    }

    private fun token(): String = "?t=" + URLEncoder.encode(server.token, "UTF-8")

    private fun song(id: String, name: String) =
        Song("fivesing", id, name, "测试歌手").toJson().toString()

    @Test
    fun servesMobilePageOnlyWithToken() {
        val noToken = get("/")
        assertEquals(401, noToken.code)

        val page = get("/" + token())
        assertEquals(200, page.code)
        assertTrue("应返回点歌网页", page.body.contains("LD KTV"))
        assertTrue(page.body.contains("点歌列表"))
        assertTrue(page.body.contains("切歌"))
        assertFalse("搜索结果不应再出现立即播放按钮", page.body.contains("立即播放"))
        assertFalse("三榜内不应渲染歌手行", page.body.contains("'c-singer'"))
    }

    @Test
    fun stateEndpointExposesPhaseQueueAndSource() {
        val resp = get("/api/state" + token())
        assertEquals(200, resp.code)
        val json = JSONObject(resp.body)
        assertTrue(json.has("phase"))
        assertTrue(json.has("queue"))
        assertTrue(json.has("sourceId"))
        assertEquals("IDLE", json.getString("phase"))
    }

    @Test
    fun queueAddAutoPlaysFirstThenQueuesRestWithoutDuplicates() {
        // 空闲时点第一首：直接自动开播，不再等用户按切歌
        val add1 = post("/api/queue/add" + token(), """{"song":${song("s1", "第一首")}}""")
        assertEquals(200, add1.code)
        val j1 = JSONObject(add1.body)
        assertTrue(j1.getBoolean("ok"))
        assertTrue("空闲首点应自动播放", j1.getBoolean("autoPlayed"))
        assertEquals("s1", j1.getJSONObject("state").getJSONObject("song").getString("id"))

        // 紧接着连点第二首（仍在拉起播放页的 6 秒宽限期）：进入待唱队列排队，不抢切第一首；重复点同一首不重复入队
        val add2 = post("/api/queue/add" + token(), """{"song":${song("s2", "第二首")}}""")
        assertFalse("启动宽限期内不抢切", JSONObject(add2.body).getBoolean("autoPlayed"))
        val dup2 = post("/api/queue/add" + token(), """{"song":${song("s2", "第二首")}}""")
        assertFalse(JSONObject(dup2.body).getBoolean("ok"))
        post("/api/queue/add" + token(), """{"song":${song("s3", "第三首")}}""")

        val state = JSONObject(get("/api/state" + token()).body)
        assertEquals(2, state.getJSONArray("queue").length())
        assertEquals("s2", state.getJSONArray("queue").getJSONObject(0).getString("id"))

        val top = post("/api/queue/top" + token(), """{"index":1}""")
        assertTrue(JSONObject(top.body).getBoolean("ok"))
        assertEquals(
            "第三首",
            JSONObject(top.body).getJSONObject("state").getJSONArray("queue").getJSONObject(0).getString("name")
        )

        val remove = post("/api/queue/remove" + token(), """{"index":0}""")
        assertTrue(JSONObject(remove.body).getBoolean("ok"))
        assertEquals(1, PlaybackHub.queueSnapshot().size)
        assertEquals("s2", PlaybackHub.queueSnapshot().first().id)
    }

    @Test
    fun controlActionsReachPlaybackHub() {
        post("/api/control" + token(), """{"action":"volume","value":42}""")
        assertEquals(42, PlaybackHub.state.volume)

        post("/api/control" + token(), """{"action":"key","value":99}""")
        assertEquals("升降调必须夹在 ±12", 12, PlaybackHub.state.key)

        post("/api/control" + token(), """{"action":"accompaniment","value":false}""")
        assertFalse(PlaybackHub.state.accompaniment)
    }

    @Test
    fun libraryAndSearchEndpointsAnswer() {
        com.ld.ktv.source.SourceManager.setCurrent("fivesing")
        val fav = post("/api/fav" + token(), """{"song":${song("f1", "收藏曲")}}""")
        assertEquals(200, fav.code)
        assertTrue(JSONObject(fav.body).getBoolean("ok"))

        val lib = get("/api/library?kind=fav" + "&" + token().removePrefix("?"))
        assertEquals(200, lib.code)
        assertTrue(lib.body.contains("收藏曲"))
    }

    @Test
    fun exitEndpointStopsServer() {
        val resp = post("/api/exit" + token(), "{}")
        assertEquals(200, resp.code)
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline && server.isRunning) Thread.sleep(30)
        assertFalse("退出后服务应关闭", server.isRunning)
    }

    @Test
    fun urlIsLanAddressWithToken() {
        val url: String = server.url
        assertTrue(url.startsWith("http://"))
        assertTrue("二维码地址必须带一次性 token", url.contains("t=${server.token}"))
        assertTrue("端口应为随机非零端口", server.port > 0)
    }
}
