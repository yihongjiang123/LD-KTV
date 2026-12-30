package com.ld.ktv.source

import com.google.gson.JsonParser
import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.util.CookieNormalizer
import com.ld.ktv.util.CookieVault
import com.ld.ktv.util.DiagLog
import com.ld.ktv.util.Prefs
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 网易云音乐音源（网页版登录态协议）。
 *
 * 已验证（2026-12 实测）：
 *  - 搜索 /api/search/get 返回真实数据；suggest 支持拼音首字母
 *  - 歌词 /api/song/lyric 返回真实 LRC
 *  - 扫码登录 /api/login/qrcode/unikey 生成 key，/api/login/qrcode/client/login 轮询（801 等待扫码）
 * 未验证：需要真实账号才能完成的播放地址（enhance/player/url 需要 MUSIC_U）
 */
class NeteaseSource : MusicSource {

    override val id = "netease"
    override val label = "网易云音乐"

    @Volatile internal var httpGetForTest: ((url: String, headers: Map<String, String>) -> String)? = null

    private fun doGet(url: String, callTimeoutMs: Int = 2_600): String =
        httpGetForTest?.invoke(url, headers()) ?: Http.getDirect(url, headers(), 1_200, 1_800, callTimeoutMs = callTimeoutMs)

    private fun headers(cookie: String? = cookie()): Map<String, String> {
        val h = mutableMapOf(
            "Referer" to "https://music.163.com/",
            "Origin" to "https://music.163.com",
            "Cookie" to (cookie?.takeIf { it.isNotBlank() } ?: "appver=2.0.2")
        )
        return h
    }

    override fun cookie(): String? = CookieVault.load(id)

    override fun nickname(): String? = Prefs.nickname(id)

    override fun clearLogin() {
        CookieVault.clear(id)
        Prefs.setNickname(id, null)
    }

    /** 网易云登录凭证可能出现的键名（大小写不敏感）。 */
    private val loginKeys = arrayOf("MUSIC_U", "MTOKEN_WEB", "MUSIC_A", "token", "MTOKEN")

    override fun saveCookieAndVerify(cookie: String): String? {
        val cleaned = CookieNormalizer.normalize(cookie)
        if (cleaned.isBlank()) {
            throw IllegalArgumentException("Cookie 内容是空的，请粘贴完整 Cookie")
        }
        val hasLoginCred = CookieNormalizer.hasAny(cleaned, *loginKeys)
        // 接口校验：code=200 且 profile 非空才算登录态有效。是否有效以接口结果为准，
        // 不再仅凭 MUSIC_U 键名判定，避免其它凭证键名被误判成未登录。
        val nickname = runCatching { fetchNickname(cleaned) }.getOrNull()
        if (nickname == null) {
            val found = CookieNormalizer.keys(cleaned).joinToString("、")
            val reason = if (hasLoginCred) {
                "网易云不认这份登录态（可能已过期或不完整），检测到的键：$found"
            } else {
                "Cookie 里没有 MUSIC_U 这类登录凭证，说明复制的这份请求可能是未登录状态。" +
                    "请先在电脑浏览器登录 music.163.com，再从 F12 任意请求的请求头里复制完整 Cookie；检测到的键：$found"
            }
            throw IllegalArgumentException(reason)
        }
        CookieVault.save(id, cleaned)
        Prefs.setNickname(id, nickname)
        return nickname
    }

    private fun fetchNickname(cookie: String): String? {
        val body = Http.get("https://music.163.com/api/nuser/account/get", headers(cookie))
        val root = JsonParser.parseString(body).asJsonObject
        val code = root.get("code")?.asInt ?: -1
        if (code != 200) return null
        // 未登录时接口返回 {"code":200,"account":null,"profile":null}
        val profile = runCatching { root.getAsJsonObject("profile") }.getOrNull()
            ?: runCatching { root.getAsJsonObject("account") }.getOrNull()
            ?: return null
        val name = profile.get("nickname")?.asString
            ?: profile.get("userName")?.asString
            ?: profile.get("nickName")?.asString
        return name?.takeIf { it.isNotBlank() }
    }

    // ---------------------------------------------------------------- 搜索

    override fun search(keyword: String, limit: Int): List<Song> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        val out = linkedMapOf<String, Song>()
        fetchSearch(kw, limit).forEach { out[it.id] = it }
        // 拼音首字母：网易云 suggest 支持缩写，取建议词再搜一次
        if (out.isEmpty() && kw.all { it.isLetter() && it.code < 128 }) {
            runCatching {
                val suggest = Http.get(
                    "https://music.163.com/api/search/suggest/web?s=" + URLEncoder.encode(kw, "UTF-8"),
                    headers()
                )
                val arr = JSONObject(suggest).optJSONObject("result")?.optJSONArray("songs") ?: return@runCatching
                val first = arr.optJSONObject(0)?.optString("name") ?: return@runCatching
                if (first.isNotBlank()) fetchSearch(first, limit).forEach { out[it.id] = it }
            }
        }
        return out.values.take(limit)
    }

    private fun fetchSearch(keyword: String, limit: Int): List<Song> {
        val url = "https://music.163.com/api/search/get?s=" + URLEncoder.encode(keyword, "UTF-8") +
            "&type=1&limit=$limit&offset=0"
        val body = doGet(url)
        val songs = JSONObject(body).optJSONObject("result")?.optJSONArray("songs") ?: return emptyList()
        return parseSongs(songs)
    }

    private fun parseSongs(arr: org.json.JSONArray?): List<Song> {
        if (arr == null) return emptyList()
        val list = mutableListOf<Song>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            // 搜索/榜单返回 artists/album/duration；歌手热门歌返回 ar/al/dt，两套都兼容
            val artists = o.optJSONArray("artists") ?: o.optJSONArray("ar")
            val singers = buildString {
                if (artists != null) {
                    for (j in 0 until artists.length()) {
                        if (j > 0) append("/")
                        append(artists.optJSONObject(j)?.optString("name") ?: "")
                    }
                }
            }
            val album = o.optJSONObject("album") ?: o.optJSONObject("al")
            val duration = if (o.has("duration")) o.optLong("duration", 0L) else o.optLong("dt", 0L)
            list.add(
                Song(
                    sourceId = id,
                    id = o.optString("id"),
                    name = o.optString("name"),
                    singer = singers,
                    album = album?.optString("name") ?: "",
                    durationMs = duration,
                    extra = mapOf(
                        "fee" to o.optString("fee"),
                        "albumId" to (album?.optString("id") ?: ""),
                        "picUrl" to (album?.optString("picUrl") ?: "")
                    )
                )
            )
        }
        return list
    }

    /** 按歌名在网易云找原唱歌手；只取歌名完全一致、非翻唱/伴奏、歌手非空的条目，取不到返回 null。 */
    fun originalSingerOf(songName: String): String? {
        val name = songName.trim()
        if (name.isEmpty()) return null
        val matches = runCatching { fetchSearch(name, 8) }.getOrDefault(emptyList())
        if (matches.isEmpty()) return null
        val target = normTitle(name)
        val skip = Regex("cover|翻唱|伴奏|纯音乐|karaoke|instrumental", RegexOption.IGNORE_CASE)
        val hit = matches.firstOrNull {
            normTitle(it.name) == target &&
                !skip.containsMatchIn(it.name) &&
                it.singer.isNotBlank()
        } ?: matches.firstOrNull {
            normTitle(it.name).contains(target) &&
                !skip.containsMatchIn(it.name) &&
                it.singer.isNotBlank()
        }
        return hit?.singer
    }

    private fun normTitle(text: String): String =
        text.replace(Regex("[\\s\\p{Punct（）()【】\\[\\]]"), "").lowercase()

    // ---------------------------------------------------------------- 目录：榜单 / 歌星

    override fun charts(): List<Chart> = runCatching {
        val body = Http.get("https://music.163.com/api/toplist", headers())
        val arr = JSONObject(body).optJSONArray("list") ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Chart(o.optString("id"), o.optString("name"))
        }
    }.getOrDefault(emptyList())

    override fun chartSongs(chartId: String): List<Song> = runCatching {
        val body = Http.get("https://music.163.com/api/playlist/detail?id=$chartId", headers())
        val tracks = JSONObject(body).optJSONObject("result")?.optJSONArray("tracks")
        parseSongs(tracks)
    }.getOrDefault(emptyList())

    /** 网易云歌单目录：按分类取热门歌单（匿名可用，2026-12 实测）。 */
    override fun playlists(category: String): List<Playlist> = runCatching {
        val url = "https://music.163.com/api/playlist/list?cat=" +
            URLEncoder.encode(category, "UTF-8") + "&limit=30&order=hot"
        val body = Http.get(url, headers())
        val arr = JSONObject(body).optJSONArray("playlists") ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Playlist(
                id = id,
                name = o.optString("name"),
                cover = o.optString("coverImgUrl").replace("http://", "https://"),
                count = o.optInt("trackCount")
            )
        }
    }.getOrDefault(emptyList())

    override fun playlistSongs(playlistId: String): List<Song> = chartSongs(playlistId)

    override fun artists(page: Int): List<Artist> = artistsByCategory(0, page)

    /**
     * 歌手页真实分类筛选：走 /api/v1/artist/list（旧 /api/artist/list 实测忽略 type/area）。
     * categoryIndex: 0全部 1华语男 2华语女 3欧美 4日韩 5华语组合
     */
    override fun artistsByCategory(categoryIndex: Int, page: Int): List<Artist> = runCatching {
        val offset = page.coerceAtLeast(0) * 30
        val (type, area) = when (categoryIndex) {
            1 -> 1 to 7    // 华语男
            2 -> 2 to 7    // 华语女
            3 -> -1 to 96  // 欧美
            4 -> -1 to 24  // 日韩（area 位掩码 8|16）
            5 -> 3 to 7    // 华语组合/乐队
            else -> -1 to -1
        }
        val body = Http.get(
            "https://music.163.com/api/v1/artist/list?type=$type&area=$area&offset=$offset&limit=30",
            headers()
        )
        val arr = JSONObject(body).optJSONArray("artists") ?: return emptyList()
        val parsed = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Artist(
                id = o.optString("id"),
                name = o.optString("name"),
                avatar = pickAvatarUrl(o)
            )
        }
        com.ld.ktv.util.DiagLog.i("ARTIST_CAT_HTTP", "cat=$categoryIndex type=$type area=$area off=$offset got=${parsed.size} first=${parsed.take(4).map { it.name }}")
        parsed
    }.getOrDefault(emptyList())

    private fun pickAvatarUrl(o: JSONObject): String {
        fun clean(v: String?): String = v.orEmpty().trim().let {
            if (it.isBlank() || it == "null" || it == "JSONObject.NULL") "" else it.replace("http://", "https://")
        }
        return clean(o.optString("picUrl")).ifBlank { clean(o.optString("img1v1Url")) }
    }

    override fun artistSongs(artistId: String): List<Song> = runCatching {
        val body = Http.get("https://music.163.com/api/artist/top/song?id=$artistId", headers())
        parseSongs(JSONObject(body).optJSONArray("songs"))
    }.getOrDefault(emptyList())

    override fun searchArtists(keyword: String): List<Artist> = runCatching {
        val kw = keyword.trim()
        if (kw.isEmpty()) return@runCatching emptyList()
        val url = "https://music.163.com/api/search/get?s=" +
            URLEncoder.encode(kw, "UTF-8") + "&type=100&limit=30"
        val arr = JSONObject(Http.get(url, headers()))
            .optJSONObject("result")?.optJSONArray("artists") ?: return emptyList()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Artist(
                id = o.optString("id"),
                name = o.optString("name"),
                avatar = pickAvatarUrl(o)
            )
        }
    }.getOrDefault(emptyList())

    // ---------------------------------------------------------------- 歌词

    override fun lyric(song: Song): Lyric? = runCatching {
        val body = Http.get(
            "https://music.163.com/api/song/lyric?id=${song.id}&lv=-1&kv=-1&tv=-1",
            headers()
        )
        val root = JsonParser.parseString(body).asJsonObject
        val lrc = root.getAsJsonObject("lrc")?.get("lyric")?.asString ?: return null
        LrcParser.parse(lrc)
    }.getOrNull()

    override fun coverUrl(song: Song): String? {
        val cached = song.extra["picUrl"]
        if (!cached.isNullOrBlank()) return cached.replace("http://", "https://")
        return runCatching {
            val body = Http.get("https://music.163.com/api/song/detail?ids=[${song.id}]", headers())
            val arr = JsonParser.parseString(body).asJsonObject.getAsJsonArray("songs") ?: return null
            val first = arr.firstOrNull()?.asJsonObject ?: return null
            first.getAsJsonObject("al")?.get("picUrl")?.asString?.replace("http://", "https://")
        }.getOrNull()
    }

    // ---------------------------------------------------------------- 播放

    private fun playerUrl(songId: String, br: Int = 320000, forbidTrial: Boolean = false, callTimeoutMs: Int = 2_200): String? = runCatching {
        val body = doGet(
            "https://music.163.com/api/song/enhance/player/url?ids=[$songId]&br=$br",
            callTimeoutMs = callTimeoutMs
        )
        val root = JsonParser.parseString(body).asJsonObject
        val data = root.getAsJsonArray("data") ?: return null
        val first = data.firstOrNull()?.asJsonObject ?: return null
        val url = first.get("url")?.takeIf { !it.isJsonNull }?.asString
        val code = first.get("code")?.asInt ?: 0
        val trial = first.get("freeTrialInfo")
        if (forbidTrial && trial != null && !trial.isJsonNull) return@runCatching null
        if (code == 200 && !url.isNullOrBlank()) url.replace("http://", "https://") else null
    }.getOrNull()

    override fun original(song: Song): Track? {
        val url = playerUrl(song.id) ?: return null
        return Track(url, TrackKind.ORIGINAL, mapOf("Referer" to "https://music.163.com/"))
    }

    override fun accompaniment(song: Song): Track? = accompanimentExcluding(song, emptySet())

    fun accompanimentExcluding(song: Song, excludeIds: Set<String>): Track? {
        // 严格规则优先；严格池为空时启用宽松二次兜底（允许歌手前缀标题、时长差放宽到 45s），防止「有一些伴奏明明有却被筛没」。
        return runCatching {
            val startMs = System.currentTimeMillis()
            val name = LyricFallback.cleanBaseTitle(song.name).ifBlank { SongMatch.normalizedSearchTitle(song.name) }
            if (name.isBlank()) return null
            val verText = "${song.name} ${song.album}"
            val singerWords = SongMatch.searchSingerTerm(song.singer, verText)
            val programTag = VersionMatch.firstProgramTag(verText)
            val kws = listOfNotNull(
                if (singerWords.isNotBlank()) "$name $singerWords 伴奏" else null,
                if (programTag != null) "$name $programTag 伴奏" else null,
                "$name 伴奏"
            ).distinct()
            // 第一搜已召回足够候选时不再串行多搜两趟，省掉 1~4 秒等待；候选不足且首搜够快才补搜
            val firstBatch = runCatching { search(kws.first(), 25) }.getOrDefault(emptyList())
            val rawCands = ArrayList<Song>(firstBatch)
            if (firstBatch.distinctBy { it.id }.size < 12) {
                for (kwExtra in kws.drop(1).take(2)) {
                    if (System.currentTimeMillis() - startMs > 1_300L) break
                    rawCands.addAll(runCatching { search(kwExtra, 20) }.getOrDefault(emptyList()))
                }
            }
            val distinctCands = rawCands.distinctBy { it.id }.filter { it.id !in excludeIds }
            // 有明确目标歌手时只接受本人/该组合候选（防「张韶涵肖战版 Faded」被 Alan Walker 原版伴奏顶替）
            val singerOk = distinctCands.filter {
                singerWords.isBlank() || SongMatch.artistMatches(it.singer, song.singer) ||
                    SongMatch.textMentionsSinger(it.singer, song.singer, verText)
            }
            val candidates = (if (singerOk.isNotEmpty()) singerOk else if (singerWords.isBlank()) distinctCands else emptyList()).filter { c ->
                val l = c.name.lowercase()
                !l.contains("消音") && !l.contains("消声") && !l.contains("片段") && !l.contains("去伴奏") && !l.contains("纯人声") &&
                    !AccompanimentAdFilter.isAdText(c.name, c.album) && !AccompanimentAdFilter.isAdAuthor(c.singer) &&
                    !AccompanimentAdFilter.isUnwantedSound(c.name, c.album, baseName = name)
            }
            data class Sc(val song: Song, val score: Int, val durDiff: Long, val order: Int)
            val scored = ArrayList<Sc>(candidates.size)
            for ((idx, c) in candidates.withIndex()) {
                val sc = SongMatch.neteaseAccompanimentScore(
                    c.name, c.album, c.singer, c.durationMs,
                    song.name, song.singer, song.durationMs, verText
                )
                if (sc >= SongMatch.NETEASE_ACCOMP_PASS_SCORE) {
                    val diff = if (c.durationMs > 0L && song.durationMs > 0L) kotlin.math.abs(c.durationMs - song.durationMs) else Long.MAX_VALUE
                    scored.add(Sc(c, sc, diff, idx))
                }
            }
            if (scored.isEmpty()) {
                for ((idx, c) in candidates.withIndex()) {
                    val sc = looseAccompanimentScore(c, song, name) ?: continue
                    val diff = if (c.durationMs > 0L && song.durationMs > 0L) kotlin.math.abs(c.durationMs - song.durationMs) else Long.MAX_VALUE
                    scored.add(Sc(c, sc, diff, idx))
                }
            }
            if (scored.isEmpty()) {
                DiagLog.w("NE_ACCOMP_MISS", "网易云无可用伴奏（严格+宽松均空） name=${song.name} singer=${song.singer} raw=${candidates.size}")
                return null
            }
            scored.sortWith(compareByDescending<Sc> { it.score }.thenBy { it.durDiff }.thenBy { it.order })
            var tried = 0
            for (pick in scored.take(6)) {
                val elapsed = System.currentTimeMillis() - startMs
                if (elapsed > 2_900L || (tried >= 2 && elapsed > 1_900L)) break
                tried++
                val remainCap = (3_200L - elapsed).coerceIn(600L, 1_800L).toInt()
                val url = playerUrl(pick.song.id, forbidTrial = true, callTimeoutMs = remainCap) ?: continue
                if (AccompanimentAdFilter.isAdUrl(url)) continue
                DiagLog.i("NE_ACCOMP_OK", "id=${pick.song.id} score=${pick.score} durDiff=${pick.durDiff}ms title=${pick.song.name} singer=${pick.song.singer}")
                return Track(
                    url, TrackKind.PLATFORM_ACCOMP,
                    mapOf("Referer" to "https://music.163.com/"),
                    lyricHint = pick.song,
                    sourceId = id
                )
            }
            null
        }.getOrNull()
    }

    internal fun looseAccompanimentScore(c: Song, target: Song, baseTitle: String): Int? {
        val title = c.name.trim()
        val lower = title.lowercase()
        if (AccompanimentAdFilter.isAdText(title, c.album) || AccompanimentAdFilter.isAdAuthor(c.singer)) return null
        if (SongMatch.isPianoVersion(title, target.name) || SongMatch.isPianoVersion(c.album, target.name)) return null
        val banCn = listOf("导唱", "伴唱", "带唱", "变速", "加快", "慢速", "现场", "钢琴")
        if ((banCn + listOf("消音", "片段", "去伴奏", "纯人声")).any { lower.contains(it) }) return null
        if (Regex("\\b(dj|live|remix)\\b").containsMatchIn(lower)) return null
        val titleHasBz = lower.contains("伴奏") || lower.contains("instrumental")
        val singerHit = c.singer.isNotBlank() &&
            (SongMatch.textMentionsSinger(c.singer, target.singer) || SongMatch.artistMatches(c.singer, target.singer))
        val albumHasBz = c.album.lowercase().contains("伴奏") || c.album.lowercase().contains("instrumental")
        if (!titleHasBz && !(albumHasBz && singerHit)) return null

        val targetNorm = SongMatch.normName(baseTitle)
        if (targetNorm.isBlank()) return null
        if (!AccompanimentTitle.coreTitleMatches(title, baseTitle, c.singer)) return null

        val diff = if (c.durationMs > 0L && target.durationMs > 0L) kotlin.math.abs(c.durationMs - target.durationMs) else 0L
        if (diff > 45_000L) return null
        if (c.durationMs in 1L until 30_000L) return null

        var score = 40
        if (singerHit) score += 30
        if (titleHasBz) score += 5
        if (diff <= 5_000L) score += 15 else if (diff <= 15_000L) score += 8 else if (diff <= 25_000L) score += 3
        return score
    }

    // ---------------------------------------------------------------- 扫码登录

    override fun qrCreate(): QrHandle {
        val body = Http.get("https://music.163.com/api/login/qrcode/unikey?type=1", headers())
        val root = JsonParser.parseString(body).asJsonObject
        val code = root.get("code")?.asInt ?: -1
        if (code != 200) throw IllegalStateException("网易云二维码生成失败：code=$code")
        val key = root.get("unikey")?.asString ?: throw IllegalStateException("网易云二维码为空")
        // 网易云 App 扫码内容（官方网页版使用的格式）
        return QrHandle(id, key, "https://music.163.com/login?codekey=$key")
    }

    override fun qrPoll(handle: QrHandle): QrPollResult {
        val resp = Http.getResp(
            "https://music.163.com/api/login/qrcode/client/login?key=${handle.key}&type=1",
            headers()
        )
        val body = resp.body
        val root = JsonParser.parseString(body).asJsonObject
        val code = root.get("code")?.asInt ?: -1
        return when (code) {
            800 -> QrPollResult(QrState.EXPIRED, message = "二维码已失效")
            801 -> QrPollResult(QrState.WAITING)
            802 -> QrPollResult(QrState.SCANNED)
            803 -> {
                val merged = buildCookieFromSetCookie(resp.setCookies)
                if (merged.isBlank()) {
                    QrPollResult(QrState.ERROR, message = "登录成功但未取到 Cookie")
                } else {
                    val name = runCatching { fetchNickname(merged) }.getOrNull() ?: "网易云用户"
                    CookieVault.save(id, merged)
                    Prefs.setNickname(id, name)
                    QrPollResult(QrState.CONFIRMED, cookie = merged, nickname = name)
                }
            }
            else -> QrPollResult(QrState.ERROR, message = root.get("message")?.asString ?: "登录失败")
        }
    }

    private fun buildCookieFromSetCookie(setCookies: List<String>): String {
        // Set-Cookie: MUSIC_U=xxx; Path=/; ... 只取 key=value
        val pairs = setCookies.mapNotNull { raw ->
            val first = raw.substringBefore(";").trim()
            if (first.contains("=")) first else null
        }.filter { it.isNotBlank() }
        return pairs.joinToString("; ")
    }
}
