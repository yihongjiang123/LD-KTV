package com.ld.ktv.source

import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.util.DiagLog
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 5sing 原创音乐基地（伴奏主音源，免登录）。
 * 伴奏检索严格规则：
 *  - 关键词优先 = 歌名 + 歌手；该关键词在伴奏栏筛不出达标结果时，再用 歌名 + 歌手 + 原版伴奏；
 *  - 在伴奏栏筛选：只收返回类型 typeEname == "bz" 的条目（上游接口 type 参数服务端忽略，会在列表里混 yc/fc），
 *    不再仅凭标题含“伴奏”把非伴奏栏条目放进候选；
 *  - 伴奏栏内只按标题打分（SongMatch.fivesingAccompanimentScore），绝不读取上传者/originSinger 校验；
 *  - 流式页内打分：单条候选到手立即算分，第一条达标即标记本页命中，本页已返回的数据做完轻量候选池后停止翻页；
 *  - 单页超时、最多重试 1 次、最多翻 3 页；候选池有上限且优先最高分。
 */
class FivesingSource : MusicSource {

    override val id = "fivesing"
    override val label = "5sing"

    private val referer = "https://5sing.kugou.com/"
    private val htmlTag = Regex("<[^>]+>")

    private fun headers(): Map<String, String> = mapOf("Referer" to referer)

    internal var pageLoaderForTest: ((keyword: String, page: Int) -> String)? = null
    internal var urlLoaderForTest: ((songId: String, type: String) -> String)? = null
    internal var nowMsProviderForTest: (() -> Long)? = null
    @Volatile internal var realSearchHttpCallsForTest: Int = 0
        private set

    // 5sing 搜索平台硬限制：同一 IP 每分钟第 11 次返回 list:null 并封 60 秒。
    // 实例级滑动窗口预算 9 次/分钟 + 限流后 60s 冷却 + 有界 4 条身份缓存，防止把全局搜索打进黑名单。
    private val rateLock = Any()
    private val searchCallTimes = ArrayDeque<Long>()
    private val cacheLock = Any()
    private val accompCache = LinkedHashMap<String, Pair<Long, Track>>(4, 0.75f, true)
    @Volatile private var rateLimitedUntilMs = 0L

    constructor()
    internal constructor(
        pageLoader: (keyword: String, page: Int) -> String,
        urlLoader: ((songId: String, type: String) -> String)? = null
    ) {
        pageLoaderForTest = pageLoader
        urlLoaderForTest = urlLoader
    }

    override fun cookie(): String? = null
    override fun isLoggedIn(): Boolean = true
    override fun nickname(): String? = "5sing"
    override fun saveCookieAndVerify(cookie: String): String? = "5sing 用户"
    override fun clearLogin() = Unit

    override fun search(keyword: String, limit: Int): List<Song> {
        val kw = keyword.trim()
        if (kw.isEmpty()) return emptyList()
        val body = fetchPageBody(kw, 1) ?: return emptyList()
        return parsePageSongs(body).take(limit.coerceIn(1, 40))
    }

    private data class ScoredAccomp(val song: Song, val score: Int, val order: Int)

    override fun accompaniment(song: Song): Track? = accompanimentExcluding(song, emptySet())

    fun accompanimentExcluding(song: Song, excludeIds: Set<String>): Track? {
        val start = System.currentTimeMillis()
        val singer = SongMatch.searchSingerTerm(song.singer)
        val name = SongMatch.normalizedSearchTitle(song.name)
        if (name.isBlank()) {
            DiagLog.w("5SING_SEARCH", "关键词为空 identity=${SongMatch.cacheIdentity(song)}")
            return null
        }
        // 优先“歌名 歌手”，在伴奏栏筛不出达标结果再用“歌名 歌手 原版伴奏”
        val kw1 = listOf(name, singer).filter { it.isNotBlank() }.joinToString(" ")
        val kw2 = listOf(name, singer, "原版伴奏").filter { it.isNotBlank() }.joinToString(" ")
        val keywords = listOf(kw1, kw2).distinct()
        val identity = SongMatch.cacheIdentity(song)
        val nowStart = nowMs()
        synchronized(cacheLock) {
            accompCache[identity]?.let { (ts, cachedTrack) ->
                val cachedItemId = cachedTrack.lyricHint?.id ?: ""
                if (nowStart - ts in 0 until ACCOMP_CACHE_TTL_MS && cachedItemId !in excludeIds) {
                    DiagLog.i("5SING_CACHE_HIT", "identity=$identity 命中内存伴奏缓存，不占上游搜索配额")
                    return cachedTrack
                }
                accompCache.remove(identity)
            }
        }
        val cooldownLeft = rateLimitedUntilMs - nowStart
        if (cooldownLeft > 0L) {
            DiagLog.w("5SING_COOLDOWN_SKIP", "上游搜索冷却中剩余=${cooldownLeft}ms identity=$identity 快速回落")
            return null
        }
        DiagLog.i("5SING_SEARCH", "start kw1=$kw1 kw2=$kw2 identity=$identity")

        var totalAttempts = 0
        var pagesFetched = 0
        var lastKw = kw1
        var abortAll = false

        outer@ for ((stageIdx, kw) in keywords.withIndex()) {
            lastKw = kw
            val stage = stageIdx + 1
            for (page in 1..MAX_PAGES) {
                // 单次解析总搜索页数硬上限：防止两组关键词合计翻页耗尽 9 次/分钟配额
                if (pagesFetched >= MAX_TOTAL_PAGES_PER_CALL) {
                    DiagLog.w("5SING_PAGE_BUDGET", "单次解析搜索页数达 $MAX_TOTAL_PAGES_PER_CALL 页上限，停止翻页")
                    break@outer
                }
                if (Thread.currentThread().isInterrupted) return null
                val body = fetchPageBodyWithBudget(kw, page) { totalAttempts++ }
                if (body == null) {
                    DiagLog.w("5SING_PAGE", "stage=$stage kw=$kw page=$page 拉取失败，停止后续请求 attempts=$totalAttempts")
                    abortAll = true
                    break@outer
                }
                pagesFetched++
                val root = runCatching { JSONObject(body) }.getOrNull()
                if (root == null) { abortAll = true; break@outer }
                val arr = root.optJSONArray("list")
                if (arr == null) {
                    // 实测平台限流返回 HTTP 200 + {"list":null,"pageInfo":{"cur":0,"totalCount":0}}
                    if (isRateLimitBody(root)) {
                        rateLimitedUntilMs = nowMs() + RATE_LIMIT_COOLDOWN_MS
                        DiagLog.w("5SING_RATE_LIMIT", "上游搜索触发限流(list=null cur=0)，立即停翻页并冷却60s identity=$identity")
                    } else {
                        DiagLog.w("5SING_NULL_LIST", "stage=$stage page=$page 返回非数组列表，停止请求 identity=$identity")
                    }
                    abortAll = true
                    break@outer
                }
                val pool = ArrayList<ScoredAccomp>(MAX_POOL_PER_PAGE)
                var bzCount = 0
                var candidateOrder = 0
                for (i in 0 until minOf(arr.length(), 60)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val type = o.optString("typeEname")
                    // 在伴奏栏里面筛：只收伴奏栏(type=bz)条目，不收标题带“伴奏”的 yc/fc 条目
                    if (type != "bz") continue
                    bzCount++
                    val title = stripHtml(o.optString("songName"))
                    // 钢琴版伴奏（含「歌名 歌手(钢琴版)」）直接排除，不进候选池也不取链
                    if (SongMatch.isPianoVersion(title, song.name)) continue
                    val nickName = stripHtml(o.optString("nickName")).trim()
                    val originSingerRaw = stripHtml(o.optString("originSinger")).trim()
                    val styleTag = stripHtml(o.optString("style")).trim()
                    // 原唱歌手字段本身是「听伴奏点进来」类引流 bait 的直接排除；歌名与歌手精确匹配，原版伴奏优先
                    if (originSingerRaw.contains("听伴奏") || originSingerRaw.contains("点进来")) continue
                    val score = SongMatch.fivesingExactAccompanimentScore(title, originSingerRaw, song.name, song.singer)
                    val cleanMeta = !AccompanimentAdFilter.isAdText(title, nickName, styleTag) &&
                        !AccompanimentAdFilter.isAdAuthor(nickName) &&
                        !AccompanimentAdFilter.isAdDescription(styleTag) &&
                        !AccompanimentAdFilter.isUnwantedSound(title, styleTag, baseName = name)
                    if (score >= SongMatch.FIVESING_PASS_SCORE && cleanMeta) {
                        val songId = cleanId(o.optString("songId"))
                        if (songId.isNotEmpty() && songId !in excludeIds) {
                            if (pool.isEmpty()) {
                                DiagLog.i("5SING_FIRST_HIT", "stage=$stage kw=$kw page=$page index=$i score=$score title=$title")
                            }
                            val item = Song(
                                sourceId = id,
                                id = songId,
                                name = title,
                                singer = stripHtml(o.optString("originSinger")).ifBlank { stripHtml(o.optString("singer")) },
                                album = "",
                                durationMs = 0L,
                                extra = mapOf("songId" to songId, "type" to type, "score" to score.toString(), "uploader" to nickName)
                            )
                            offerPool(pool, ScoredAccomp(item, score, candidateOrder), MAX_POOL_PER_PAGE)
                        }
                    }
                    candidateOrder++
                }

                if (pool.isNotEmpty()) {
                    val wantLive = versionLikeLive(song)
                    val sorted = pool.sortedWith(
                        compareByDescending<ScoredAccomp> { it.score }
                            .thenBy { fsTiePenalty(it.song.name, song.name, wantLive) }
                            .thenBy { it.order }
                    )
                    DiagLog.i(
                        "5SING_POOL",
                        "伴奏栏命中 kw=$kw page=$page bzCount=$bzCount pool=${sorted.size} topScore=${sorted.first().score} " +
                            "costMs=${System.currentTimeMillis() - start}"
                    )
                    // 高分优先；最高条取链失败时最多试前 3 条，防止坏链直接放弃
                    for (pick in sorted.take(3)) {
                        val resolved = resolveUrlWithRetry(pick.song.extra["songId"] ?: pick.song.id, "bz")
                        if (resolved != null && !AccompanimentAdFilter.isAdUrl(resolved.first)) {
                            val quality = resolved.second
                            DiagLog.i(
                                "5SING_ACCOMP_OK",
                                "id=${pick.song.id} q=$quality score=${pick.score} pages=$pagesFetched " +
                                    "attempts=$totalAttempts costMs=${System.currentTimeMillis() - start}"
                            )
                            val track = Track(
                                resolved.first,
                                TrackKind.PLATFORM_ACCOMP,
                                mapOf("Referer" to referer),
                                lyricHint = pick.song,
                                sourceId = "fivesing"
                            )
                            synchronized(cacheLock) {
                                accompCache[identity] = nowMs() to track
                                while (accompCache.size > MAX_ACCOMP_CACHE) {
                                    val eldest = accompCache.entries.firstOrNull()?.key
                                    if (eldest != null) accompCache.remove(eldest) else break
                                }
                            }
                            return track
                        }
                    }
                    DiagLog.w("5SING_URL_FAIL", "候选池 ${pool.size} 条但前 3 条均取链失败，停止本次解析")
                    abortAll = true
                    break@outer
                } else {
                    DiagLog.i(
                        "5SING_PAGE",
                        "stage=$stage kw=$kw page=$page 伴奏栏(bz)=$bzCount 条但无达标候选(>=$SongMatch.FIVESING_PASS_SCORE)" +
                            if (stage == 1) "，视页数预算继续或切换原版伴奏词" else "，继续下一页"
                    )
                }
            }
        }
        if (!abortAll) {
            DiagLog.w(
                "5SING_MISS",
                "kwLast=$lastKw pages=$pagesFetched attempts=$totalAttempts costMs=${System.currentTimeMillis() - start}"
            )
        }
        return null
    }

    private fun versionLikeLive(song: Song): Boolean {
        val v = "${song.name} ${song.extra["version"] ?: ""}".lowercase()
        return v.contains("live") || v.contains("现场") || v.contains("时光音乐会")
    }

    private fun fsTiePenalty(title: String, targetName: String, wantLive: Boolean): Int {
        var p = SongMatch.fivesingTiePenalty(title, targetName)
        val t = title.lowercase()
        if (!wantLive && (t.contains("live") || t.contains("现场") || t.contains("时光音乐会"))) p += 4
        if (t.contains("5d") || t.contains("制作版")) p += 2
        return p
    }

    /** 取链失败有界重试：MAX_RETRIES=1（总共最多 2 次请求）， hq->lq->sq 选低解码压力 MP3。 */
    private fun resolveUrlWithRetry(songId: String, type: String): Pair<String, String>? {
        for (attempt in 0..MAX_RETRIES) {
            if (Thread.currentThread().isInterrupted) return null
            val u = resolveUrlOnce(songId, type)
            if (u != null) return u
            DiagLog.w("5SING_URL_RETRY", "songId=$songId attempt=${attempt + 1}/$MAX_RETRIES")
        }
        return null
    }

    private fun resolveUrlOnce(songId: String, type: String): Pair<String, String>? {
        val body = runCatching {
            urlLoaderForTest?.invoke(songId, type) ?: Http.get(
                "http://mobileapi.5sing.kugou.com/song/getSongUrl?songid=$songId&songtype=$type",
                headers(), PAGE_CONNECT_TIMEOUT_MS, PAGE_READ_TIMEOUT_MS
            )
        }.getOrNull() ?: return null
        return parsePlayUrlBody(body)
    }

    internal fun parsePlayUrlBody(body: String): Pair<String, String>? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (root.optInt("code", -1) != 1000) return null
        val data = root.optJSONObject("data") ?: return null
        // hq 为 320K MP3，解码内存/CPU 低于 sq 无损；无 hq 时正常回退 lq
        for (quality in arrayOf("hq", "lq", "sq")) {
            val direct = data.optString("${quality}url").takeIf { it.startsWith("http") }
            val backup = data.optString("${quality}url_backup").takeIf { it.startsWith("http") }
            val pick = direct ?: backup
            if (pick != null) return pick to quality
        }
        return null
    }

    private fun fetchPageBodyWithBudget(kw: String, page: Int, onAttempt: () -> Unit): String? {
        for (attempt in 0..MAX_RETRIES) {
            if (!reserveSearchSlot()) {
                DiagLog.w("5SING_RATE_BUDGET", "本实例 60s 搜索预算达 ${MAX_SEARCH_CALLS_PER_WINDOW} 次，立即停止并快速回落，保护后续歌曲")
                return null
            }
            onAttempt()
            if (Thread.currentThread().isInterrupted) return null
            val body = try {
                fetchPageBodyOrThrow(kw, page)
            } catch (e: Throwable) {
                DiagLog.w("5SING_HTTP_FAIL", "kw=$kw page=$page attempt=${attempt + 1} ex=${e.javaClass.simpleName}:${e.message}")
                null
            }
            if (!body.isNullOrBlank()) return body
            if (attempt < MAX_RETRIES) {
                DiagLog.w("5SING_PAGE_RETRY", "kw=$kw page=$page retry=${attempt + 1}")
                try { Thread.sleep(120L) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return null }
            }
        }
        return null
    }

    private fun fetchPageBody(keyword: String, page: Int): String? {
        if (!reserveSearchSlot()) return null
        return runCatching { fetchPageBodyOrThrow(keyword, page) }.getOrNull()
    }

    private fun reserveSearchSlot(): Boolean = synchronized(rateLock) {
        val now = nowMs()
        while (searchCallTimes.isNotEmpty() && now - searchCallTimes.first() >= RATE_WINDOW_MS) {
            searchCallTimes.removeFirst()
        }
        if (searchCallTimes.size >= MAX_SEARCH_CALLS_PER_WINDOW) return false
        searchCallTimes.addLast(now)
        true
    }

    private fun nowMs(): Long = nowMsProviderForTest?.invoke() ?: System.currentTimeMillis()

    private fun isRateLimitBody(root: JSONObject): Boolean {
        val pi = root.optJSONObject("pageInfo")
        return pi == null || (pi.optInt("cur", 0) == 0 && pi.optInt("totalCount", 0) == 0)
    }

    fun trimForMemory() {
        synchronized(cacheLock) {
            val last = accompCache.entries.lastOrNull()
            accompCache.clear()
            if (last != null) accompCache[last.key] = last.value
        }
    }

    internal fun accompCacheSizeForTest(): Int = synchronized(cacheLock) { accompCache.size }

    private fun fetchPageBodyOrThrow(keyword: String, page: Int): String {
        if (pageLoaderForTest == null) realSearchHttpCallsForTest++
        return pageLoaderForTest?.invoke(keyword, page) ?: Http.get(
            "http://search.5sing.kugou.com/home/json?keyword=" +
                URLEncoder.encode(keyword, "UTF-8") + "&sort=1&page=$page&filter=0&type=0",
            headers(), PAGE_CONNECT_TIMEOUT_MS, PAGE_READ_TIMEOUT_MS
        )
    }


    private fun parsePageSongs(body: String): List<Song> {
        val list = runCatching { JSONObject(body).optJSONArray("list") }.getOrNull() ?: return emptyList()
        val out = linkedMapOf<String, Song>()
        for (i in 0 until minOf(list.length(), 60)) {
            val o = list.optJSONObject(i) ?: continue
            val songId = cleanId(o.optString("songId"))
            if (songId.isEmpty()) continue
            val type = o.optString("typeEname")
            val name = stripHtml(o.optString("songName"))
            val origin = stripHtml(o.optString("originSinger"))
            val singer = origin.ifBlank { stripHtml(o.optString("singer")) }
            out[songId] = Song(
                sourceId = id,
                id = songId,
                name = name,
                singer = singer,
                album = origin,
                durationMs = 0L,
                extra = mapOf("songId" to songId, "type" to type, "origin" to origin, "size" to o.optString("songSize"))
            )
        }
        return out.values.toList()
    }

    private fun offerPool(pool: MutableList<ScoredAccomp>, item: ScoredAccomp, max: Int) {
        if (pool.size < max) {
            pool.add(item)
            return
        }
        val minIdx = pool.indices.minByOrNull { pool[it].score } ?: return
        if (item.score > pool[minIdx].score) pool[minIdx] = item
    }

    private fun cleanId(raw: String?): String = raw.orEmpty().takeIf { it.isNotBlank() && it != "null" } ?: ""
    private fun stripHtml(raw: String): String = raw.replace(htmlTag, "").trim()

    private fun detail(song: Song): JSONObject? = runCatching {
        val songId = song.extra["songId"] ?: song.id
        val type = song.extra["type"] ?: return@runCatching null
        val url = "http://mobileapi.5sing.kugou.com/song/newget?songid=$songId&songtype=$type&songfields=&userfields="
        JSONObject(Http.get(url, headers(), PAGE_CONNECT_TIMEOUT_MS, PAGE_READ_TIMEOUT_MS)).optJSONObject("data")
    }.getOrNull()

    override fun lyric(song: Song): Lyric? = runCatching {
        val data = detail(song) ?: return null
        val lrc = data.optString("dynamicWords")
        if (lrc.isBlank()) null else LrcParser.parse(lrc).takeIf { !it.isEmpty }
    }.getOrNull()

    override fun coverUrl(song: Song): String? {
        song.extra["cover"]?.takeIf { it.isNotBlank() }?.let { return it }
        return null
    }

    override fun original(song: Song): Track? {
        val type = song.extra["type"] ?: ""
        if (type == "yc" || type == "fc") {
            val u = resolveUrlWithRetry(song.extra["songId"] ?: song.id, type)?.first ?: return null
            return Track(u, TrackKind.ORIGINAL, mapOf("Referer" to referer), sourceId = "fivesing")
        }
        val kw = "${SongMatch.canonicalSinger(song.singer)} ${SongMatch.normalizedSearchTitle(song.name)}".trim()
        val vocal = search(kw, 12).firstOrNull {
            val t = it.extra["type"]
            (t == "yc" || t == "fc") && SongMatch.sameName(it.name, song.name) &&
                SongMatch.textMentionsSinger(it.name, song.singer)
        } ?: return null
        val u = resolveUrlWithRetry(vocal.extra["songId"] ?: vocal.id, vocal.extra["type"] ?: "")?.first ?: return null
        return Track(u, TrackKind.ORIGINAL, mapOf("Referer" to referer), lyricHint = vocal, sourceId = "fivesing")
    }

    override fun qrCreate(): QrHandle = throw IllegalStateException("5sing 免登录，无需扫码")
    override fun qrPoll(handle: QrHandle): QrPollResult = throw IllegalStateException("5sing 免登录，无需扫码")

    companion object {
        const val PAGE_CONNECT_TIMEOUT_MS = 1_800
        const val PAGE_READ_TIMEOUT_MS = 2_500
        const val MAX_RETRIES = 1
        const val MAX_PAGES = 3
        const val MAX_TOTAL_PAGES_PER_CALL = 4
        const val MAX_SEARCH_CALLS_PER_WINDOW = 9
        const val RATE_WINDOW_MS = 60_000L
        const val RATE_LIMIT_COOLDOWN_MS = 60_000L
        const val ACCOMP_CACHE_TTL_MS = 5 * 60_000L
        private const val MAX_ACCOMP_CACHE = 4
        private const val MAX_POOL_PER_PAGE = 12
    }
}
