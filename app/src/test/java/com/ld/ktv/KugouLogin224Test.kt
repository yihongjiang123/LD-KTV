package com.ld.ktv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.ld.ktv.net.LanCookieServer
import com.ld.ktv.source.KugouSession
import com.ld.ktv.source.KugouSource
import com.ld.ktv.source.QrState
import com.ld.ktv.util.Prefs
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KugouLogin224Test {

    @Before
    fun setUp() {
        Prefs.init(ApplicationProvider.getApplicationContext())
    }

    @Test
    fun compoundKugooUrlEncodedExtractsTokenUseridAppidAndNickname() {
        val raw = "Cookie: KuGoo=KugooID%3D2213041176%26t%3DAbCdEfToken123%26a_id%3D1014%26NickName%3D%25u0032%25u6797; kg_mid=12345678901234567890123456789012; kg_dfid=DFID123abc"
        val s = KugouSession.parse(raw)
        assertEquals("2213041176", s.userid)
        assertEquals("AbCdEfToken123", s.token)
        assertEquals("1014", s.appid)
        assertTrue(s.isWebToken)
        assertEquals("12345678901234567890123456789012", s.mid)
        assertEquals("DFID123abc", s.dfid)
        assertEquals("2林", s.nickname)
    }

    @Test
    fun flatTAndKugooIdCookieDefaultsToWebAppid1014() {
        val s = KugouSession.parse("t=webToken999888; KugooID=55667788; kg_mid=midValue12345")
        assertEquals("webToken999888", s.token)
        assertEquals("55667788", s.userid)
        assertEquals("1014", s.appid)
        assertEquals("midValue12345", s.mid)
    }

    @Test
    fun devtoolsTableCopyWithExtraColumnsKeepsCleanValue() {
        val row = "KuGoo\tKugooID=998877&t=TokInTable123&a_id=1014\t.kugou.com\t/\tSession\t39\t✓"
        val s = KugouSession.parse(row)
        assertEquals("998877", s.userid)
        assertEquals("TokInTable123", s.token)
        assertEquals("1014", s.appid)
    }

    @Test
    fun cookieEditorJsonExportIsSupported() {
        val json = """[{"name":"KuGoo","value":"KugooID%3D778899%26t%3DJsonToken777%26a_id%3D1014"},{"name":"kg_mid","value":"midjson123456"}]"""
        val s = KugouSession.parse(json)
        assertEquals("778899", s.userid)
        assertEquals("JsonToken777", s.token)
        assertEquals("midjson123456", s.mid)
    }

    @Test
    fun missingCredentialGivesActionableErrorMessage() {
        try {
            KugouSession.parse("KuGoo=plainvalue; kg_mid=abc")
            fail("缺少 token 应抛出异常")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("t="))
            assertTrue(e.message.orEmpty().contains("kugou.com"))
        }
    }

    @Test
    fun verifySavesSessionForV5UrlAndKeepsOldCookieOnFailure() {
        var crossCalled = 0
        val src = KugouSource { url, headers ->
            when {
                url.contains("gateway.kugou.com/v5/url") -> {
                    when {
                        url.contains("token=GoodTok12345") -> JSONObject().put("status", 1)
                            .put("url", org.json.JSONArray().put("http://fs.kugou.com/full.mp3")).put("timeLength", 200).toString()
                        url.contains("token=TrialTok12345") -> JSONObject().put("status", 1)
                            .put("url", org.json.JSONArray().put("http://fs.kugou.com/yp/clip/trial.mp3")).put("timeLength", 45).toString()
                        else -> JSONObject().put("status", 2).put("error_code", 20018).toString()
                    }
                }
                url.contains("/v1/cross/") -> {
                    crossCalled++
                    "var error_code =20017;"
                }
                else -> "{}"
            }
        }

        // 1) 正确复合 Cookie 通过并规范化保存
        val nick = src.saveCookieAndVerify("KuGoo=KugooID=123456&t=GoodTok12345&a_id=1014&NickName=%u5c0f%25u76db; kg_mid=mid1234567890")
        assertNotNull(nick)
        assertEquals("token=GoodTok12345; userid=123456; appid=1014; mid=mid1234567890", src.cookie())
        assertTrue(src.isLoggedIn())

        // 2) 试听片段 URL 不算全曲解锁：校验失败且不覆盖旧 Cookie
        try {
            src.saveCookieAndVerify("token=TrialTok12345; userid=999999; appid=1005")
            fail("只有试听片段不应通过 VIP 校验")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals("token=GoodTok12345; userid=123456; appid=1014; mid=mid1234567890", src.cookie())

        // 3) 网页 token 已失效：cross 返回 20017，错误文案明确指出登录态失效
        try {
            src.saveCookieAndVerify("token=ExpiredTok123; userid=999999; appid=1014")
            fail("失效 token 不应通过校验")
        } catch (e: IllegalArgumentException) {
            assertTrue("应提示登录态失效，实际：${e.message}", e.message.orEmpty().contains("登录态已失效"))
        }
        assertEquals(1, crossCalled)
        // 旧 Cookie 仍然保留
        assertTrue(src.cookie().orEmpty().contains("GoodTok12345"))
    }

    @Test
    fun playbackUsesGatewayV5UrlWithSessionAndFiltersTrialUrls() {
        val requested = mutableListOf<String>()
        val src = KugouSource { url, headers ->
            requested.add(url)
            when {
                url.contains("songsearch.kugou.com") -> JSONObject().put("data", JSONObject().put("lists",
                    org.json.JSONArray()
                        .put(JSONObject().put("FileHash", "hash1111").put("SongName", "测试伴奏").put("SingerName", "歌手").put("Duration", 200).put("PayType", 0))
                )).toString()
                url.contains("gateway.kugou.com/v5/url") -> {
                    JSONObject().put("status", 1)
                        .put("url", org.json.JSONArray()
                            .put("http://fs.kugou.com/yp/clip/preview.mp3")
                            .put("http://fs.kugou.com/full128.mp3"))
                        .put("timeLength", 200).toString()
                }
                else -> "{}"
            }
        }
        val s = KugouSession.forAppToken("AppTok123456", "8888", "mid1234567890")
        src.saveCookieAndVerify("token=${s.token}; userid=${s.userid}; appid=1005; mid=${s.mid}")
        val t = src.accompaniment(com.ld.ktv.data.Song("kugou", "orig", "测试", "歌手"))
        assertNotNull(t)
        assertEquals("http://fs.kugou.com/full128.mp3", t!!.url)
        assertFalse(t.url.contains("/yp/clip/"))
        assertTrue(requested.any { it.contains("gateway.kugou.com/v5/url") && it.contains("srcappid") == false })
    }

    @Test
    fun qrLoginCreatePollAndConfirmSavesAppToken() {
        var statusToReturn = 1
        var keyGenerated = 0
        val src = KugouSource { url, _ ->
            when {
                url.contains("login-user.kugou.com/v2/qrcode?") -> {
                    keyGenerated++
                    JSONObject().put("status", 1).put("error_code", 0)
                        .put("data", JSONObject().put("qrcode", "abcd1234efgh5678key")).toString()
                }
                url.contains("login-user.kugou.com/v2/get_userinfo_qrcode") -> {
                    val data = JSONObject().put("status", statusToReturn)
                    if (statusToReturn == 4) {
                        data.put("token", "QrToken123456789").put("userid", "24681012")
                    }
                    JSONObject().put("status", 1).put("error_code", 0).put("data", data).toString()
                }
                else -> "{}"
            }
        }
        val handle = src.qrCreate()
        assertEquals(1, keyGenerated)
        assertTrue(handle.payload.contains("qrcode=abcd1234efgh5678key"))

        assertEquals(QrState.WAITING, src.qrPoll(handle).state)
        statusToReturn = 2
        assertEquals(QrState.SCANNED, src.qrPoll(handle).state)
        statusToReturn = 0
        assertEquals(QrState.EXPIRED, src.qrPoll(handle).state)

        statusToReturn = 4
        val ok = src.qrPoll(handle)
        assertEquals(QrState.CONFIRMED, ok.state)
        assertTrue(src.isLoggedIn())
        val saved = KugouSession.parse(src.cookie()!!)
        assertEquals("QrToken123456789", saved.token)
        assertEquals("24681012", saved.userid)
        assertEquals("1005", saved.appid)
        assertFalse(saved.isWebToken)
        src.clearLogin()
        assertFalse(src.isLoggedIn())
    }

    @Test
    fun lanCookieServerVerifyFailureKeepsServerAliveForRetry() {
        var verifyCount = 0
        val server = LanCookieServer(
            sourceLabel = "酷狗音乐",
            onCookie = {},
            verifyAndSave = { cookie ->
                verifyCount++
                if (cookie.contains("bad")) Result.failure(IllegalArgumentException("测试原因：token 无效"))
                else Result.success("测试VIP")
            }
        )
        assertTrue(server.start())
        try {
            // 第一次提交失败：返回错误提示和表单，服务不关闭
            val r1 = postForm(server.port, mapOf("cookie" to "badtoken"))
            assertEquals(200, r1.first)
            assertTrue(r1.second.contains("校验未通过"))
            assertTrue(r1.second.contains("测试原因：token 无效"))
            assertTrue(r1.second.contains("<textarea"))
            assertTrue(server.isRunning)

            // 第二次提交正确 Cookie：直接成功，无需重新生成链接
            val r2 = postForm(server.port, mapOf("cookie" to "goodtoken"))
            assertEquals(200, r2.first)
            assertTrue(r2.second.contains("校验通过：测试VIP"))
            assertEquals(2, verifyCount)
        } finally {
            server.stop()
        }
    }

    private fun postForm(port: Int, form: Map<String, String>): Pair<Int, String> {
        val body = form.entries.joinToString("&") {
            "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
        }
        val conn = URL("http://127.0.0.1:$port/fill").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 5000
        conn.readTimeout = 10000
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        return code to text
    }

    @Test
    fun lyricByHashRejectsWrongSingerCollisionAndPicksMatching() {
        val lrcGood = "[00:10.00]都不必隐藏\n[00:15.00]你破旧的玩偶\n"
        val lrcBad = "[00:10.00]错误歌手的词\n[00:15.00]不该出现\n"
        val src = KugouSource { url, _ ->
            when {
                url.contains("kugou.com/search") -> JSONObject().put("candidates", org.json.JSONArray()
                    .put(JSONObject().put("id", "C_BAD").put("accesskey", "K_BAD").put("singer", "苏洛洛").put("song", "孤勇者").put("duration", 256700))
                    .put(JSONObject().put("id", "C_OK").put("accesskey", "K_OK").put("singer", "咻咻满").put("song", "孤勇者").put("duration", 256800))
                ).toString()
                url.contains("id=C_OK") -> JSONObject().put("content", android.util.Base64.encodeToString(lrcGood.toByteArray(), android.util.Base64.NO_WRAP)).toString()
                url.contains("id=C_BAD") -> JSONObject().put("content", android.util.Base64.encodeToString(lrcBad.toByteArray(), android.util.Base64.NO_WRAP)).toString()
                else -> "{}"
            }
        }
        val ly = src.lyricByHash("ae8e3021", expectedSinger = "咻咻满", targetDurationMs = 256800)
        assertNotNull(ly)
        assertEquals(listOf("都不必隐藏", "你破旧的玩偶"), ly!!.lines.map { it.text })

        // 若只有他人候选，则拒绝返回错词
        val onlyBad = KugouSource { url, _ ->
            if (url.contains("kugou.com/search")) JSONObject().put("candidates", org.json.JSONArray()
                .put(JSONObject().put("id", "C_BAD").put("accesskey", "K_BAD").put("singer", "苏洛洛").put("duration", 256700))).toString()
            else "{}"
        }
        assertNull(onlyBad.lyricByHash("ae8e3021", expectedSinger = "咻咻满"))
    }

    @Test
    fun lyricForUsesKugouSongFileHashOfficialLrcBeforeKeywordLyricSearch() {
        val lrc = "[00:01.00]风到这里就是黏\n[00:08.00]粘住过客的思念\n[00:15.00]雨到了这里缠成线\n[00:22.00]缠着我们流连人世间\n"
        val urls = mutableListOf<String>()
        val src = KugouSource { url, _ ->
            urls.add(url)
            when {
                url.contains("songsearch.kugou.com") -> JSONObject().put("data", JSONObject().put("lists", org.json.JSONArray()
                    .put(JSONObject().put("FileHash", "b83dbb8e3dd3fcf86bf32690b91547f5").put("SongName", "江南").put("SingerName", "林俊杰").put("Duration", 268).put("PayType", 3))
                )).toString()
                url.contains("kugou.com/search") && url.contains("hash=b83dbb8e") -> JSONObject().put("candidates", org.json.JSONArray()
                    .put(JSONObject().put("id", "LJ").put("accesskey", "AK").put("singer", "林俊杰").put("song", "江南").put("duration", 268115))).toString()
                url.contains("kugou.com/download") -> JSONObject()
                    .put("content", android.util.Base64.encodeToString(lrc.toByteArray(), android.util.Base64.NO_WRAP)).toString()
                else -> "{}"
            }
        }
        val ly = src.lyricFor("江南", "林俊杰", 268_000L)
        assertNotNull(ly)
        assertEquals(4, ly!!.lines.size)
        assertTrue(urls.any { it.contains("hash=b83dbb8e") })
        assertFalse(
            "优先原曲 FileHash 命中后不应再搜关键词歌词库",
            urls.any { (it.contains("krcs.kugou.com/search") || it.contains("lyrics.kugou.com/search")) && it.contains("keyword=") }
        )
    }
}
