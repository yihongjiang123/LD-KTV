package com.ld.ktv.player

import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.source.AccompanimentTitle
import com.ld.ktv.source.LyricFallback
import com.ld.ktv.source.SongMatch
import com.ld.ktv.source.VersionMatch
import com.ld.ktv.util.DiagLog
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * 芒果 TV 官方 MV 源（解决《歌手2025》《时光音乐会》《声生不息》《乘风破浪》《披荆斩棘》等芒果系音综
 * 在酷狗/B站只有 90 秒预告短剪、歌词海报或错版本的问题）：
 *  1. mobileso.bz.mgtv.com /pc/search/v2 官方签名搜索，找「纯享版/纯享：歌手《歌名》」条目；
 *  2. pcweb.api.mgtv.com /player/vinfo 二次核验：clip_name 必须与目标节目标签一致（绝不拿别的期/别的节目顶包）、
 *     时长必须接近完整曲长（拒绝 30~90 秒直拍短片和 30 分钟整期合集）；
 *  3. /video/streamList 只挑免会员（needPay != 1）、非竖屏（width >= height）、H.264 的 HLS-TS 流；
 *  4. 通过响应里的 stream_domain 请求流自带的 /atcl?pm2=... 路径，从返回 JSON 的 info 字段取带签名 CDN m3u8 地址。
 */
object MangoTvMv {

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private const val SALT = "xHAa3YZflWLogZUOzl"
    private val API_HOSTS = listOf("https://pcweb.api.mgtv.com", "https://pcweb2.api.mgtv.com", "https://pcweb3.api.mgtv.com")
    private const val SEARCH_HOST = "https://mobileso.bz.mgtv.com/pc/search/v2"
    private const val DEFAULT_DISP = "https://web-disp.titan.mgtv.com"
    private const val FIND_BUDGET_MS = 9_000L

    /** 纯解析单测注入；非空时优先于真实网络。 */
    internal var httpGetForTest: ((url: String, headers: Map<String, String>) -> String)? = null
    internal var findClipsLoaderForTest: ((Song) -> List<MVResolver.MvClip>)? = null

    fun resetForTest() {
        httpGetForTest = null
        findClipsLoaderForTest = null
    }

    private fun isRobolectric(): Boolean = runCatching {
        Class.forName("org.robolectric.RobolectricTestRunner") != null
    }.getOrDefault(false)

    /** Robolectric 下未显式设置注入钩子时不发起芒果网络请求，避免老测试误打外网。 */
    fun shouldLoadFromMango(): Boolean =
        findClipsLoaderForTest != null || httpGetForTest != null || !isRobolectric()

    private val apiHeaders = mapOf(
        "User-Agent" to UA,
        "Referer" to "https://www.mgtv.com/",
        "Origin" to "https://www.mgtv.com"
    )

    val mediaHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to UA,
            "Referer" to "https://www.mgtv.com/",
            "Origin" to "https://www.mgtv.com"
        )

    private fun get(url: String): String {
        httpGetForTest?.let { return it(url, apiHeaders) }
        return Http.getDirect(url, apiHeaders, 2_200, 3_000)
    }

    fun findMv(song: Song): MVResolver.MvClip? = findClips(song).firstOrNull()

    /** 返回同一官方完整视频下的最多 2 个清晰度（720P → 576P/480P），供播放失败时无缝顺延。 */
    fun findClips(song: Song): List<MVResolver.MvClip> {
        findClipsLoaderForTest?.let { return runCatching { it(song) }.getOrDefault(emptyList()) }
        if (!shouldLoadFromMango()) return emptyList()
        val start = System.currentTimeMillis()
        val deadline = start + FIND_BUDGET_MS
        return runCatching { findClipsInternal(song, deadline, start) }.getOrDefault(emptyList())
    }

    internal data class MangoCandidate(
        val vid: String,
        val cid: String,
        val title: String,
        val durationMs: Long,
        val score: Int
    )

    internal data class FreeStream(
        val definition: String,
        val width: Int,
        val height: Int,
        val bitrate: Int,
        val relUrl: String
    )

    private fun findClipsInternal(song: Song, deadline: Long, start: Long): List<MVResolver.MvClip> {
        val versionText = "${song.name} ${song.album}"
        val baseTitle = LyricFallback.cleanBaseTitle(song.name).ifBlank { SongMatch.normalizedSearchTitle(song.name) }
        if (baseTitle.isBlank()) return emptyList()
        val programTag = VersionMatch.firstProgramTag(versionText)
        val singerRaw = SongMatch.resolveEffectiveSinger(song.singer, versionText)
        val mangoSinger = when {
            SongMatch.canonicalSinger(singerRaw) == "gracekinstler" -> "格瑞丝"
            singerRaw.contains('/') || singerRaw.contains('、') -> singerRaw.split(Regex("[/、]")).first().trim()
            else -> singerRaw
        }

        val keywords = listOfNotNull(
            listOfNotNull(programTag, baseTitle, mangoSinger.takeIf { it.isNotBlank() }).joinToString(" ").takeIf { it.isNotBlank() },
            if (mangoSinger.isNotBlank()) "$mangoSinger $baseTitle 纯享" else "$baseTitle 纯享",
            if (mangoSinger.isNotBlank()) "$baseTitle $mangoSinger" else baseTitle
        ).distinct()

        val merged = LinkedHashMap<String, MangoCandidate>()
        for ((idx, kw) in keywords.withIndex()) {
            if (System.currentTimeMillis() > deadline - 2_500L) break
            // 第一个关键词是强定向搜索，前两名就有纯享时直接进核验，省一次搜索给后面取流留时间
            val body = runCatching { get(buildSignedSearchUrl(kw)) }.getOrNull() ?: continue
            val cands = scoreSearchCandidates(body, song, baseTitle, versionText)
            for (c in cands) {
                val prev = merged[c.vid]
                if (prev == null || c.score > prev.score) merged[c.vid] = c
            }
            if (idx == 0 && cands.size >= 2 && cands.first().score >= 140) break
        }

        val ranked = merged.values.sortedWith(compareByDescending<MangoCandidate> { it.score }.thenBy { it.durationMs })
        if (ranked.isEmpty()) {
            DiagLog.w("MANGO_MV_MISS", "芒果搜索无候选 name=${song.name} singer=${song.singer} kw=${keywords.firstOrNull()}")
            return emptyList()
        }

        val tp = VersionMatch.programTags(versionText)
        for (c in ranked.take(6)) {
            if (Thread.currentThread().isInterrupted || System.currentTimeMillis() > deadline - 900L) break
            // 1) vinfo 二次核验专辑/节目名（搜索标题常不带歌手2025字样，但 vinfo 的 clip_name 明确写「歌手2025」）
            val vinfoJson = runCatching {
                get("${API_HOSTS[0]}/player/vinfo?video_id=${URLEncoder.encode(c.vid, "UTF-8")}&_support=10000000&allowedRC=1")
            }.getOrNull() ?: continue
            if (!passesVinfo(vinfoJson, song, tp, baseTitle)) {
                DiagLog.i("MANGO_VINFO_SKIP", "vinfo 节目/时长核验未过 vid=${c.vid} title=${c.title}")
                continue
            }

            // 2) streamList 挑免费横屏 H.264 HLS 流
            for (host in API_HOSTS.take(2)) {
                val listBody = runCatching { get("$host/video/streamList?" + buildStreamListQuery(c.vid)) }.getOrNull() ?: continue
                val freeStreams = selectFreeH264Streams(listBody)
                if (freeStreams.isEmpty()) continue
                val streamDomains = parseStreamDomains(listBody)
                val pickedClips = ArrayList<MVResolver.MvClip>()
                for (fs in freeStreams.take(3)) {
                    val m3u8 = exchangeM3u8(fs.relUrl, streamDomains) ?: continue
                    pickedClips.add(
                        MVResolver.MvClip(
                            url = m3u8,
                            headers = mediaHeaders,
                            streamKind = MVResolver.StreamKind.HLS,
                            width = fs.width,
                            height = fs.height,
                            quality = fs.bitrate,
                            bvid = c.vid,
                            cid = c.cid,
                            cacheKey = "mgtv_${c.vid}_${fs.definition}",
                            sourceTag = "mgtv"
                        )
                    )
                    if (pickedClips.size >= 2) break
                }
                if (pickedClips.isNotEmpty()) {
                    DiagLog.i("MANGO_MV_HIT", "vid=${c.vid} title=${c.title} count=${pickedClips.size} first=${pickedClips.first().width}x${pickedClips.first().height} costMs=${System.currentTimeMillis() - start}")
                    return pickedClips
                }
            }
        }
        DiagLog.w("MANGO_MV_MISS", "芒果候选均无免会员完整 H.264 流或节目不符 name=${song.name} costMs=${System.currentTimeMillis() - start}")
        return emptyList()
    }

    /** 同一视频链接过期/403 时按 vid + 分辨率直接重取，不重新搜索。 */
    fun refreshStream(old: MVResolver.MvClip): MVResolver.MvClip? {
        val vid = old.bvid.trim()
        if (vid.isEmpty()) return null
        val targetDef = when (old.height) {
            in 700..800 -> "3"
            in 540..650 -> "2"
            else -> "1"
        }
        for (host in API_HOSTS.take(2)) {
            val listBody = runCatching { get("$host/video/streamList?" + buildStreamListQuery(vid)) }.getOrNull() ?: continue
            val streams = selectFreeH264Streams(listBody)
            val domains = parseStreamDomains(listBody)
            val ordered = streams.sortedBy { if (it.definition == targetDef) 0 else 1 }
            for (fs in ordered.take(3)) {
                val m3u8 = exchangeM3u8(fs.relUrl, domains) ?: continue
                return old.copy(url = m3u8, headers = mediaHeaders, width = fs.width, height = fs.height)
            }
        }
        return null
    }

    private fun exchangeM3u8(relUrl: String, domains: List<String>): String? {
        val path = if (relUrl.startsWith("http")) relUrl else {
            val d = domains.firstOrNull() ?: DEFAULT_DISP
            d.trimEnd('/') + (if (relUrl.startsWith('/')) relUrl else "/$relUrl")
        }
        val urls = if (relUrl.startsWith("http")) listOf(relUrl) else {
            (listOf(path) + domains.drop(1).map { it.trimEnd('/') + (if (relUrl.startsWith('/')) relUrl else "/$relUrl") })
        }
        for (u in urls.take(3)) {
            val body = runCatching { get(u) }.getOrNull() ?: continue
            val m3u8 = parseAtclM3u8(body) ?: continue
            if (m3u8.startsWith("http") && m3u8.contains(".m3u8")) return m3u8
        }
        return null
    }

    internal fun parseAtclM3u8(body: String): String? {
        val t = body.trim()
        if (t.startsWith("http") && t.contains(".m3u8")) return t
        val o = runCatching { JSONObject(t) }.getOrNull() ?: return null
        return o.optString("info").trim().takeIf { it.startsWith("http") && it.contains(".m3u8") }
    }

    internal fun selectFreeH264Streams(json: String): List<FreeStream> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        if (root.optInt("code", -1) != 200) return emptyList()
        val data = root.optJSONObject("data") ?: return emptyList()
        // paymark=1 表示整体需付费/会员片，不浪费请求
        if (data.optJSONObject("info")?.optString("paymark") == "1") return emptyList()
        val arr = data.optJSONArray("stream") ?: return emptyList()
        val out = ArrayList<Pair<Int, FreeStream>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("needPay", "1") == "1") continue
            val url = o.optString("url").trim()
            if (url.isEmpty() || url.contains("pm2=") == false) continue
            val vf = o.optString("videoFormat").uppercase()
            if (vf.isNotBlank() && !vf.contains("H264") && !vf.contains("AVC")) continue
            val ex = o.optString("fileEx")
            if (ex.isNotBlank() && !ex.equals(".m3u8", ignoreCase = true)) continue
            val w = o.optString("videoWidth").toIntOrNull() ?: 0
            val h = o.optString("videoHeight").toIntOrNull() ?: 0
            if (w > 0 && h > 0 && w < h) continue // 竖屏纯享不要
            val def = o.optString("definition")
            val prio = when (def) { "3" -> 0; "2" -> 1; "1" -> 2; "4" -> 3; else -> 4 }
            out.add(prio to FreeStream(def, w, h, o.optString("filebitrate").toIntOrNull() ?: 0, url))
        }
        return out.sortedBy { it.first }.map { it.second }
    }

    private fun parseStreamDomains(json: String): List<String> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONObject("data")?.optJSONArray("stream_domain") ?: return listOf(DEFAULT_DISP)
        val list = ArrayList<String>()
        for (i in 0 until arr.length()) arr.optString(i)?.takeIf { it.startsWith("http") }?.let { list.add(it) }
        return if (list.isNotEmpty()) list else listOf(DEFAULT_DISP)
    }

    private fun passesVinfo(vinfoJson: String, song: Song, tp: Set<String>, baseTitle: String): Boolean {
        val root = runCatching { JSONObject(vinfoJson) }.getOrNull() ?: return false
        if (root.optInt("code", -1) != 200) return false
        val d = root.optJSONObject("data") ?: return false
        val clipName = d.optString("clip_name")
        val title = d.optString("title")
        val t2 = d.optString("t2")
        val metaText = "$clipName $title $t2"
        if (tp.isNotEmpty()) {
            // 目标指定节目时，官方元数据的专辑归属必须命中该节目（歌手2025 绝不拿我是歌手/跨年/其他节目充数）
            if (VersionMatch.programTags(metaText).none { it in tp }) return false
        }
        val durSec = d.optString("duration").toLongOrNull() ?: 0L
        val durMs = durSec * 1_000L
        if (durMs in 1L until 60_000L) return false
        if (song.durationMs > 0L && durMs > 0L) {
            val diff = kotlin.math.abs(durMs - song.durationMs)
            if (durMs < song.durationMs * 0.55 || diff > maxOf(35_000L, (song.durationMs * 0.18).toLong())) return false
        }
        return true
    }

    private fun versionTextOf(song: Song) = "${song.name} ${song.album}"

    internal fun buildStreamListQuery(vid: String): String {
        val params = linkedMapOf(
            "video_id" to vid,
            "_support" to "10000000",
            "src" to "mgtv",
            "type" to "pch5",
            "auth_mode" to "1",
            "playType" to "1",
            "definitionType" to "2",
            "definition" to "",
            "allowedRC" to "1"
        )
        return params.entries.joinToString("&") { "${encodeUriJs(it.key)}=${encodeUriJs(it.value)}" }
    }

    // ---------------------------------------------------------------- 搜索与纯函数打分

    internal fun scoreSearchCandidates(json: String, song: Song, baseTitle: String, versionText: String): List<MangoCandidate> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        if (root.optInt("code", -1) != 200) return emptyList()
        val contents = root.optJSONObject("data")?.optJSONArray("contents") ?: return emptyList()
        val tp = VersionMatch.programTags(versionText)
        val out = ArrayList<MangoCandidate>()
        val targetNorm = SongMatch.normName(baseTitle)
        val singerCtx = "${song.singer} $versionText"
        for (i in 0 until contents.length()) {
            val d = contents.optJSONObject(i)?.optJSONObject("data") ?: continue
            val vid = d.optString("vid").trim()
            if (vid.isEmpty() || vid == "null") continue
            val title = cleanHtml(d.optString("title")).ifBlank { cleanHtml(d.optString("hitTitle")) }
            if (title.isBlank()) continue
            if (!AccompanimentTitle.coreTitleMatches(title, baseTitle, song.singer)) continue

            val lowClean = title.replace(baseTitle, " ").lowercase()
            val banWords = listOf(
                "预告", "先导", "看点", "花絮", "集锦", "混剪", "盘点", "排行", "回顾", "阵容",
                "reaction", "乐评", "锐评", "音准", "音高", "教学", "教程", "伴奏", "动态歌词",
                "歌词", "纯音频", "音频", "直拍", "竖屏", "心动", "番外"
            )
            if (banWords.any { lowClean.contains(it.lowercase()) }) continue
            if (lowClean.contains("串烧") && !baseTitle.contains("串烧")) continue
            if (Regex("""(?<![a-z])cut(?![a-z])""", RegexOption.IGNORE_CASE).containsMatchIn(lowClean)) continue

            val durMs = parseDurationMs(d.optString("updateInfo"))
            if (durMs in 1L until 60_000L) continue
            if (song.durationMs > 0L && durMs > 0L) {
                val diff = kotlin.math.abs(durMs - song.durationMs)
                if (durMs < song.durationMs * 0.55 || diff > maxOf(35_000L, (song.durationMs * 0.18).toLong())) continue
            }

            val cp = VersionMatch.programTags(title)
            if (tp.isNotEmpty() && cp.isNotEmpty() && cp.none { it in tp }) continue

            val singerHit = SongMatch.textMentionsSinger(title, singerRawOf(song, versionText), singerCtx)
            var sc = 60
            if (singerHit) sc += 60 else if (song.singer.isNotBlank()) sc -= 35
            if (title.contains("纯享")) sc += 45
            if (title.contains("现场") || title.contains("舞台")) sc += 15
            val corner = d.optJSONObject("rightTopCorner")?.optString("text").orEmpty()
            if (corner.contains("VIP", ignoreCase = true)) sc -= 10
            if (tp.isNotEmpty() && cp.any { it in tp }) sc += 20
            if (song.durationMs > 0L && durMs > 0L) {
                val diff = kotlin.math.abs(durMs - song.durationMs)
                sc += maxOf(0, 25 - (diff / 1_000L).toInt()).toInt()
            }
            val url = d.optString("url")
            val cid = Regex("""/b/(\d+)/""").find(url)?.groupValues?.get(1).orEmpty()
            out.add(MangoCandidate(vid, cid, title, durMs, sc))
        }
        return out.sortedWith(compareByDescending<MangoCandidate> { it.score }.thenBy { it.durationMs })
    }

    private fun singerRawOf(song: Song, versionText: String): String =
        SongMatch.resolveEffectiveSinger(song.singer, versionText)

    internal fun parseDurationMs(raw: String): Long {
        val parts = raw.trim().split(":").map { it.trim().toLongOrNull() ?: return 0L }
        if (parts.isEmpty() || parts.size > 3) return 0L
        return when (parts.size) {
            3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1_000L
            2 -> (parts[0] * 60 + parts[1]) * 1_000L
            else -> parts[0] * 1_000L
        }
    }

    private fun cleanHtml(raw: String): String =
        raw.replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#39;", "'").trim()

    // ---------------------------------------------------------------- 官方签名（mobileso /pc/search/v2）

    internal fun buildSignedSearchUrl(
        q: String,
        pn: Int = 1,
        pc: Int = 20,
        did: String = UUID.randomUUID().toString().replace("-", ""),
        nonce: String = UUID.randomUUID().toString().replace("-", ""),
        nowIso: String = isoTimestampUtc()
    ): String {
        val params = TreeMapLike()
        params["src"] = "mgtv"
        params["did"] = did
        params["timestamp"] = nowIso
        params["signVersion"] = "1"
        params["signNonce"] = nonce
        params["q"] = q
        params["pn"] = pn.toString()
        params["pc"] = pc.toString()
        val qs = params.sortedQuery()
        val signature = md5Hex("$SALT$qs$SALT")
        params["signature"] = signature
        return "$SEARCH_HOST?${params.sortedQuery()}"
    }

    private class TreeMapLike {
        private val m = java.util.TreeMap<String, String>()
        operator fun set(k: String, v: String) { m[k] = v }
        fun sortedQuery(): String = m.entries.joinToString("&") { "${encodeUriJs(it.key)}=${encodeUriJs(it.value)}" }
    }

    /** JS encodeURI 编码规则：保留 A-Za-z0-9 与 -_.!~*'();,/?:@&=+$#，其余按 UTF-8 大写 %XX。 */
    internal fun encodeUriJs(raw: String): String {
        val safe = "-_.!~*'();,/?:@&=+$#"
        val sb = StringBuilder(raw.length + 16)
        val hex = "0123456789ABCDEF"
        for (b in raw.toByteArray(Charsets.UTF_8)) {
            val v = b.toInt() and 0xFF
            val ch = v.toChar()
            if ((v in 'A'.code..'Z'.code) || (v in 'a'.code..'z'.code) || (v in '0'.code..'9'.code) || ch in safe) {
                sb.append(ch)
            } else {
                sb.append('%').append(hex[v ushr 4]).append(hex[v and 0xF])
            }
        }
        return sb.toString()
    }

    private fun isoTimestampUtc(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

    private fun md5Hex(s: String): String =
        java.security.MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
