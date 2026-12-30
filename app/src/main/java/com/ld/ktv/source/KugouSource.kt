package com.ld.ktv.source

import android.util.Base64
import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.net.HttpError
import com.ld.ktv.util.CookieVault
import com.ld.ktv.util.DiagLog
import com.ld.ktv.util.Prefs
import org.json.JSONObject
import java.net.URLEncoder
import java.util.TreeMap

/**
 * 酷狗音乐源（2.2.4 网关取链 + VIP Cookie/扫码登录版）：
 *  - 搜索双池轮换：A = songsearch.kugou.com（HTTPS，WebFilter 搜索池）优先，B = mobilecdn.kugou.com 靠后；
 *    任一池触发风控/限流/超时即进入冷却，冷却期内 0ms 跳过直接走另一池。
 *  - 取链双池：A = gateway.kugou.com/v5/url（带 Android/Web 签名与 signKey，支持 token+userid 解锁 VIP，自动剔除试听片段）；
 *    B = https://trackercdn.kugou.com/i/v2/（独立取链服务，一次下发多个独立 CDN 镜像域名）。
 *  - 登录双通道：官方 App 扫码（login-user.kugou.com 出码/轮询）或网页/手机 Cookie（自动解包 KuGoo 复合字段里的 t/KugooID）；
 *    统一通过 /v5/url 实测 VIP 探针曲全曲地址后才保存。
 *  - 伴奏规则定稿：酷狗内不套钢琴/歌手/时长门槛，按搜索原顺序取第一个能出播放地址的条目；
 *    伴奏 LRC 直接按伴奏音频自身 hash 拉配套歌词（fcg lyrics hash 接口），失败再按歌手+时长匹配。
 */
class KugouSource(
    private val httpGetOverride: ((url: String, headers: Map<String, String>) -> String)? = null
) : MusicSource {

    override val id: String = "kugou"
    override val label: String = "酷狗音乐"

    private val referer = "https://www.kugou.com/"
    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    @Volatile private var cachedCookie: String? = null
    private val rateLock = Any()
    @Volatile private var lastHttpAtMs = 0L

    // 各通道独立冷却截止时间（实例级：SourceManager 单例跨歌共享；单测各实例互不污染）
    @Volatile private var cooldownSearchV2Until = 0L
    @Volatile private var cooldownSearchMcdnUntil = 0L
    @Volatile private var cooldownGatewayUntil = 0L
    @Volatile private var cooldownTrackerUntil = 0L

    private val cacheLock = Any()
    private val accompCache = LinkedHashMap<String, Pair<Long, Track>>(4, 0.75f, true)

    private fun currentCookie(): String? {
        cachedCookie?.let { return it }
        val c = CookieVault.load(id)?.takeIf { it.isNotBlank() }
        cachedCookie = c
        return c
    }

    private fun headers(withCookie: Boolean = true): Map<String, String> {
        val h = linkedMapOf("User-Agent" to ua, "Referer" to referer)
        if (withCookie) currentCookie()?.takeIf { it.isNotBlank() }?.let { h["Cookie"] = it }
        return h
    }

    private fun get(
        url: String,
        connectTimeoutMs: Int = HTTP_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = HTTP_READ_TIMEOUT_MS,
        withCookie: Boolean = true,
        preferDirect: Boolean = false
    ): String {
        if (httpGetOverride == null && isRobolectricEnv()) return "{}"
        val h = headers(withCookie)
        return httpGetOverride?.invoke(url, h) ?: run {
            throttle()
            if (preferDirect) Http.getDirect(url, h, connectTimeoutMs, readTimeoutMs)
            else Http.get(url, h, connectTimeoutMs, readTimeoutMs)
        }
    }

    /** 主动取消/线程中断/OkHttp Canceled 不算网络故障，绝不能据此把通道打入冷却。 */
    private fun isCancellationThrowable(e: Throwable): Boolean {
        val msg = e.message.orEmpty()
        return e is InterruptedException || e is java.io.InterruptedIOException ||
            Thread.currentThread().isInterrupted ||
            e.cause is InterruptedException || e.cause is java.io.InterruptedIOException ||
            msg.contains("Canceled", ignoreCase = true) || msg.contains("cancelled", ignoreCase = true)
    }

    private fun getWithHeaders(
        url: String,
        extraHeaders: Map<String, String>,
        connectTimeoutMs: Int = HTTP_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = HTTP_READ_TIMEOUT_MS
    ): String {
        if (httpGetOverride == null && isRobolectricEnv()) return "{}"
        val h = linkedMapOf("User-Agent" to ua, "Referer" to referer)
        h.putAll(extraHeaders)
        return httpGetOverride?.invoke(url, h) ?: run {
            throttle()
            Http.get(url, h, connectTimeoutMs, readTimeoutMs)
        }
    }

    private fun currentSession(): KugouSession? {
        val c = currentCookie()?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { KugouSession.parse(c) }.getOrNull()
    }

    private fun throttle() {
        synchronized(rateLock) {
            val wait = lastHttpAtMs + MIN_HTTP_INTERVAL_MS - System.currentTimeMillis()
            if (wait > 0L) {
                try { Thread.sleep(wait) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
            lastHttpAtMs = System.currentTimeMillis()
        }
    }

    override fun cookie(): String? = currentCookie()
    override fun isLoggedIn(): Boolean = !currentCookie().isNullOrBlank()
    override fun nickname(): String? = Prefs.nickname(id)

    override fun saveCookieAndVerify(cookie: String): String? {
        val session = KugouSession.parse(cookie)
        cooldownGatewayUntil = 0L

        // 终审：用该登录态在网关 /v5/url 实取 VIP 探针曲（林俊杰 江南）全曲地址
        val probe = runCatching { fetchGatewayPlayInfo(VIP_PROBE_HASH, session) }.getOrNull()
        if (probe != null && probe.statusOk && isFullPlayableUrl(probe.url)) {
            val nick = session.nickname ?: "酷狗VIP"
            persistSession(session, nick)
            return nick
        }

        // 未解锁：用 cross 换票接口进一步区分「token 失效」还是「账号/曲库权益问题」，给出准确提示
        val diagCode = if (session.isWebToken) probeCrossErrorCode(session) else null
        if (session.token.isBlank() || session.userid.isBlank()) {
            throw IllegalArgumentException("Cookie 缺少有效 token 或 userid，请重新复制完整 Cookie")
        }
        val reason = when {
            probe?.errCode in setOf(20017, 20018, 11002) || diagCode in setOf(20017, 20018) ->
                "登录态已失效或不属于当前平台（错误码 ${probe?.errCode ?: diagCode}）。请重新登录 kugou.com 后复制最新 Cookie，或直接用左侧「酷狗 App 扫码」"
            probe == null ->
                "校验请求超时或网络异常，请检查电视网络后重试（也可改用左侧 App 扫码登录）"
            else -> {
                val biz = probe.errorMsg.takeIf { it.isNotBlank() && it != "null" }
                val detail = if (biz != null) "，提示：$biz" else ""
                "Cookie 已识别（账号 ID ${session.userid}），但未解锁 VIP 探针曲$detail。请确认该账号已开通酷狗豪华 VIP 且 Cookie 未过期"
            }
        }
        DiagLog.w("KUGOU_LOGIN_FAIL", "cookie verify failed userId=${session.userid} errCode=${probe?.errCode} diag=$diagCode")
        throw IllegalArgumentException(reason)
    }

    private fun persistSession(session: KugouSession, nickname: String) {
        val stored = session.toCookieString()
        CookieVault.save(id, stored)
        cachedCookie = stored
        Prefs.setNickname(id, nickname)
        synchronized(cacheLock) { accompCache.clear() }
        cooldownGatewayUntil = 0L
        cooldownSearchV2Until = 0L
        cooldownSearchMcdnUntil = 0L
        cooldownTrackerUntil = 0L
        DiagLog.i("KUGOU_LOGIN_OK", "酷狗登录态校验通过 appid=${session.appid} nickname=$nickname")
    }

    /** 网页 token 换票预检（仅用于诊断）：body 为空或 error_code=0 视为有效，返回非 0 错误码。 */
    private fun probeCrossErrorCode(session: KugouSession): Int? {
        val params = linkedMapOf(
            "a_id" to session.appid,
            "userid" to session.userid,
            "t" to session.token,
            "ct" to (session.ct ?: (System.currentTimeMillis() / 1000L).toString()),
            "callback" to "",
            "domain" to "kugou.com",
            "midname" to "kg_mid",
            "days" to "365",
            "mid" to session.mid
        )
        val url = "https://login-user.kugou.com/v1/cross/?" + encodeQuery(params)
        val body = runCatching {
            getWithHeaders(url, mapOf("Cookie" to session.toCookieString()))
        }.getOrNull() ?: return null
        val m = Regex("""(?:var\s+)?error_code\s*=\s*([0-9]{1,9})\s*;?""").find(body.trim()) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    override fun clearLogin() {
        cachedCookie = null
        CookieVault.clear(id)
        Prefs.setNickname(id, null)
        synchronized(cacheLock) { accompCache.clear() }
    }

    // ---------------- 双池搜索 ----------------

    internal data class KgSearchItem(
        val hash: String,
        val title: String,
        val singer: String,
        val album: String,
        val durationSec: Long,
        val payType: Int,
        val songOriginal: String,
        val mvhash: String
    )

    private fun parseSearchItemsByChannel(channel: String, body: String): List<KgSearchItem> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val out = ArrayList<KgSearchItem>()
        if (channel == "v2") {
            val arr = root.optJSONObject("data")?.optJSONArray("lists") ?: return emptyList()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val hash = o.optString("FileHash").trim().lowercase()
                if (hash.isEmpty()) continue
                out.add(
                    KgSearchItem(
                        hash = hash,
                        title = stripHtml(o.optString("SongName")),
                        singer = stripHtml(o.optString("SingerName")),
                        album = stripHtml(o.optString("AlbumName")),
                        durationSec = o.optLong("Duration", 0L),
                        payType = o.optInt("PayType", 0),
                        songOriginal = stripHtml(o.optString("SongNameOriginal")).ifBlank {
                            o.optString("SongName").replace(Regex("<[^>]+>"), "").substringBefore(" (").substringBefore("（").trim()
                        },
                        mvhash = o.optString("MvHash").trim().lowercase()
                    )
                )
            }
        } else {
            val arr = root.optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val hash = o.optString("hash").trim().lowercase()
                if (hash.isEmpty()) continue
                out.add(
                    KgSearchItem(
                        hash = hash,
                        title = stripHtml(o.optString("songname")),
                        singer = stripHtml(o.optString("singername")),
                        album = stripHtml(o.optString("album_name")),
                        durationSec = o.optLong("duration", 0L),
                        payType = o.optInt("pay_type", 0),
                        songOriginal = stripHtml(o.optString("songname_original")),
                        mvhash = o.optString("mvhash").trim().lowercase()
                    )
                )
            }
        }
        return out
    }

    private fun searchUrlFor(channel: String, kw: String, n: Int): String {
        val enc = URLEncoder.encode(kw, "UTF-8")
        return if (channel == "v2") {
            "https://songsearch.kugou.com/song_search_v2?format=json&keyword=$enc&page=1&pagesize=$n&userid=-1&clientver=&platform=WebFilter&tag=" +
                URLEncoder.encode("酷狗音乐", "UTF-8") + "&filter=2&iscorrection=1&privilege_filter=0"
        } else {
            "http://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword=$enc&page=1&pagesize=$n&showtype=1"
        }
    }

    private fun cooldownLeftMs(channel: String): Long {
        val until = when (channel) {
            "v2" -> cooldownSearchV2Until
            "mcdn" -> cooldownSearchMcdnUntil
            "gw" -> cooldownGatewayUntil
            else -> cooldownTrackerUntil
        }
        return until - System.currentTimeMillis()
    }

    private fun markCooldown(channel: String, durationMs: Long, reason: String) {
        val until = System.currentTimeMillis() + durationMs
        when (channel) {
            "v2" -> cooldownSearchV2Until = until
            "mcdn" -> cooldownSearchMcdnUntil = until
            "gw" -> cooldownGatewayUntil = until
            else -> cooldownTrackerUntil = until
        }
        DiagLog.w("KUGOU_CHANNEL_COOLDOWN", "channel=$channel cooldownMs=$durationMs reason=$reason")
    }

    /**
     * 双池搜索：主池 songsearch_v2（HTTPS）优先，副池 mobilecdn 靠后。
     * 风控信号立即冷却该池并当场切到另一池（同一次调用内完成，用户无感）；两池都冷却直接秒回空列表。
     */
    private fun searchRaw(keyword: String, pagesize: Int): List<KgSearchItem> =
        searchRawInternal(keyword, pagesize, false)

    private fun searchRawInternal(keyword: String, pagesize: Int, preferDirect: Boolean): List<KgSearchItem> {
        val n = pagesize.coerceIn(1, 30)
        val channels = listOf("v2", "mcdn")
        for (channel in channels) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
            val cd = cooldownLeftMs(channel)
            if (cd > 0L) {
                DiagLog.i("KUGOU_SEARCH_COOL_SKIP", "channel=$channel 冷却中剩余${cd}ms直接跳过（0网络请求）")
                continue
            }
            val t0 = System.currentTimeMillis()
            try {
                val body = get(
                    searchUrlFor(channel, keyword, n),
                    connectTimeoutMs = if (preferDirect) 2_500 else HTTP_CONNECT_TIMEOUT_MS,
                    readTimeoutMs = if (preferDirect) 4_000 else HTTP_READ_TIMEOUT_MS,
                    preferDirect = preferDirect
                )
                if (isRiskBody(body)) {
                    markCooldown(channel, SEARCH_RISK_COOLDOWN_MS, "search risk body: ${body.take(80)}")
                    continue
                }
                val list = parseSearchItemsByChannel(channel, body)
                if (list.isNotEmpty()) {
                    DiagLog.i("KUGOU_SEARCH_OK", "channel=$channel kw=$keyword items=${list.size} costMs=${System.currentTimeMillis() - t0}")
                    return list
                }
                // 空结果：若不是风控（已由上面排除），尝试下一池兜底（不同池索引覆盖略有差异）
                DiagLog.i("KUGOU_SEARCH_EMPTY", "channel=$channel kw=$keyword 空结果，尝试下一搜索池")
            } catch (e: Throwable) {
                if (isCancellationThrowable(e)) throw e
                if (e is HttpError && e.code in setOf(403, 429, 503)) {
                    markCooldown(channel, SEARCH_RISK_COOLDOWN_MS, "HTTP ${e.code}")
                } else {
                    // 网络超时/断连：给该池 20s 短冷却，本首歌当场切另一池，避免每首都白等超时
                    markCooldown(channel, NETWORK_FAIL_COOLDOWN_MS, "${e.javaClass.simpleName}:${e.message?.take(60)}")
                }
                DiagLog.w("KUGOU_SEARCH_EX", "channel=$channel costMs=${System.currentTimeMillis() - t0} ex=${e.javaClass.simpleName}:${e.message}")
            }
        }
        return emptyList()
    }

    override fun search(keyword: String, limit: Int): List<Song> {
        val kw = SongMatch.normalizedSearchTitle(keyword)
        if (kw.isBlank()) return emptyList()
        return searchRaw(kw, limit.coerceIn(1, 30)).take(limit.coerceIn(1, 30)).map { item ->
            val extra = linkedMapOf(
                "hash" to item.hash,
                "payType" to item.payType.toString(),
                "songnameOriginal" to item.songOriginal
            )
            if (item.mvhash.isNotBlank()) extra["mvhash"] = item.mvhash
            Song(
                sourceId = id, id = item.hash, name = item.title, singer = item.singer,
                album = item.album, durationMs = item.durationSec * 1_000L, extra = extra
            )
        }
    }

    // ---------------- 伴奏与双池取链 ----------------

    private data class PlayInfo(
        val url: String,
        val timeLengthSec: Long,
        val statusOk: Boolean,
        val errorMsg: String,
        val imgUrl: String = "",
        val urls: List<String> = listOf(url),
        val errCode: Int = 0
    )

    private fun encodeQuery(params: Map<String, String>): String =
        params.entries.joinToString("&") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
        }

    private fun webSignature(params: Map<String, String>): String {
        val sorted = params.entries.sortedBy { it.key }.joinToString("") { "${it.key}=${it.value}" }
        return md5Hex(WEB_SIGN_SALT + sorted + WEB_SIGN_SALT)
    }

    private fun androidSignature(params: Map<String, String>): String {
        val sorted = params.entries.sortedBy { it.key }.joinToString("") { "${it.key}=${it.value}" }
        return md5Hex(ANDROID_SIGN_SALT + sorted + ANDROID_SIGN_SALT)
    }

    private fun isFullPlayableUrl(u: String): Boolean =
        u.startsWith("http") && !u.contains("/yp/clip/") && !u.contains("/yp/preview/")

    /**
     * A 池：gateway.kugou.com/v5/url（带签名 + signKey）。
     * 有登录态时带 token/userid 解锁 VIP；无登录态时仅出免费曲。试听片段 URL 一律剔除。
     */
    private fun fetchGatewayPlayInfo(hash: String, session: KugouSession?): PlayInfo? {
        val h = hash.lowercase()
        val now = (System.currentTimeMillis() / 1000L).toString()
        val appid = session?.appid ?: "1005"
        val web = appid != "1005"
        val mid = session?.mid ?: GUEST_MID
        val userid = session?.userid ?: "0"
        val dfid = session?.dfid?.takeIf { it.isNotBlank() } ?: "-"

        val params = TreeMap<String, String>()
        params["appid"] = appid
        params["clientver"] = if (web) "1000" else "20489"
        params["clienttime"] = now
        params["mid"] = mid
        params["dfid"] = dfid
        params["uuid"] = if (web) mid else "-"
        if (web) params["srcappid"] = "2919"
        if (session != null) {
            params["userid"] = userid
            params["token"] = session.token
        }
        params.putAll(
            mapOf(
                "hash" to h,
                "key" to md5Hex(h + KEY_SIGN_SALT + appid + mid + userid),
                "quality" to "128",
                "pid" to "2",
                "cmd" to "26",
                "behavior" to "play",
                "IsFreePart" to "0",
                "album_id" to "0",
                "album_audio_id" to "0",
                "ssa_flag" to "is_fromtrack",
                "version" to "11430",
                "clientver" to "11430",
                "pidversion" to "3001",
                "area_code" to "1"
            )
        )
        params["signature"] = if (web) webSignature(params) else androidSignature(params)

        val url = "https://gateway.kugou.com/v5/url?" + encodeQuery(params)
        val headers = linkedMapOf("x-router" to "trackercdn.kugou.com")
        if (session != null) headers["Cookie"] = session.toCookieString()
        val body = getWithHeaders(url, headers)
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val errCode = root.optInt("error_code", root.optInt("errcode", 0))

        if (errCode in setOf(20028, 1002) || (errCode == 0 && isRiskBody(body))) {
            markCooldown("gw", SEARCH_RISK_COOLDOWN_MS, "gateway risk errCode=$errCode")
            return null
        }
        if (errCode in setOf(20017, 20018, 11002)) {
            return PlayInfo("", 0L, false, "登录态无效或已过期", errCode = errCode)
        }

        val urls = ArrayList<String>()
        when (val uAny = root.opt("url")) {
            is org.json.JSONArray -> for (i in 0 until uAny.length()) {
                val u = uAny.optString(i).orEmpty().trim()
                if (isFullPlayableUrl(u)) urls.add(u)
            }
            is String -> {
                val u = uAny.trim()
                if (isFullPlayableUrl(u)) urls.add(u)
            }
        }
        val isFreePart = root.optInt("is_free_part", 0) != 0 || (root.has("free_part") && !root.isNull("free_part"))
        val first = urls.firstOrNull().orEmpty()
        val err = root.optString("error").takeIf { it != "null" }.orEmpty()
            .ifBlank { root.optString("errmsg").takeIf { it != "null" }.orEmpty() }
        val cover = root.optJSONObject("trans_param")?.optString("union_cover").orEmpty()
            .ifBlank { root.optString("imgUrl").orEmpty() }
        return PlayInfo(
            url = first,
            timeLengthSec = root.optLong("timeLength", 0L),
            statusOk = root.optInt("status", 0) == 1 && first.isNotBlank() && !isFreePart,
            errorMsg = err,
            imgUrl = cover,
            urls = urls,
            errCode = errCode
        )
    }

    private fun fetchTrackerPlayInfo(hash: String): PlayInfo? {
        val h = hash.lowercase()
        val key = md5Hex(h + "kgcloudv2")
        val url = "https://trackercdn.kugou.com/i/v2/?cmd=25&hash=$h&key=$key&pid=1&behavior=play&appid=1014"
        val body = get(url)
        if (isRiskBody(body)) {
            markCooldown("tracker", SEARCH_RISK_COOLDOWN_MS, "tracker risk body: ${body.take(80)}")
            return null
        }
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val urls = ArrayList<String>()
        val urlAny = root.opt("url")
        when (urlAny) {
            is org.json.JSONArray -> {
                for (i in 0 until urlAny.length()) {
                    val u = urlAny.optString(i).orEmpty().trim()
                    if (u.startsWith("http")) urls.add(u)
                }
            }
            is String -> {
                if (urlAny.trim().startsWith("http")) urls.add(urlAny.trim())
            }
        }
        val err = root.optString("error").takeIf { it != "null" }.orEmpty()
        val first = urls.firstOrNull().orEmpty()
        return PlayInfo(
            url = first,
            timeLengthSec = root.optLong("timeLength", 0L),
            statusOk = root.optInt("status", 0) == 1 && first.isNotBlank(),
            errorMsg = err,
            urls = urls
        )
    }

    private fun fetchPlayInfo(
        hash: String,
        overrideSession: KugouSession? = null,
        avoidUrls: Set<String> = emptySet(),
        gatewayOnly: Boolean = false
    ): PlayInfo? {
        val session = overrideSession ?: currentSession()
        var lastBizInfo: PlayInfo? = null

        // A 通道：gateway.kugou.com/v5/url（带签名，登录态可解 VIP）
        if (cooldownLeftMs("gw") <= 0L) {
            val t0 = System.currentTimeMillis()
            try {
                val info = fetchGatewayPlayInfo(hash, session)
                if (info != null) {
                    val chosen = info.urls.firstOrNull { it !in avoidUrls } ?: info.url
                    if (info.statusOk && chosen.isNotBlank() && chosen !in avoidUrls) {
                        DiagLog.i("KUGOU_PLAYINFO_CH", "ch=gw hash=${hash.take(8)} urlHost=${chosen.substringAfter("://").substringBefore("/")} costMs=${System.currentTimeMillis() - t0}")
                        return info.copy(url = chosen)
                    }
                    lastBizInfo = info
                    if (info.errorMsg.isNotBlank()) {
                        DiagLog.i("KUGOU_PLAYINFO_BIZ", "gw hash=${hash.take(8)} bizErr=${info.errorMsg}")
                    }
                    // 业务未命中（需要付费/无版权/试听）继续走 B 池 tracker 试独立镜像
                }
            } catch (e: Throwable) {
                if (isCancellationThrowable(e)) throw e
                if (e is HttpError && e.code in setOf(403, 429, 503)) {
                    markCooldown("gw", SEARCH_RISK_COOLDOWN_MS, "gw HTTP ${e.code}")
                } else {
                    markCooldown("gw", NETWORK_FAIL_COOLDOWN_MS, "gw ${e.javaClass.simpleName}")
                }
                DiagLog.w("KUGOU_PLAYINFO_EX", "ch=gw hash=${hash.take(8)} costMs=${System.currentTimeMillis() - t0} ex=${e.javaClass.simpleName}:${e.message}")
            }
        } else {
            DiagLog.i("KUGOU_PLAYINFO_COOL_SKIP", "gw冷却中剩余${cooldownLeftMs("gw")}ms直接走tracker")
        }

        if (gatewayOnly) return lastBizInfo

        // B 通道：trackercdn 独立取链（一次下发多个独立 CDN 镜像）
        if (cooldownLeftMs("tracker") <= 0L) {
            val t0 = System.currentTimeMillis()
            try {
                val info = fetchTrackerPlayInfo(hash)
                if (info != null) {
                    val cleanUrls = info.urls.filter { isFullPlayableUrl(it) }
                    val chosen = cleanUrls.firstOrNull { it !in avoidUrls }
                    if (info.statusOk && chosen != null) {
                        DiagLog.i("KUGOU_PLAYINFO_CH", "ch=tracker hash=${hash.take(8)} mirrors=${cleanUrls.size} urlHost=${chosen.substringAfter("://").substringBefore("/")} costMs=${System.currentTimeMillis() - t0}")
                        return info.copy(url = chosen, urls = cleanUrls)
                    }
                    DiagLog.i("KUGOU_PLAYINFO_BIZ", "tracker hash=${hash.take(8)} bizErr=${info.errorMsg}")
                }
            } catch (e: Throwable) {
                if (isCancellationThrowable(e)) throw e
                if (e is HttpError && e.code in setOf(403, 429, 503)) {
                    markCooldown("tracker", SEARCH_RISK_COOLDOWN_MS, "tracker HTTP ${e.code}")
                } else {
                    markCooldown("tracker", NETWORK_FAIL_COOLDOWN_MS, "tracker ${e.javaClass.simpleName}")
                }
                DiagLog.w("KUGOU_PLAYINFO_EX", "ch=tracker hash=${hash.take(8)} costMs=${System.currentTimeMillis() - t0} ex=${e.javaClass.simpleName}:${e.message}")
            }
        }
        return lastBizInfo
    }

    override fun accompaniment(song: Song): Track? = accompanimentAvoiding(song, null, skipCache = false)

    /**
     * 酷狗伴奏（2.2.7 底线核验 + 防风控双池）：
     * 绝不把同名异曲（万物有灵冒充万物灵）、Live 原曲、消音版、片段版或他人翻唱伴奏当作目标伴奏直接命中；
     * 核验歌名核心一致、明确伴奏标记、目标歌手匹配、拒绝消音/片段/钢琴/变速DJ、时长接近后，按原版/时长接近度排序取前 4 个候选取链。
     */
    fun accompanimentAvoiding(song: Song, avoidUrl: String?, skipCache: Boolean): Track? =
        accompanimentAvoiding(song, avoidUrl, skipCache, emptySet())

    fun accompanimentAvoiding(song: Song, avoidUrl: String?, skipCache: Boolean, excludeHashes: Set<String>): Track? {
        val start = System.currentTimeMillis()
        val baseName = LyricFallback.cleanBaseTitle(song.name).ifBlank { cleanBaseTitle(song.name) }
        if (baseName.isBlank()) return null
        val versionText = "${song.name} ${song.album}"
        val identity = SongMatch.cacheIdentity(song) + "|" + VersionMatch.versionCacheKey(song)
        val avoidSet = if (avoidUrl.isNullOrBlank()) emptySet() else setOf(avoidUrl)
        val normExclude = excludeHashes.map { it.trim().lowercase() }.toSet()
        if (!skipCache && avoidSet.isEmpty() && normExclude.isEmpty()) {
            synchronized(cacheLock) {
                accompCache[identity]?.let { (ts, cached) ->
                    if (System.currentTimeMillis() - ts in 0 until ACCOMP_CACHE_TTL_MS) return cached
                }
            }
        }

        val singerTerm = SongMatch.searchSingerTerm(song.singer, versionText)
        val programTag = VersionMatch.firstProgramTag(versionText)
        val keywords = listOfNotNull(
            if (singerTerm.isNotBlank()) "$baseName $singerTerm 伴奏" else null,
            if (programTag != null) "$baseName $programTag 伴奏" else null,
            "$baseName 伴奏"
        ).distinct()

        // 搜索与取链并行化 + 共享总预算：多关键词并发搜索避免串行累加吃光预算；候选分批并发取链，超时即取消底层 OkHttp Call
        val deadline = start + ACCOMP_BUDGET_MS
        val allCalls = java.util.concurrent.CopyOnWriteArrayList<ArrayList<okhttp3.Call>>()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(7) { r ->
            Thread(r, "kg-acc-worker").apply { isDaemon = true }
        }
        try {
            val ecs = java.util.concurrent.ExecutorCompletionService<Pair<String, List<KgSearchItem>>>(pool)
            val searchFuts = ArrayList<java.util.concurrent.Future<*>>()
            var submittedSearch = 0
            for (kw in keywords) {
                val sf = ecs.submit {
                    val cl = ArrayList<okhttp3.Call>(8)
                    allCalls.add(cl)
                    Http.setCurrentCallList(cl)
                    try {
                        val r = runCatching { searchRawInternal(kw, 20, preferDirect = true) }.getOrDefault(emptyList())
                        Pair(kw, r)
                    } finally {
                        Http.setCurrentCallList(null)
                    }
                }
                searchFuts.add(sf)
                submittedSearch++
            }
            val collectedItems = ArrayList<KgSearchItem>()
            val searchDeadline = minOf(deadline - 1_600L, start + 2_500L)
            var completedSearch = 0
            while (completedSearch < submittedSearch) {
                val remainMs = searchDeadline - System.currentTimeMillis()
                if (remainMs <= 0L) break
                val fut = try {
                    ecs.poll(remainMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } ?: break
                completedSearch++
                if (fut == null) continue
                val (kw, items) = try { fut.get() } catch (_: Throwable) { continue }
                // 候选打分（含大量正则）只在合并阶段算一次，避免搜索循环里重复打分吃掉取链预算
                DiagLog.i("KUGOU_ACCOMP_CANDS", "kw=$kw raw=${items.size} 并发模式 hasCookie=${!currentCookie().isNullOrBlank()}")
                collectedItems.addAll(items)
            }
            if (completedSearch < submittedSearch) {
                for (r in (completedSearch + 1)..submittedSearch) {
                    // 剩余未完成的 Future 通过取消池任务与底层 HTTP 停止
                }
                // 取消全部尚未完成的搜索任务：用临时 Future 列表清理
                // 注：所有未完成 OkHttp 请求在 finally 统一 cancel，线程由 pool.shutdownNow 中断
                searchFuts.filter { !it.isDone }.forEach { runCatching { it.cancel(true) } }
                // OkHttp call.cancel 在 TCG/拥塞下可能同步耗时数百毫秒，移到独立守护线程执行不拖慢后续取链
                val pendingCalls = allCalls.flatMap { cl -> cl.filter { c -> !c.isCanceled() } }
                Thread {
                    pendingCalls.forEach { runCatching { it.cancel() } }
                }.apply { isDaemon = true; start() }
                DiagLog.w("KUGOU_ACCOMP_SEARCH_SLOW", "部分关键词搜索超时未完成 submitted=$submittedSearch completed=$completedSearch elapsedMs=${System.currentTimeMillis() - start}")
            }

            val byHash = LinkedHashMap<String, Pair<Int, KgSearchItem>>()
            for (it in collectedItems) {
                val hKey = it.hash.lowercase()
                if (hKey in normExclude || hKey.isBlank()) continue
                val sc = kugouAccompCandidateScore(it, baseName, singerTerm, song.durationMs, versionText) ?: continue
                val prev = byHash[hKey]
                if (prev == null || sc > prev.first) byHash[hKey] = sc to it
            }
            val merged = byHash.values.sortedByDescending { it.first }
            DiagLog.i("KUGOU_ACCOMP_MERGED", "raw=${collectedItems.size} valid=${merged.size} searchPhaseMs=${System.currentTimeMillis() - start}")

            // 候选取链严格按综合分数从高到低串行尝试（防风控：高分候选成功就不再请求低分候选 tracker）
            var triedCount = 0
            for ((_, item) in merged.take(8)) {
                if (triedCount >= 8) break
                // 保证至少尝试前 2 个高分候选取链（fetchPlayInfo 实测约 0.4s），不再出现 valid>0 却 tried=0 白白放弃
                if (Thread.currentThread().isInterrupted || (System.currentTimeMillis() > deadline - 300L && triedCount >= 2)) {
                    DiagLog.w("KUGOU_ACCOMP_DEADLINE", "预算耗尽停止候选尝试 tried=$triedCount")
                    break
                }
                triedCount++
                val info = try {
                    fetchPlayInfo(item.hash, avoidUrls = avoidSet)
                } catch (_: Throwable) { null } ?: continue
                if (!info.statusOk || info.url.isBlank() || !info.url.startsWith("http") || info.url in avoidSet) continue
                if (AccompanimentAdFilter.isAdUrl(info.url)) continue
                // 片段音频二次把关（防取到 30~60 秒剪辑版），并核验下发流时长与搜索条目时长一致（防替换为广告音频）
                if (info.timeLengthSec in 1L until 45L) continue
                if (info.timeLengthSec > 0L && item.durationSec > 0L &&
                    kotlin.math.abs(info.timeLengthSec - item.durationSec) > 25L
                ) {
                    DiagLog.w("KUGOU_ACCOMP_STREAM_DUR_MISMATCH", "下发时长${info.timeLengthSec}s与条目${item.durationSec}s不符，剔除 hash=${item.hash.take(8)}")
                    continue
                }
                DiagLog.i(
                    "KUGOU_ACCOMP_OK",
                    "hash=${item.hash.take(8)} dur=${info.timeLengthSec}s title=${item.title} singer=${item.singer} costMs=${System.currentTimeMillis() - start}"
                )
                val hint = Song(
                    sourceId = id, id = item.hash, name = item.title, singer = item.singer,
                    album = item.album,
                    durationMs = if (info.timeLengthSec > 0L) info.timeLengthSec * 1_000L else song.durationMs,
                    extra = mapOf("hash" to item.hash)
                )
                val track = Track(
                    info.url, TrackKind.PLATFORM_ACCOMP,
                    mapOf("User-Agent" to ua, "Referer" to referer),
                    lyricHint = hint, sourceId = id
                )
                synchronized(cacheLock) {
                    accompCache[identity] = System.currentTimeMillis() to track
                    while (accompCache.size > 4) {
                        val eldest = accompCache.entries.firstOrNull()?.key
                        if (eldest != null) accompCache.remove(eldest) else break
                    }
                }
                return track
            }
        } finally {
            for (cl in allCalls) {
                for (c in cl) runCatching { c.cancel() }
            }
            pool.shutdownNow()
            Http.setCurrentCallList(null)
        }
        DiagLog.w("KUGOU_ACCOMP_MISS", "酷狗双池均无可用伴奏，秒切外部兜底 identity=$identity costMs=${System.currentTimeMillis() - start}")
        return null
    }

    internal fun kugouAccompCandidateScore(
        item: KgSearchItem,
        baseName: String,
        singerTerm: String,
        targetDurMs: Long,
        targetVersionText: String = ""
    ): Int? {
        val t = item.title.trim()
        val lower = t.lowercase()
        if (AccompanimentAdFilter.isAdText(t, item.singer, item.album)) return null
        if (AccompanimentAdFilter.isAdAuthor(item.singer)) return null
        val hasBz = lower.contains("伴奏") || lower.contains("instrumental") || lower.contains("karaoke")
        if (!hasBz) return null // 拒绝 Live/原曲冒充伴奏
        val banWords = listOf("消音", "消声", "片段", "去伴奏", "纯人声", "钢琴", "变速", "升调", "降调", "导唱",
            "伪原曲", "含低音量原声", "含原声", "带原唱", "微原声", "和声版")
        if (banWords.any { lower.contains(it) }) return null
        if (AccompanimentAdFilter.isUnwantedSound(t, item.album, baseName = baseName)) return null
        val targetVerLower = targetVersionText.lowercase()
        for (w in listOf("全新编曲", "重新编曲", "重编曲")) {
            if (lower.contains(w) && !targetVerLower.contains(w)) return null
        }
        if (Regex("\\b(dj|remix)\\b").containsMatchIn(lower)) return null
        if (!AccompanimentTitle.coreTitleMatches(t, baseName, singerTerm)) return null

        val singerHit = if (singerTerm.isNotBlank()) {
            SongMatch.artistMatches(item.singer, singerTerm) ||
                SongMatch.textMentionsSinger(item.singer, singerTerm, targetVersionText) ||
                SongMatch.textMentionsSinger(t, singerTerm, targetVersionText)
        } else false
        // 有明确目标歌手时必须是本人/原唱伴奏：他人翻唱伴奏（如马浩瀚版句号）不算原版命中，交给 B 站找原唱伴奏
        if (singerTerm.isNotBlank() && !singerHit) return null

        if (item.durationSec in 1L until 45L) return null
        val candVersion = "$t ${item.album}"
        val candLive = VersionMatch.isLive(candVersion) ||
            Regex("""(?i)(?<![a-z])live(?![a-z])""").containsMatchIn(t)
        // 录音室原曲不能配 Live 演唱会版伴奏（前奏/时长/编曲结构不同，逐字无法对齐）
        if (candLive && !VersionMatch.isLive(targetVersionText)) return null
        val tp = VersionMatch.programTags(targetVersionText)
        val cp = VersionMatch.programTags(candVersion)
        // 目标指定节目时，候选明确属于其他节目的直接拒绝
        if (tp.isNotEmpty() && cp.isNotEmpty() && cp.none { it in tp }) return null

        var score = 100 + (if (singerHit) 35 else 0)
        when {
            lower.contains("原版伴奏") -> score += 20
            lower.contains("纯伴奏") -> score += 12
            else -> score += 8
        }
        if (tp.isNotEmpty() && cp.any { it in tp }) score += 40
        score += VersionMatch.editionScore(targetVersionText, candVersion)
        if (VersionMatch.isLive(targetVersionText) && VersionMatch.isLive(candVersion)) score += 20

        if (targetDurMs > 0L && item.durationSec > 0L) {
            val diff = kotlin.math.abs(item.durationSec * 1_000L - targetDurMs)
            if (diff > 45_000L) return null
            score += when {
                diff <= 3_000L -> 45
                diff <= 8_000L -> 30
                diff <= 15_000L -> 18
                else -> 5
            } - (diff / 1_000L).toInt()
        }
        return score
    }

    private val origSwitchLock = Any()
    private val origSwitchCache = LinkedHashMap<String, Pair<Long, Track>>()
    private val ORIG_SWITCH_TTL_MS = 15L * 60 * 1000

    /**
     * 切为原唱专用：优先直取本曲酷狗 hash（带 15 分钟内存缓存，伴奏/原唱来回切换零网络秒出）；
     * 非酷狗来源歌曲或无 hash 时按「歌名 歌手」搜酷狗，严格核对歌名与歌手后取完整可播原曲（自动剔除 VIP 试听片段）。
     */
    fun originalForSwitch(song: Song): Track? {
        val key = "${SongMatch.cacheIdentity(song)}|${song.id}"
        synchronized(origSwitchLock) {
            origSwitchCache[key]?.let { (ts, t) ->
                if (System.currentTimeMillis() - ts in 0 until ORIG_SWITCH_TTL_MS) return t
                origSwitchCache.remove(key)
            }
        }
        val hasKugouHash = song.sourceId == "kugou" || song.extra["hash"]?.length == 32
        var out: Track? = null
        if (hasKugouHash) {
            out = runCatching { original(song) }.getOrNull()
        }
        if (out == null && !Thread.currentThread().isInterrupted) {
            val kw = listOf(song.name, SongMatch.searchSingerTerm(song.singer)).filter { it.isNotBlank() }.joinToString(" ")
            val cands = runCatching { search(kw, 8) }.getOrDefault(emptyList())
            val best = cands.firstOrNull { c ->
                !AccompanimentAdFilter.isAdText(c.name) &&
                    AccompanimentTitle.coreTitleMatches(c.name, song.name, song.singer) &&
                    (song.singer.isBlank() || SongMatch.textMentionsSinger(c.singer, song.singer))
            }
            if (best != null) out = runCatching { original(best) }.getOrNull()
        }
        if (out != null) {
            synchronized(origSwitchLock) {
                origSwitchCache[key] = System.currentTimeMillis() to out!!
                while (origSwitchCache.size > 16) {
                    val eldest = origSwitchCache.keys.firstOrNull() ?: break
                    origSwitchCache.remove(eldest)
                }
            }
        }
        return out
    }

    override fun original(song: Song): Track? {
        val hash = song.extra["hash"]?.takeIf { it.isNotBlank() } ?: song.id
        if (hash.isBlank()) return null
        val info = runCatching { fetchPlayInfo(hash) }.getOrNull() ?: return null
        if (!info.statusOk || info.url.isBlank()) return null
        return Track(
            info.url, TrackKind.ORIGINAL,
            mapOf("User-Agent" to ua, "Referer" to referer),
            lyricHint = song, sourceId = id
        )
    }

    override fun coverUrl(song: Song): String? {
        val raw = runCatching {
            val hash = song.extra["hash"]?.takeIf { it.isNotBlank() } ?: song.id
            if (hash.isBlank()) null else fetchPlayInfo(hash, gatewayOnly = true)?.imgUrl
        }.getOrNull() ?: return null
        return raw.replace("{size}", "400").replace("http://", "https://").takeIf { it.startsWith("https://") || it.startsWith("http://") }
    }

    // ---------------- LRC（hash 直取 + 原曲 FileHash 精确 LRC 优先） ----------------

    private fun isSingerMatch(candSinger: String, targetSinger: String, contextText: String = ""): Boolean {
        if (targetSinger.isBlank()) return true
        if (candSinger.isBlank()) return false
        val eff = SongMatch.resolveEffectiveSinger(targetSinger, contextText)
        return LyricFallback.strictSingerMatch(candSinger, eff) ||
            SongMatch.textMentionsSinger(candSinger, targetSinger, contextText) ||
            SongMatch.artistMatches(candSinger, eff) ||
            candSinger.contains(eff, ignoreCase = true)
    }

    private fun rankLyricCandidates(
        cands: List<KgLyricCand>,
        expectedSinger: String,
        targetDurationMs: Long
    ): List<KgLyricCand> {
        val pool = if (expectedSinger.isNotBlank()) {
            // 有明确目标歌手时，剔除明确是其他歌手的 LRC（候选 singer 字段留空的放行）
            cands.filter { it.singer.isBlank() || isSingerMatch(it.singer, expectedSinger) }
        } else cands
        return pool.sortedWith(
            compareBy<KgLyricCand> {
                if (targetDurationMs <= 0L || it.durationMs <= 0L) 0L else kotlin.math.abs(it.durationMs - targetDurationMs)
            }.thenBy { it.order }
        )
    }

    fun lyricByHash(
        audioHash: String,
        expectedSinger: String = "",
        expectedTitle: String = "",
        targetDurationMs: Long = 0L,
        budgetMs: Long = LYRIC_HASH_BUDGET_MS
    ): Lyric? = lyricByHash(audioHash, expectedSinger, expectedTitle, targetDurationMs, budgetMs, true)

    /**
     * allowFuzzy=false 时只接受酷狗 man=no 精确绑定到该音频 hash 的配套歌词，不走 man=yes 模糊文本猜测。
     * 用于伴奏 hash 取词：很多转载/翻唱伴奏 hash 没有配套 KRC，模糊检索会返回错版前奏的歌词导致整首偏移。
     */
    fun lyricByHash(
        audioHash: String,
        expectedSinger: String,
        expectedTitle: String,
        targetDurationMs: Long,
        budgetMs: Long,
        allowFuzzy: Boolean
    ): Lyric? {
        val h = audioHash.trim().lowercase()
        if (h.isEmpty()) return null
        val deadline = System.currentTimeMillis() + budgetMs
        for (man in if (allowFuzzy) listOf("no", "yes") else listOf("no")) {
            if (System.currentTimeMillis() > deadline - 300L) break
            var cands: List<KgLyricCand> = emptyList()
            for (host in LYRIC_API_HOSTS) {
                val searchUrl = "$host/search?ver=1&man=$man&client=pc&hash=" + URLEncoder.encode(h, "UTF-8")
                val body = runCatching { get(searchUrl, connectTimeoutMs = 2_500, readTimeoutMs = 3_500, withCookie = false) }.getOrNull() ?: continue
                cands = parseLyricCandidates(body)
                if (cands.isNotEmpty()) break
            }
            if (cands.isEmpty()) continue
            // man=no 是按音频 hash 精确绑定的配套歌词：不因 LRC 署名字段写了上传者/工作室而错杀同 hash 配套 LRC；
            // man=yes 是模糊歌词检索，仍保留歌手过滤防串歌手。
            val expCoreNorm = SongMatch.normName(expectedTitle.replace(Regex("""[（(【\[][^)）】\]]*[)）】\]]"""), " "))
            val ranked = if (man == "no") {
                val safeCands = cands.filter { c ->
                    expectedSinger.isBlank() || c.singer.isBlank() || isSingerMatch(c.singer, expectedSinger, expectedTitle) ||
                        (targetDurationMs > 0L && c.durationMs > 0L && kotlin.math.abs(c.durationMs - targetDurationMs) <= 3_000L)
                }
                safeCands.sortedWith(
                    compareBy<KgLyricCand> { c -> if (expectedSinger.isNotBlank() && isSingerMatch(c.singer, expectedSinger, expectedTitle)) 0 else 1 }
                        .thenBy { c ->
                            val tNorm = SongMatch.normName(c.title.replace(Regex("""[（(【\[][^)）】\]]*[)）】\]]"""), " "))
                            if (expCoreNorm.isNotBlank() && tNorm == expCoreNorm) 0 else 1
                        }
                        .thenBy { c -> if (targetDurationMs <= 0L || c.durationMs <= 0L) 0L else kotlin.math.abs(c.durationMs - targetDurationMs) }
                        .thenBy { it.order }
                )
            } else rankLyricCandidates(cands, expectedSinger, targetDurationMs)
            if (ranked.isEmpty()) {
                DiagLog.i("KUGOU_LRC_SINGER_SKIP", "hash=${h.take(8)} man=$man 候选歌手与目标[$expectedSinger]不符，拒绝错词")
                continue
            }
            for (c in ranked.take(4)) {
                if (System.currentTimeMillis() > deadline - 200L) break
                val parsed = downloadLrc(c.id, c.accesskey)
                if (parsed != null && !parsed.isEmpty) {
                    DiagLog.i("KUGOU_LRC_HASH_OK", "hash=${h.take(8)} lines=${parsed.lines.size} man=$man singer=${c.singer}")
                    return parsed
                }
            }
        }
        return null
    }

    override fun lyric(song: Song): Lyric? {
        val hash = song.extra["hash"]?.takeIf { it.isNotBlank() } ?: song.id
        lyricByHash(hash, song.singer, song.name, song.durationMs)?.let { return it }
        return lyricFor(song.name, song.singer, song.durationMs)
    }

    fun lyricFor(titleRaw: String, singer: String, targetDurationMs: Long, albumHint: String = ""): Lyric? {
        val start = System.currentTimeMillis()
        val deadline = start + LYRIC_FOR_BUDGET_MS
        val pureTitle = LyricFallback.cleanBaseTitle(titleRaw).ifBlank { cleanBaseTitle(titleRaw) }
        if (pureTitle.isBlank()) return null
        val versionText = "$titleRaw $albumHint"
        val programTag = VersionMatch.firstProgramTag(versionText)
        val verKw = programTag ?: if (VersionMatch.isLive(versionText)) "Live" else null
        val singerEff = SongMatch.resolveEffectiveSinger(singer, versionText)
        val singerWords = SongMatch.searchSingerTerm(singer, versionText)
        // 保留版本括号的完整标题（如「月亮之上 (2021湖南卫视时光音乐会第3期现场)」），实测能精准召回第 7 位之后的同曲不同前导剪辑版本
        val rawVerTitle = titleRaw.replace(Regex("<[^>]+>"), "").replace("伴奏", "").replace(Regex("\\s+"), " ").trim(' ', '-', '|').ifBlank { pureTitle }

        // 多关键词全部合并后再统一筛版：禁止第一个关键词灌进一堆同节目他歌手结果（itemMap>=6）就跳过后续精准搜索
        val keywords = listOfNotNull(
            if (singerWords.isNotBlank()) "$singerWords $rawVerTitle" else rawVerTitle,
            verKw?.let { if (singerWords.isNotBlank()) "$singerWords $pureTitle $it" else "$pureTitle $it" },
            if (singerWords.isNotBlank()) "$singerWords $pureTitle" else pureTitle,
            if (programTag != null) "$pureTitle $programTag" else null
        ).distinct()

        val itemMap = LinkedHashMap<String, KgSearchItem>()
        for ((idx, kw) in keywords.withIndex()) {
            if (System.currentTimeMillis() > deadline - 1_500L) break
            val items = runCatching { searchRaw(kw, 25) }.getOrDefault(emptyList())
            for (it in items) itemMap[it.hash] = it
        }
        val clipWords = listOf("片段", "试听", "副歌版", "剪辑版", "精华版")
        val titleMatched = itemMap.values.filter {
            !it.title.contains("伴奏") &&
                it.durationSec !in 1L until 45L &&
                clipWords.none { w -> it.title.contains(w) } &&
                AccompanimentTitle.coreTitleMatches(it.title, pureTitle, SongMatch.resolveEffectiveSinger(singer, versionText))
        }
        val singerMatched = if (singer.isNotBlank()) {
            titleMatched.filter { isSingerMatch(it.singer, singer, versionText) }
        } else titleMatched
        val pool = if (singerMatched.isNotEmpty()) singerMatched else titleMatched

        val minDiffMs = pool.map {
            if (targetDurationMs > 0L && it.durationSec > 0L) kotlin.math.abs(it.durationSec * 1_000L - targetDurationMs) else 0L
        }.minOrNull() ?: 0L
        // 贴近候选池最佳时长差收紧容差（常见为 6~10s），避免混入相差 15~30s 的异版 Live 剪辑词
        val maxAllowedDiffMs = maxOf(minDiffMs + 5_000L, 6_000L).coerceAtMost(maxOf(minDiffMs + 10_000L, 30_000L))

        data class RankedSong(val it: KgSearchItem, val sc: Int, val diffMs: Long)
        val rankedSongs = pool.mapNotNull { it ->
            val diffMs = if (targetDurationMs > 0L && it.durationSec > 0L) kotlin.math.abs(it.durationSec * 1_000L - targetDurationMs) else 0L
            if (targetDurationMs > 0L && diffMs > maxAllowedDiffMs) return@mapNotNull null
            val verSc = VersionMatch.lyricVersionScore(versionText, it.title, it.album)
            val durSc = if (targetDurationMs > 0L && it.durationSec > 0L) {
                (when {
                    diffMs <= 3_000L -> 60
                    diffMs <= 8_000L -> 40
                    diffMs <= 15_000L -> 25
                    diffMs <= 30_000L -> 10
                    else -> -20
                }) - (diffMs.coerceAtMost(120_000L) / 1_000L).toInt()
            } else 0
            val singSc = if (singerMatched.isNotEmpty()) 25 else 0
            RankedSong(it, verSc + durSc + singSc, diffMs)
        }.sortedWith(compareByDescending<RankedSong> { it.sc }.thenBy { it.diffMs })

        var partialBest: Lyric? = null
        for (rs in rankedSongs.take(5)) {
            val remain = deadline - System.currentTimeMillis() - 400L
            if (remain < 700L) break
            val expTitleWithAlb = ("${rs.it.title} ${rs.it.album} $albumHint").trim()
            // 只取该候选歌曲文件自身绑定的 man=no 配套歌词，避免该文件无绑定词时 man=yes 返回异版前奏的模糊词
            val ly = lyricByHash(rs.it.hash, singerEff, expTitleWithAlb, targetDurationMs, budgetMs = remain.coerceAtMost(3_500L), allowFuzzy = false)
            if (ly != null && !ly.isEmpty) {
                val krcCount = ly.lines.count { it.krcCurve != null }
                DiagLog.i("KUGOU_LRC_SONGHASH_OK", "title=$pureTitle singer=$singer fileHash=${rs.it.hash.take(8)} score=${rs.sc} durDiffMs=${rs.diffMs} lines=${ly.lines.size} krc=$krcCount")
                if (ly.lines.size >= 16) return ly // 完整词优先（拒绝 13 行等片段词直接交差）
                if (partialBest == null || ly.lines.size > partialBest!!.lines.size) partialBest = ly
            }
        }

        // 次选：酷狗歌词库关键词搜索（带版本关键词先试，歌手+时长+版本亲和排序）
        if (partialBest == null && System.currentTimeMillis() < deadline - 500L) {
            val kwList = listOfNotNull(
                verKw?.let { if (singerWords.isNotBlank()) "$singerWords $pureTitle $it" else "$pureTitle $it" },
                if (singerWords.isNotBlank()) "$singerWords $pureTitle" else pureTitle
            ).distinct()
            for (kw in kwList) {
                if (System.currentTimeMillis() > deadline - 450L) break
                var candidates = searchLyricCandidates(kw, manYes = false)
                if (candidates.isEmpty() && System.currentTimeMillis() < deadline - 600L) {
                    candidates = searchLyricCandidates(kw, manYes = true)
                }
                if (candidates.isEmpty()) continue
                val baseSorted = rankLyricCandidates(candidates, singerEff, targetDurationMs)
                val sorted = baseSorted.sortedByDescending { c ->
                    val v = VersionMatch.lyricVersionScore(versionText, c.title)
                    val d = if (targetDurationMs > 0L && c.durationMs > 0L) -(kotlin.math.abs(c.durationMs - targetDurationMs) / 1_000L).toInt() else 0
                    v + d
                }.distinctBy { it.id }
                for (c in sorted.take(4)) {
                    if (System.currentTimeMillis() > deadline - 200L) break
                    val parsed = downloadLrc(c.id, c.accesskey)
                    if (parsed != null && !parsed.isEmpty) {
                        DiagLog.i("KUGOU_LRC_OK", "title=$pureTitle singer=$singer lines=${parsed.lines.size} durMs=${c.durationMs}")
                        if (parsed.lines.size >= 16) return parsed
                        if (partialBest == null || parsed.lines.size > partialBest!!.lines.size) partialBest = parsed
                    }
                }
                if (partialBest != null) break
            }
        }
        return partialBest
    }

    /**
     * 下载歌词：优先拉官方逐字 KRC（每个字有精确起止毫秒，渐变按字实时走秒、句尾用于精确间奏边界），
     * 某条候选不支持 KRC 时当场降级普通 LRC，保证有词。
     */
    private fun downloadLrc(id: String, accesskey: String): Lyric? {
        val baseQ = "ver=1&client=pc&id=" + URLEncoder.encode(id, "UTF-8") +
            "&accesskey=" + URLEncoder.encode(accesskey, "UTF-8")
        for (fmt in listOf("krc", "lrc")) {
            val q = "$baseQ&charset=utf8&fmt=$fmt"
            for (host in LYRIC_API_HOSTS) {
                val body = runCatching { get("$host/download?$q", connectTimeoutMs = 2_500, readTimeoutMs = 3_500, withCookie = false) }.getOrNull() ?: continue
                val b64 = runCatching { JSONObject(body).optString("content") }.getOrNull().orEmpty()
                if (b64.isBlank()) continue
                val parsed: Lyric? = if (fmt == "krc") {
                    KugouKrc.decodeAndParse(b64)
                } else {
                    val lrcText = runCatching { String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8).trimStart('﻿') }.getOrNull()
                    lrcText?.let { t -> runCatching { LrcParser.parse(t) }.getOrNull() }
                }
                if (parsed != null && !parsed.isEmpty) {
                    if (fmt == "krc") {
                        DiagLog.i("KUGOU_KRC_OK", "酷狗逐字 KRC 解码成功 id=$id lines=${parsed.lines.size} 首句start=${parsed.lines.first().timeMs}ms")
                    }
                    return parsed
                }
            }
        }
        return null
    }

    private data class KgLyricCand(
        val id: String, val accesskey: String, val singer: String,
        val durationMs: Long, val order: Int, val title: String = ""
    )

    private fun parseLyricCandidates(body: String): List<KgLyricCand> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("candidates") ?: return emptyList()
        val out = ArrayList<KgLyricCand>(arr.length())
        for (i in 0 until minOf(arr.length(), 20)) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val key = o.optString("accesskey").trim()
            if (id.isEmpty() || key.isEmpty()) continue
            val rawDur = o.optLong("duration", 0L)
            val durMs = if (rawDur in 1L until 5_000L) rawDur * 1_000L else rawDur
            out.add(KgLyricCand(id, key, o.optString("singer"), durMs, i, stripHtml(o.optString("song"))))
        }
        return out
    }

    private fun searchLyricCandidates(kw: String, manYes: Boolean): List<KgLyricCand> {
        val q = "ver=1&man=" + (if (manYes) "yes" else "no") + "&client=pc&keyword=" + URLEncoder.encode(kw, "UTF-8")
        for (host in LYRIC_API_HOSTS) {
            val body = runCatching { get("$host/search?$q", withCookie = false) }.getOrNull() ?: continue
            val list = parseLyricCandidates(body)
            if (list.isNotEmpty()) return list
        }
        return emptyList()
    }

    private fun cleanBaseTitle(raw: String): String {
        var t = raw.replace(Regex("[（(【\\[][^)）】\\]]*伴奏[^)）】\\]]*[)）】\\]]"), "").trim()
        if (t.endsWith("伴奏")) t = t.dropLast(2).trim()
        return t.replace(Regex("\\s+"), " ").trim()
    }

    private fun stripHtml(s: String): String = s.replace(Regex("<[^>]+>"), "").trim()

    private fun md5Hex(s: String): String {
        val md = java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return md.joinToString("") { "%02x".format(it) }
    }

    // ---------------- 声学校准参照源与逐字 KRC（2.2.17） ----------------

    data class AlignmentRefItem(
        val hash: String,
        val title: String,
        val singer: String,
        val album: String,
        val durationSec: Long,
        val isAccompanimentBridge: Boolean
    )

    /**
     * 为声学校准寻找酷狗参照音频候选（不在此处预筛 payType，因为不同搜索池 payType 标记不一致，统一由取链实测决定）：
     *  - 原曲参照：非伴奏、核心歌名匹配、时长贴近、版本（Live/录音棚）与伴奏一致的条目；
     *  - 伴奏桥参照：酷狗免费伴奏条目（与 B站 纯器乐伴奏同属器乐，和弦互相关信号更纯），要求文本相似度兜底防错绑词。
     * 两个池按 2:1 交错返回，避免原曲池全是异编曲翻唱时迟迟试不到伴奏桥。
     */
    fun findAlignmentRefItems(
        pureBaseTitleRaw: String,
        singer: String,
        targetDurMs: Long,
        accLive: Boolean,
        versionHint: String = ""
    ): List<AlignmentRefItem> {
        val pureBase = LyricFallback.cleanBaseTitle(pureBaseTitleRaw).ifBlank { cleanBaseTitle(pureBaseTitleRaw) }
        if (pureBase.isBlank()) return emptyList()
        val singerWords = SongMatch.searchSingerTerm(singer, "$pureBase $singer")
        val start = System.currentTimeMillis()
        val deadline = start + 6_500L

        // 从伴奏真实标题/专辑提取具体版本特征：节目名（如 时光音乐会）、演唱会城市站名（如 深圳站）、年份场次、是否演唱会
        val hintPrograms = VersionMatch.programTags(versionHint)
        val stationMatch = Regex("""([一-龥]{2,4}站)""").find(versionHint)?.groupValues?.get(1)
        val yearMatch = Regex("""(20\d{2})""").find(versionHint)?.groupValues?.get(1)
        val hasConcertWord = versionHint.contains("演唱会") || versionHint.contains("巡回")
        val verTags = LinkedHashSet<String>()
        hintPrograms.take(2).forEach { verTags.add(it) }
        if (stationMatch != null) verTags.add(stationMatch)
        if (hasConcertWord) verTags.add("演唱会")
        if (verTags.isEmpty() && accLive && yearMatch != null) verTags.add(yearMatch)
        val specificKw = verTags.firstOrNull().orEmpty()

        val origMap = LinkedHashMap<String, KgSearchItem>()
        val bridgeMap = LinkedHashMap<String, KgSearchItem>()

        val origKws = listOfNotNull(
            if (specificKw.isNotBlank() && singerWords.isNotBlank()) "$singerWords $pureBase $specificKw" else null,
            if (singerWords.isNotBlank()) "$singerWords $pureBase" else pureBase,
            if (singerWords.isNotBlank()) "$pureBase $singerWords 原版" else "$pureBase 原版",
            if (accLive) {
                if (singerWords.isNotBlank()) "$singerWords $pureBase Live" else "$pureBase Live"
            } else {
                pureBase
            }
        ).distinct()
        for ((idx, kw) in origKws.withIndex()) {
            if (System.currentTimeMillis() > deadline - 1_200L) break
            val items = runCatching { searchRawInternal(kw, 25, preferDirect = true) }.getOrDefault(emptyList())
            for (it in items) if (!origMap.containsKey(it.hash)) origMap[it.hash] = it
            if (idx >= 3 && origMap.size >= 20) break
        }
        val bridgeKws = listOfNotNull(
            if (specificKw.isNotBlank()) "$pureBase $specificKw 伴奏" else null,
            if (specificKw.isNotBlank() && singerWords.isNotBlank()) "$singerWords $pureBase $specificKw 伴奏" else null,
            if (singerWords.isNotBlank()) "$singerWords $pureBase 伴奏" else "$pureBase 伴奏",
            "$pureBase 原版伴奏"
        ).distinct()
        for (kw in bridgeKws) {
            if (System.currentTimeMillis() > deadline - 600L) break
            val items = runCatching { searchRawInternal(kw, 20, preferDirect = true) }.getOrDefault(emptyList())
            for (it in items) if (!bridgeMap.containsKey(it.hash)) bridgeMap[it.hash] = it
        }

        fun coreMatches(t: String): Boolean {
            val core = t.replace(Regex("""[（(【\[][^)）】\]]*[)）】\]]"""), " ")
                .replace("原版伴奏", " ").replace("伴奏", " ").replace("instrumental", " ", ignoreCase = true)
            val baseNorm = SongMatch.normName(pureBase)
            val tNorm = SongMatch.normName(core)
            val singerNorm = SongMatch.normName(singerWords)
            return tNorm == baseNorm || (singerNorm.isNotEmpty() && tNorm.replace(singerNorm, "") == baseNorm)
        }

        val badVerWords = listOf("dj", "3d", "环绕", "全景声", "重低音", "混响", "1.1x", "0.9x", "0.8x", "1.2x", "1.25x", "0.88x", "变速", "加速", "降速", "片段", "剪辑", "慢摇", "remix", "重编曲", "全新编曲", "重新编曲")
        fun hasHardBadVer(text: String): Boolean {
            val lower = text.lowercase()
            return badVerWords.any { w ->
                val targetHasIt = versionHint.lowercase().contains(w)
                !targetHasIt && lower.contains(w)
            }
        }

        val origScored = ArrayList<Pair<Int, AlignmentRefItem>>()
        for (it in origMap.values) {
            val t = it.title
            if (t.contains("伴奏") || t.contains("纯音乐") || t.contains("试听") || t.contains("铃声") || it.durationSec < 60L) continue
            if (targetDurMs > 0L && kotlin.math.abs(it.durationSec * 1_000L - targetDurMs) > 32_000L) continue
            if (!coreMatches(t)) continue
            val allText = "$t ${it.album}"
            if (hasHardBadVer(allText)) continue
            val isL = VersionMatch.isLive(allText) || allText.contains("现场") || allText.contains("演唱会")
            var sc = 100 + (if (isL == accLive) 60 else -100)
            val cp = VersionMatch.programTags(allText)
            if (hintPrograms.isNotEmpty() && cp.any { p -> hintPrograms.any { hp -> hp == p || hp.contains(p) || p.contains(hp) } }) sc += 80
            if (specificKw.isNotBlank() && allText.contains(specificKw)) sc += 50
            if (stationMatch != null && allText.contains(stationMatch)) sc += 60
            if (SongMatch.normName(t.replace(Regex("""[（(【\[][^)）】\]]*[)）】\]]"""), "")) == SongMatch.normName(pureBase)) sc += 25
            if (singer.isNotBlank() && !isSingerMatch(it.singer, singer, allText)) continue
            sc += 35
            if (targetDurMs > 0L) sc -= (kotlin.math.abs(it.durationSec * 1_000L - targetDurMs) / 2_000L).toInt()
            val lower = allText.lowercase()
                        origScored.add(sc to AlignmentRefItem(it.hash, t, it.singer, it.album, it.durationSec, false))
        }

        val bridgeScored = ArrayList<Pair<Int, AlignmentRefItem>>()
        for (it in bridgeMap.values) {
            val t = it.title
            if (!t.contains("伴奏") || t.contains("钢琴") || t.contains("消音") || it.durationSec < 60L) continue
            if (targetDurMs > 0L && kotlin.math.abs(it.durationSec * 1_000L - targetDurMs) > 32_000L) continue
            if (!coreMatches(t)) continue
            if (hasHardBadVer(t)) continue
            var sc = 95
            if (t.contains("原版伴奏")) sc += 20
            val allText = "$t ${it.album}"
            val isL = VersionMatch.isLive(allText) || allText.contains("现场")
            if (isL == accLive) sc += 15 else sc -= 15
            val cp = VersionMatch.programTags(allText)
            if (hintPrograms.isNotEmpty() && cp.any { p -> hintPrograms.any { hp -> hp == p || hp.contains(p) || p.contains(hp) } }) sc += 70
            if (specificKw.isNotBlank() && allText.contains(specificKw)) sc += 40
            if (stationMatch != null && allText.contains(stationMatch)) sc += 50
            if (targetDurMs > 0L) sc -= (kotlin.math.abs(it.durationSec * 1_000L - targetDurMs) / 2_000L).toInt()
                        bridgeScored.add(sc to AlignmentRefItem(it.hash, t, it.singer, it.album, it.durationSec, true))
        }

        val sortedOrig = origScored.sortedByDescending { it.first }.map { it.second }
        val sortedBridge = bridgeScored.sortedByDescending { it.first }.map { it.second }
        val out = ArrayList<AlignmentRefItem>(30)
        val seenH = HashSet<String>()
        var i = 0; var j = 0
        // 1:1 交错：若伴奏带具体版本词（versionHint 非空），伴奏桥同样极可能同母带且纯器乐相关性更高
        while (out.size < 30 && (i < sortedOrig.size || j < sortedBridge.size)) {
            if (i < sortedOrig.size) {
                val r = sortedOrig[i++]
                if (seenH.add(r.hash)) out.add(r)
            }
            if (i < sortedOrig.size) {
                val r = sortedOrig[i++]
                if (seenH.add(r.hash)) out.add(r)
            }
            if (j < sortedBridge.size && out.size < 30) {
                val b = sortedBridge[j++]
                if (seenH.add(b.hash)) out.add(b)
            }
        }
        return out
    }

    /** 按 hash 实测完整可播音频流（gateway/tracker 双通道 + 非片段/时长一致性/广告URL核验）。 */
    fun playableUrlAndHeadersForHash(hash: String, expectedDurSec: Long = 0L): Pair<String, Map<String, String>>? {
        val h = hash.trim().lowercase()
        if (h.isBlank()) return null
        val info = runCatching { fetchPlayInfo(h) }.getOrNull() ?: return null
        if (!info.statusOk || info.url.isBlank() || !isFullPlayableUrl(info.url)) return null
        if (AccompanimentAdFilter.isAdUrl(info.url)) return null
        if (info.timeLengthSec in 1L until 45L) return null
        if (expectedDurSec > 0L && info.timeLengthSec > 0L && kotlin.math.abs(info.timeLengthSec - expectedDurSec) > 35L) return null
        return info.url to mapOf("User-Agent" to ua, "Referer" to referer)
    }

    /** 只拉取官方逐字 KRC（不降级普通 LRC），保证用于声学替换的歌词一定带逐字曲线。 */
    private fun downloadKrcOnly(id: String, accesskey: String): Lyric? {
        val q = "ver=1&client=pc&id=" + URLEncoder.encode(id, "UTF-8") +
            "&accesskey=" + URLEncoder.encode(accesskey, "UTF-8") + "&charset=utf8&fmt=krc"
        for (host in LYRIC_API_HOSTS) {
            val body = runCatching { get("$host/download?$q", connectTimeoutMs = 2_500, readTimeoutMs = 3_500, withCookie = false) }.getOrNull() ?: continue
            val b64 = runCatching { JSONObject(body).optString("content") }.getOrNull().orEmpty()
            if (b64.isBlank()) continue
            val parsed = runCatching { KugouKrc.decodeAndParse(b64) }.getOrNull()
            if (parsed != null && !parsed.isEmpty) return parsed
        }
        return null
    }

    /**
     * 为已完成声学对齐的参照音频 hash 取它自己的逐字 KRC 候选（按候选 duration 与该音频实测时长精确匹配排序）：
     * 过滤超长异常字/行、超出音频时长边界、纯推广行，并经 cleanForSong 清洗。返回未平移候选列表供调用方按模型平移后再验完整性与文本相似度。
     */
    fun lyricKrcCandidatesForAlignment(
        audioHash: String,
        expectedSinger: String,
        targetBaseTitle: String,
        exactAudioDurMs: Long,
        budgetMs: Long = 5_000L
    ): List<Pair<Lyric, Long>> {
        val h = audioHash.trim().lowercase()
        if (h.isBlank()) return emptyList()
        val deadline = System.currentTimeMillis() + budgetMs
        var cands: List<KgLyricCand> = emptyList()
        for (host in LYRIC_API_HOSTS) {
            if (System.currentTimeMillis() > deadline - 400L) break
            val body = runCatching {
                get("$host/search?ver=1&man=no&client=pc&hash=" + URLEncoder.encode(h, "UTF-8"), connectTimeoutMs = 2_500, readTimeoutMs = 3_500, withCookie = false)
            }.getOrNull() ?: continue
            cands = parseLyricCandidates(body)
            if (cands.isNotEmpty()) break
        }
        if (cands.isEmpty()) return emptyList()

        data class Scored(val diffMs: Long, val sc: Int, val c: KgLyricCand)
        val expCore = SongMatch.normName(targetBaseTitle)
        val singerNormF = SongMatch.normName(expectedSinger)
        val titleFiltered = cands.filter { c ->
            if (expCore.isEmpty()) return@filter true
            val cCore = c.title.replace(Regex("""[（(【\[][^)）】\]]*[)）】\]]"""), " ")
                .replace("原版伴奏", " ").replace("伴奏", " ")
            val cCoreNorm = SongMatch.normName(cCore)
            cCoreNorm == expCore || (singerNormF.isNotEmpty() && cCoreNorm.replace(singerNormF, "") == expCore)
        }
        if (titleFiltered.isEmpty()) return emptyList()
        val scored = titleFiltered.map { c ->
            val diff = if (exactAudioDurMs > 0L && c.durationMs > 0L) kotlin.math.abs(c.durationMs - exactAudioDurMs) else 120_000L
            var sc = when {
                diff <= 1_500L -> 80
                diff <= 3_000L -> 55
                diff <= 8_000L -> 25
                else -> 0
            }
            val cTitleNorm = SongMatch.normName(c.title.replace(Regex("""[（(【\[][^)）】\]]*[)）】\]]"""), " "))
            if (expCore.isNotEmpty() && (cTitleNorm == expCore || c.title.contains(targetBaseTitle))) sc += 15
            if (expectedSinger.isNotBlank() && isSingerMatch(c.singer, expectedSinger)) sc += 15
            Scored(diff, sc - (minOf(diff, 60_000L) / 1_000L).toInt(), c)
        }.sortedWith(compareByDescending<Scored> { it.sc }.thenBy { it.diffMs }.thenBy { it.c.order })

        val promoOnly = Regex("^(酷狗音乐|酷狗|感谢聆听|谢谢聆听|谢谢|完|END|End|end)+$")
        val out = ArrayList<Pair<Lyric, Long>>()
        val seenIds = HashSet<String>()
        for (rs in scored.take(8)) {
            if (System.currentTimeMillis() > deadline - 200L) break
            if (!seenIds.add(rs.c.id)) continue
            val ly = downloadKrcOnly(rs.c.id, rs.c.accesskey) ?: continue
            val cleanedRaw = LrcParser.cleanForSong(ly.lines, targetBaseTitle, expectedSinger)
            val cleaned = cleanedRaw.filter { ln ->
                if (ln.timeMs < 0L || promoOnly.matches(ln.text)) return@filter false
                if (exactAudioDurMs > 0L) {
                    if (ln.timeMs > exactAudioDurMs + 8_000L) return@filter false
                    val le = if (ln.endMs > ln.timeMs) ln.endMs else ln.timeMs + 4_000L
                    if (le > exactAudioDurMs + 15_000L) return@filter false
                }
                if (ln.endMs > ln.timeMs && (ln.endMs - ln.timeMs) > 45_000L) return@filter false
                true
            }
            if (cleaned.size < 16) continue
            val krcLines = cleaned.count { it.krcCurve != null }
            if (krcLines * 2 < cleaned.size) continue
            out.add(Pair(Lyric(cleaned), rs.diffMs))
            if (out.size >= 5) break
        }
        return out
    }

    fun trimForMemory() {
        synchronized(cacheLock) {
            val last = accompCache.entries.lastOrNull()
            accompCache.clear()
            if (last != null) accompCache[last.key] = last.value
        }
    }

    // ---------------- 官方 App 扫码登录（login-user.kugou.com） ----------------

    override fun qrCreate(): QrHandle {
        val params = TreeMap<String, String>().apply {
            put("appid", "1001")
            put("type", "1")
            put("plat", "4")
            put("srcappid", "2919")
            put("qrcode_txt", "https://h5.kugou.com/apps/loginQRCode/html/index.html?appid=1005&")
            put("clientver", "20489")
            put("clienttime", (System.currentTimeMillis() / 1000L).toString())
            put("mid", GUEST_MID)
            put("dfid", "-")
            put("uuid", "-")
        }
        params["signature"] = webSignature(params)
        val body = get("https://login-user.kugou.com/v2/qrcode?${encodeQuery(params)}", withCookie = false)
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: throw IllegalStateException("出码接口响应异常，请检查电视网络后重试")
        val code = root.optInt("error_code", -1)
        if (code != 0) throw IllegalStateException("出码接口错误（code=$code），请稍后重试")
        val key = root.optJSONObject("data")?.optString("qrcode").orEmpty()
        if (key.length < 8) throw IllegalStateException("未获取到二维码标识，请重试")
        val payload = "https://h5.kugou.com/apps/loginQRCode/html/index.html?qrcode=$key"
        DiagLog.i("KUGOU_QR_CREATE", "酷狗官方二维码生成成功 keyLen=${key.length}")
        return QrHandle(sourceId = id, key = key, payload = payload)
    }

    override fun qrPoll(handle: QrHandle): QrPollResult {
        val params = TreeMap<String, String>().apply {
            put("plat", "4")
            put("appid", "1005")
            put("srcappid", "2919")
            put("qrcode", handle.key)
            put("clientver", "20489")
            put("clienttime", (System.currentTimeMillis() / 1000L).toString())
            put("mid", GUEST_MID)
            put("dfid", "-")
            put("uuid", "-")
        }
        params["signature"] = webSignature(params)
        val body = get("https://login-user.kugou.com/v2/get_userinfo_qrcode?${encodeQuery(params)}", withCookie = false)
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return QrPollResult(QrState.ERROR, message = "轮询响应异常，请点刷新二维码")
        val data = root.optJSONObject("data")
        return when (data?.optInt("status", -1)) {
            0 -> QrPollResult(QrState.EXPIRED)
            1 -> QrPollResult(QrState.WAITING)
            2 -> QrPollResult(QrState.SCANNED)
            4 -> {
                val token = data.optString("token").orEmpty()
                val userid = data.optString("userid").orEmpty()
                try {
                    val session = KugouSession.forAppToken(token, userid, GUEST_MID)
                    persistSession(session, "酷狗VIP")
                    DiagLog.i("KUGOU_QR_OK", "酷狗扫码登录成功 userid=$userid")
                    QrPollResult(QrState.CONFIRMED, nickname = "酷狗VIP")
                } catch (e: Throwable) {
                    DiagLog.w("KUGOU_QR_SAVE_FAIL", "扫码成功但保存异常: ${e.javaClass.simpleName}")
                    QrPollResult(QrState.ERROR, message = "登录成功但凭证保存失败，请重试")
                }
            }
            else -> {
                val ec = root.optInt("error_code", 0)
                if (ec != 0) QrPollResult(QrState.ERROR, message = "扫码服务异常（code=$ec）") else QrPollResult(QrState.WAITING)
            }
        }
    }

    companion object {
        private const val HTTP_CONNECT_TIMEOUT_MS = 1_500
        private const val HTTP_READ_TIMEOUT_MS = 2_000
        private const val ACCOMP_BUDGET_MS = 4_150L
        private const val LYRIC_HASH_BUDGET_MS = 4_500L
        private const val LYRIC_FOR_BUDGET_MS = 10_000L
        private val LYRIC_API_HOSTS = listOf("https://krcs.kugou.com", "https://lyrics.kugou.com")
        private const val MIN_HTTP_INTERVAL_MS = 120L
        private const val ACCOMP_CACHE_TTL_MS = 5 * 60_000L
        private const val VIP_PROBE_HASH = "b83dbb8e3dd3fcf86bf32690b91547f5"
        private const val WEB_SIGN_SALT = "NVPh5oo715z5DIWAeQlhMDsWXXQV4hwt"
        private const val ANDROID_SIGN_SALT = "OIlwieks28dk2k092lksi2UIkp"
        private const val KEY_SIGN_SALT = "57ae12eb6890223e355ccfcb74edf70d"
        private val GUEST_MID: String = KugouSession.md5Hex("ldktv-kugou-guest-mid")

        /** 明确风控冷却 60s（窗口内不再打该通道，防止越打封越久）；普通网络抖动冷却 20s。 */
        private const val SEARCH_RISK_COOLDOWN_MS = 60_000L
        private const val NETWORK_FAIL_COOLDOWN_MS = 20_000L

        /**
         * 纯函数：识别真风控/限流信号（区别于「需要付费」「无版权」等正常单曲未命中）。
         * HTTP 403/429/503、HTML 验证/WAF 页、或正文含明确限流关键词均视为风控。
         */
        internal fun isRiskBody(body: String, httpCode: Int? = null): Boolean {
            if (httpCode == 403 || httpCode == 429 || httpCode == 503) return true
            val t = body.trimStart()
            if (t.isEmpty()) return false
            if (t.startsWith("<html", ignoreCase = true) || t.startsWith("<!DOCTYPE", ignoreCase = true) ||
                t.contains("captcha", ignoreCase = true) || t.contains("slider", ignoreCase = true)
            ) return true
            if (!t.startsWith("{")) return false
            val json = runCatching { JSONObject(t) }.getOrNull() ?: return false
            val errText = (json.optString("error") + " " + json.optString("msg") + " " + json.optString("message") + " " + json.optString("errmsg")).trim()
            // 普通单曲无权限错误绝不误判成风控
            if (errText.contains("需要付费") || errText.contains("无版权") || errText == "Bad key") return false
            return listOf("频繁", "风控", "验证", "操作过快", "稍后重试", "访问受限", "拒绝访问", "封禁", "too many", "rate limit", "forbidden")
                .any { errText.contains(it, ignoreCase = true) }
        }

        internal fun isRobolectricEnv(): Boolean = runCatching {
            Class.forName("org.robolectric.RobolectricTestRunner") != null
        }.getOrDefault(false)
    }
}
