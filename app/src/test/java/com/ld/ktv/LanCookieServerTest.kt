package com.ld.ktv

import com.ld.ktv.net.LanCookieServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
 * 局域网填 Cookie 服务：已去掉一次性 token 校验。
 *  - 局域网/本机直接打开根路径即出填写表单，不再 401
 *  - 提交 Cookie 不校验 token，直接回传给上层保存
 * （点歌台网页的 token 校验仍在 LanWebServerTest 覆盖）
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class LanCookieServerTest {

    private lateinit var server: LanCookieServer
    private var received: String? = null

    private class Resp(val code: Int, val body: String)

    @Before
    fun setUp() {
        received = null
        server = LanCookieServer("网易云", onCookie = { received = it })
        assertTrue("服务应能在本机随机端口启动", server.start())
    }

    @After
    fun tearDown() {
        server.stop()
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

    private fun postForm(path: String, form: Map<String, String>): Resp {
        val body = form.entries.joinToString("&") {
            "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
        }
        val conn = URL("http://127.0.0.1:${server.port}$path").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val respBody = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        return Resp(code, respBody)
    }

    @Test
    fun servesFormDirectlyWithoutToken() {
        val r = get("/")
        assertEquals(200, r.code)
        assertTrue("应返回 Cookie 填写表单", r.body.contains("textarea"))
        assertTrue("页面应提示粘贴 Cookie", r.body.contains("Cookie"))
    }

    @Test
    fun fillAcceptsCookieWithoutToken() {
        val r = postForm("/fill", mapOf("cookie" to "MUSIC_U=abc123; uid=1"))
        assertEquals(200, r.code)
        assertNotNull("提交的 Cookie 应回传给上层", received)
        assertEquals("MUSIC_U=abc123; uid=1", received)
    }
}
