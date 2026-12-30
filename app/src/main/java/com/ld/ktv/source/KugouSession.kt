package com.ld.ktv.source

import com.ld.ktv.util.CookieNormalizer
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * 酷狗登录会话凭证解析与规范化。
 *
 * 支持用户常见的所有粘贴姿势：
 *  1. 请求头整串：Cookie: KuGoo=...; KugooID=...; kg_mid=...
 *  2. 官网复合 KuGoo Cookie：KuGoo=KugooID=123&t=TOKEN&a_id=1014（或整体 URL 编码）
 *     —— token 实际藏在 KuGoo 值的 t= 子字段里，appid 在 a_id 里
 *  3. 扁平登录字段：token=...; userid=... 或 t=...; KugooID=...
 *  4. DevTools Application 表格复制（Tab 分隔，含后续 Domain/Path 列）
 *  5. Cookie-Editor 等 JSON 导出：[{"name":"...","value":"..."}] / {"cookies":[...]} / {"k":"v"}
 *
 * 规范化后统一存成 "token=...; userid=...; appid=...; mid=..."，供 /v5/url 网关签名取链使用。
 */
data class KugouSession(
    val token: String,
    val userid: String,
    val appid: String,
    val mid: String,
    val dfid: String? = null,
    val ct: String? = null,
    val vipToken: String? = null,
    val nickname: String? = null
) {
    val isWebToken: Boolean get() = appid != "1005"

    fun toCookieString(): String = buildString {
        append("token=").append(token)
        append("; userid=").append(userid)
        append("; appid=").append(appid)
        append("; mid=").append(mid)
        if (!dfid.isNullOrBlank()) append("; dfid=").append(dfid)
        if (!ct.isNullOrBlank()) append("; ct=").append(ct)
        if (!vipToken.isNullOrBlank()) append("; vip_token=").append(vipToken)
    }

    companion object {
        private val TOKEN_REGEX = Regex("[A-Za-z0-9_-]{6,1024}")
        private val USERID_REGEX = Regex("[1-9][0-9]{0,19}")
        private val APPID_REGEX = Regex("[0-9]{3,6}")
        private val MID_REGEX = Regex("[A-Za-z0-9-]{1,64}")

        /** 扫码登录返回的是 App 作用域 token（appid=1005）。 */
        fun forAppToken(token: String, userid: String, mid: String, nickname: String? = null): KugouSession {
            require(TOKEN_REGEX.matches(token)) { "登录返回的 token 格式异常" }
            require(USERID_REGEX.matches(userid)) { "登录返回的 userid 格式异常" }
            return KugouSession(token = token, userid = userid, appid = "1005", mid = mid, nickname = nickname)
        }

        fun parse(raw: String): KugouSession {
            val text = raw.trim().replace("﻿", "")
            if (text.isBlank()) throw IllegalArgumentException("Cookie 内容是空的，请粘贴完整 Cookie")

            val pairs: List<Pair<String, String>> =
                if (text.startsWith("[") || text.startsWith("{")) {
                    parseJsonPairs(text) ?: splitHeaderPairs(CookieNormalizer.normalize(text))
                } else {
                    splitHeaderPairs(CookieNormalizer.normalize(text))
                }

            val fields = LinkedHashMap<String, String>()
            var nickname: String? = null
            var fromWebToken = false
            var explicitAppid: String? = null

            fun putField(canon: String, rawVal: String) {
                val clean = decodeValue(rawVal).substringBefore('\t').trim().trim('"')
                if (clean.isEmpty()) return
                if (canon == "appid") {
                    if (APPID_REGEX.matches(clean)) explicitAppid = clean
                    return
                }
                // 同名字段保留第一个非空值，避免 KuGoo 外层和子字段冲突时把正确值冲掉
                if (!fields.containsKey(canon)) fields[canon] = clean
            }

            for ((rawName, rawValue) in pairs) {
                val name = rawName.trim()
                val value = rawValue.trim()
                if (name.equals("KuGoo", ignoreCase = true)) {
                    val unpacked = unpackCompound(value)
                    val inner = unpacked.first
                    if (inner.containsKey("t")) fromWebToken = true
                    nickname = unpacked.second ?: nickname
                    inner.forEach { (k, v) ->
                        when (k) {
                            "appid" -> putField("appid", v)
                            else -> putField(k, v)
                        }
                    }
                    continue
                }
                if (name == "t") fromWebToken = true
                val canon = canonicalKey(name)
                if (canon == "appid") {
                    putField("appid", value)
                } else if (canon != null) {
                    putField(canon, value)
                }
            }

            val token = fields["token"].orEmpty().trim()
            val userid = fields["userid"].orEmpty().trim()
            if (!TOKEN_REGEX.matches(token) || !USERID_REGEX.matches(userid)) {
                val missing = buildList {
                    if (!TOKEN_REGEX.matches(token)) add("token（或 KuGoo 里的 t=）")
                    if (!USERID_REGEX.matches(userid)) add("userid（或 KugooID=）")
                }.joinToString(" 和 ")
                throw IllegalArgumentException("Cookie 里没识别到有效的登录字段：$missing。请确认是在已登录酷狗账号的 kugou.com 页面复制完整 Cookie")
            }
            if (userid.toLongOrNull() == null || userid.toLong() <= 0L) {
                throw IllegalArgumentException("Cookie 里的 KugooID/userid 格式不正确，请重新复制")
            }
            val appid = explicitAppid ?: if (fromWebToken) "1014" else "1005"
            val mid = fields["mid"]?.takeIf { MID_REGEX.matches(it) } ?: md5Hex("ldktv-kg-mid:$userid")
            return KugouSession(
                token = token,
                userid = userid,
                appid = appid,
                mid = mid,
                dfid = fields["dfid"]?.takeIf { it.isNotBlank() },
                ct = fields["ct"]?.takeIf { it.matches(Regex("[0-9]{1,12}")) },
                vipToken = fields["vip_token"]?.takeIf { it.isNotBlank() },
                nickname = nickname?.takeIf { it.isNotBlank() }?.take(32)
            )
        }

        private fun splitHeaderPairs(header: String): List<Pair<String, String>> =
            header.split(';').mapNotNull { seg ->
                val s = seg.trim()
                val i = s.indexOf('=')
                if (i <= 0) null else s.substring(0, i) to s.substring(i + 1)
            }

        private fun parseJsonPairs(text: String): List<Pair<String, String>>? = runCatching {
            val t = text.trim()
            val arr: JSONArray? = when {
                t.startsWith("[") -> JSONArray(t)
                t.startsWith("{") -> JSONObject(t).optJSONArray("cookies")
                else -> null
            }
            if (arr != null) {
                val out = ArrayList<Pair<String, String>>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val n = o.optString("name")
                    val v = if (o.has("value") && !o.isNull("value")) o.get("value").toString() else ""
                    if (n.isNotBlank() && v.isNotBlank()) out.add(n to v)
                }
                return@runCatching if (out.isEmpty()) null else out
            }
            val obj = JSONObject(t)
            val keys = obj.keys()
            val out = ArrayList<Pair<String, String>>()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k)
                if (k.isNotBlank() && v.isNotBlank()) out.add(k to v)
            }
            out.ifEmpty { null }
        }.getOrNull()

        /** 解开 KuGoo=KugooID=...&t=...&NickName=... 复合结构；返回 字段表 to 昵称。 */
        private fun unpackCompound(value: String): Pair<Map<String, String>, String?> {
            var v = value.trim()
            if (!v.contains("=") && v.contains("%3D", ignoreCase = true)) v = decodeValue(v)
            val out = LinkedHashMap<String, String>()
            var nick: String? = null
            for (seg in v.split('&')) {
                val i = seg.indexOf('=')
                if (i <= 0) continue
                val name = seg.substring(0, i).trim()
                val rawVal = seg.substring(i + 1).substringBefore('\t').trim()
                if (name == "NickName") {
                    val decoded = decodeProfile(rawVal)
                    if (decoded.isNotBlank()) nick = decoded
                    continue
                }
                val canon = canonicalKey(name) ?: continue
                val decoded = decodeValue(rawVal)
                if (decoded.isNotBlank() && !out.containsKey(canon)) out[canon] = decoded
            }
            return out to nick
        }

        private fun canonicalKey(name: String): String? = when {
            name.equals("KugooID", ignoreCase = true) || name.equals("userid", ignoreCase = true) -> "userid"
            name == "t" || name.equals("token", ignoreCase = true) -> "token"
            name.equals("a_id", ignoreCase = true) || name.equals("appid", ignoreCase = true) -> "appid"
            name == "kg_mid" || name == "KUGOU_API_MID" || name.equals("mid", ignoreCase = true) -> "mid"
            name == "kg_dfid" || name.equals("dfid", ignoreCase = true) -> "dfid"
            name.equals("ct", ignoreCase = true) -> "ct"
            name.equals("vip_token", ignoreCase = true) -> "vip_token"
            else -> null
        }

        /** 解码 URL 转义；保护 + 号，兼容 %uXXXX 旧式转义，失败安全回退原文。 */
        private fun decodeValue(value: String): String {
            val v = value.replace("+", "%2B")
            val unUnicode = Regex("%u([0-9a-fA-F]{4})").replace(v) { m ->
                m.groupValues[1].toInt(16).toChar().toString()
            }
            return runCatching { URLDecoder.decode(unUnicode, "UTF-8") }.getOrDefault(value)
        }

        private fun decodeProfile(value: String): String {
            val withChar = Regex("%u([0-9a-fA-F]{4})").replace(value) { m ->
                m.groupValues[1].toInt(16).toChar().toString()
            }
            return runCatching { URLDecoder.decode(withChar.replace("+", "%2B"), "UTF-8") }.getOrDefault(withChar)
                .replace(Regex("[\\p{Cntrl}§]"), "")
                .trim()
        }

        internal fun md5Hex(s: String): String {
            val md = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            return md.joinToString("") { "%02x".format(it) }
        }
    }
}
