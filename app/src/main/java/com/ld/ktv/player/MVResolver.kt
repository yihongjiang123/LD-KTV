package com.ld.ktv.player

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.source.SongMatch
import com.ld.ktv.util.CookieVault
import com.ld.ktv.util.DiagLog
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * B 站 MV 专用解析（音画分离：MV 静音只出画面，声音仍走 5sing 伴奏链）：
 *  1. 搜索基准固定为「归一化歌手 + 歌名」，绝不拿视频标题覆盖目标歌手/歌名；
 *  2. 排序：歌手官号/官摄现场 > 节目现场 > 粉丝自制 MV；锐评/音高对比/测评解析大幅降分排最后（不硬拒）；
 *  3. 歌手从标题/简介/标签/UP主名/UP主页签名匹配，低阈值 + 空严格集兜底池；
 *  4. 流选型：HLS 优先（若上游下发），否则硬解 H.264 单轨 DASH（关闭 ABR 降档、跳 AV1/HEVC），MP4 应急；
 *  5. 取流与拉流请求头分离：playurl 用浏览器 UA 取全原始档，CDN 拉流用 BiliTV 客户端 UA + Referer + Cookie。
 */
object MVResolver {

    enum class StreamKind { HLS, DASH_H264, PROGRESSIVE_H264 }

    enum class FailureType { NO_CANDIDATE, RESOLVE_FAILED, RENDER_OR_OOM }

    enum class FailureReason { NONE, NO_CANDIDATE, RESOLVE_FAILED, NETWORK_TIMEOUT, COPYRIGHT_REGION_VIP }

    data class MvClip(
        val url: String,
        val headers: Map<String, String>,
        val manifestUri: String? = null,
        val streamKind: StreamKind = StreamKind.PROGRESSIVE_H264,
        val width: Int = 0,
        val height: Int = 0,
        val quality: Int = 0,
        val codecId: Int = 7,
        val expiresAtSec: Long = 0L,
        val bvid: String = "",
        val cid: String = "",
        val cacheKey: String = "",
        /** MV 来源标识："kugou"（酷狗优先）或 "bilibili"（靠后兜底）。 */
        val sourceTag: String = "bilibili"
    )

    const val PASS_MV = 30
    const val MV_FAULT_NO_CANDIDATE = "MV_FAULT_NO_CANDIDATE"
    const val MV_FAULT_RESOLVE_FAILED = "MV_FAULT_RESOLVE_FAILED"
    const val MV_FAULT_RENDER_OR_OOM = "MV_FAULT_RENDER_OR_OOM"

    const val MV_LOG_SORTED = "[MV] B站搜索成功，候选列表已打分排序"
    const val MV_LOG_NO_CANDIDATE_BUILTIN = "[MV] 无合格候选，切换内置备用 MV"
    const val MV_LOG_RESOLVE_FAILED_BUILTIN = "[MV] 解析播放地址失败，切换内置备用 MV"
    const val MV_LOG_PLAYER_ERROR_BUILTIN = "[MV] 播放器异常，切换内置备用 MV"

    /**
     * BiliTV 客户端 UA（严格裸串）：CDN 做 UA 防盗链精确匹配——加 "(Linux; Android...)" 后缀也会 403，
     * 而 "BiliTV/5.15.0" 裸串实测 DASH 主/备 CDN 均 206。切勿追加括号后缀。
     */
    const val BILI_MEDIA_UA = "BiliTV/5.15.0"
    private const val BILI_COOKIE = "buvid3=LDKTV00-1111-2222-3333-444444444444infoc"
    private const val MV_CACHE_TTL_MS = 8 * 60 * 1000L

    private val fixedSeq = AtomicInteger(1)
    private val resolveLock = java.util.concurrent.locks.ReentrantLock()

    /** 有界锁：旧预热/切歌残留任务未退出时最多等 lockMs，避免新歌 MV 无限卡在 synchronized 上。 */
    private fun <T> withMvLock(lockMs: Long = 1_800L, block: () -> T): T? {
        val got = try {
            resolveLock.tryLock(lockMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!got) {
            DiagLog.w("MV_LOCK_BUSY", "MV 解析锁占用超时 ${lockMs}ms，立即让位兜底链路")
            return null
        }
        return try {
            block()
        } finally {
            resolveLock.unlock()
        }
    }

    @Volatile private var biliCandPoolKey: String? = null
    @Volatile private var biliCandPool: List<Pair<String, String>> = emptyList()

    @Volatile private var cachedMvKey: String? = null
    @Volatile private var cachedMvValue: MvClip? = null
    @Volatile private var cachedMvAt: Long = 0L

    @Volatile var lastFailureType: FailureType? = null
        private set
    @Volatile var lastFailureDetail: String = ""
        private set
    @Volatile var lastFailureReason: FailureReason = FailureReason.NONE
        private set
    @Volatile private var lastCandidateNetworkTimeout = false
    @Volatile private var lastCandidateRestricted = false

    private val upCardLru = object : android.util.LruCache<String, String>(8) {}

    // 离线可重复测试注入点（生产默认 null，完全走真实网络）
    internal var searchLoaderForTest: ((keyword: String) -> JsonArray?)? = null
    internal var playUrlLoaderForTest: ((bvid: String, cid: String, dash: Boolean) -> String?)? = null
    internal var probeLoaderForTest: ((url: String, headers: Map<String, String>) -> Boolean)? = null
    internal var searchHttpGetForTest: ((url: String) -> String)? = null
    internal var playUrlHttpGetForTest: ((url: String) -> String)? = null
    internal var mvLogSinkForTest: ((String) -> Unit)? = null

    internal fun emitMvLog(message: String, detail: String = "", warn: Boolean = false) {
        mvLogSinkForTest?.invoke(message)
        if (warn) DiagLog.w(message, detail) else DiagLog.i(message, detail)
    }

    fun findMv(song: Song, cacheDir: File? = null): MvClip? = findMvInternal(song, cacheDir, 9_000L)

    fun findMv(song: Song, cacheDir: File?, budgetMs: Long): MvClip? = findMvInternal(song, cacheDir, budgetMs)

    private fun findMvInternal(song: Song, cacheDir: File?, budgetMs: Long): MvClip? = withMvLock(1_800L) {
        val identity = SongMatch.cacheIdentity(song) + "|" + com.ld.ktv.source.VersionMatch.versionCacheKey(song)
        val now = System.currentTimeMillis()
        val deadlineMs = now + budgetMs.coerceIn(2_500L, 15_000L)
        val cached = cachedMvValue
        if (cached != null && cachedMvKey == identity && now - cachedMvAt < MV_CACHE_TTL_MS &&
            isUrlFresh(cached.url.ifBlank { extractFirstUrl(cached.manifestUri) }) &&
            (cached.manifestUri.isNullOrBlank() || !cached.manifestUri.startsWith("file://") ||
                File(cached.manifestUri.removePrefix("file://")).isFile) &&
            (cached.expiresAtSec <= 0L || cached.expiresAtSec > now / 1000L + 45)
        ) {
            lastFailureType = null
            return@withMvLock cached
        }
        clearCachedManifestOnly()
        lastFailureReason = FailureReason.NONE

        val searchKeywords = buildSearchKeywords(song)
        var sawSearchTimeout = false
        var ordered: List<CandidateEntry> = emptyList()
        var lastScoredCount = 0
        for (searchKeyword in searchKeywords) {
            if (Thread.currentThread().isInterrupted || System.currentTimeMillis() > deadlineMs - 300L) return@withMvLock null
            val raw: JsonArray? = if (searchLoaderForTest != null) {
                runCatching { searchLoaderForTest?.invoke(searchKeyword) }.getOrNull()
            } else {
                val sr = biliSearch(URLEncoder.encode(searchKeyword, "UTF-8"))
                if (sr.networkTimeoutAfterRetry) {
                    sawSearchTimeout = true
                    lastFailureType = FailureType.RESOLVE_FAILED
                    lastFailureReason = FailureReason.NETWORK_TIMEOUT
                    lastFailureDetail = "B站搜索网络超时 kw=$searchKeyword，继续尝试后续关键词/候选"
                    DiagLog.w(MV_FAULT_RESOLVE_FAILED, lastFailureDetail)
                    continue
                }
                sr.items
            }
            if (raw == null || raw.size() == 0) continue
            val objects = raw.take(30).mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
            if (objects.isEmpty()) continue

            val upInfoMap = HashMap<String, String>()
            val mids = objects.mapNotNull { it.get("mid")?.asLongOrNullSafe()?.toString() }
                .distinct().take(2)
            for (mid in mids) {
                val cachedCard = upCardLru.get(mid)
                if (cachedCard != null) upInfoMap[mid] = cachedCard
                else fetchUpCardInfo(mid)?.let {
                    upCardLru.put(mid, it)
                    upInfoMap[mid] = it
                }
            }

            val entries = objects.mapNotNull { o -> toCandidate(o, song, upInfoMap) }
            lastScoredCount = entries.size
            val strict = entries.filter { it.eligible }.sortedWith(candidateComparator)
            val ord = strict.distinctBy { it.bvid }
            emitMvLog(MV_LOG_SORTED, "scored=${entries.size} eligible=${ord.size} top=${ord.firstOrNull()?.bvid.orEmpty()} kw=$searchKeyword")
            DiagLog.i("MV_CANDIDATE", "strict=${strict.size} pool=${ord.size} kw=$searchKeyword")
            if (ord.isNotEmpty()) {
                ordered = ord
                biliCandPoolKey = identity
                biliCandPool = ord.take(5).map { it.bvid to (it.cid ?: "") }
                break
            }
        }
        val searchKeyword = searchKeywords.lastOrNull().orEmpty()
        if (ordered.isEmpty()) {
            if (sawSearchTimeout) {
                lastFailureType = FailureType.RESOLVE_FAILED
                lastFailureReason = FailureReason.NETWORK_TIMEOUT
                lastFailureDetail = lastFailureDetail.ifBlank { "B站搜索超时 kw=$searchKeyword" }
                DiagLog.w(MV_FAULT_RESOLVE_FAILED, lastFailureDetail)
                return@withMvLock null
            }
            lastFailureType = FailureType.NO_CANDIDATE
            lastFailureReason = FailureReason.NO_CANDIDATE
            lastFailureDetail = "筛选打分后无合格候选（含同名异歌手/节目不符/片长不足） kw=$searchKeyword"
            DiagLog.w(MV_FAULT_NO_CANDIDATE, lastFailureDetail)
            return@withMvLock null
        }

        // 候选已找到但解析失败：最多串行尝试 3 个候选；超时重试仍失败或版权/地区/会员受限立即停止转内置
        var lastError = ""
        for (c in ordered.take(3)) {
            if (Thread.currentThread().isInterrupted || System.currentTimeMillis() > deadlineMs - 300L) return@withMvLock null
            lastCandidateNetworkTimeout = false
            lastCandidateRestricted = false
            val clip = runCatching { resolveForPair(c.bvid, c.cid ?: bilibiliCid(c.bvid), cacheDir) }.getOrNull()
            if (clip != null) {
                val taggedClip = clip.copy(cacheKey = identity)
                cachedMvKey = identity
                cachedMvValue = taggedClip
                cachedMvAt = System.currentTimeMillis()
                lastFailureType = null
                lastFailureReason = FailureReason.NONE
                lastFailureDetail = ""
                return@withMvLock taggedClip.also {
                DiagLog.i(
                    "MV_RESOLVE_OK",
                    "bvid=${it.bvid} kind=${it.streamKind} ${it.width}x${it.height} q=${it.quality} " +
                        "watermark=source_stream_no_overlay"
                )
                }
            }
            lastError = "bvid=${c.bvid} 无可用 H.264 流或探针失败"
            DiagLog.w("MV_TRY_NEXT", lastError)
            if (lastCandidateNetworkTimeout || lastCandidateRestricted) break
        }

        lastFailureType = FailureType.RESOLVE_FAILED
        lastFailureReason = when {
            lastCandidateNetworkTimeout -> FailureReason.NETWORK_TIMEOUT
            lastCandidateRestricted -> FailureReason.COPYRIGHT_REGION_VIP
            else -> FailureReason.RESOLVE_FAILED
        }
        if (lastCandidateNetworkTimeout) lastError = "播放地址网络超时，重试一次仍失败：" + lastError
        if (lastCandidateRestricted) lastError = "版权/地区/会员限制：" + lastError
        lastFailureDetail = "已找到 ${lastScoredCount} 个候选但取流失败：$lastError"
        DiagLog.w(MV_FAULT_RESOLVE_FAILED, lastFailureDetail)
        return@withMvLock null
    }

    /** B 站同一首歌的备选 BV 候选：当前 BV 取流/起播失败时免重搜直接顺延下一条 B 站 MV。 */
    fun nextBiliCandidateClip(song: Song, excludeBvid: String, cacheDir: File?, budgetMs: Long = 4_500L): MvClip? {
        val identity = SongMatch.cacheIdentity(song) + "|" + com.ld.ktv.source.VersionMatch.versionCacheKey(song)
        return withMvLock(1_200L) {
            val pool = if (biliCandPoolKey == identity) biliCandPool else emptyList()
            val remain = budgetMs - 200L
            val subDeadline = System.currentTimeMillis() + remain
            for ((bv, cidRaw) in pool) {
                if (bv == excludeBvid || Thread.currentThread().isInterrupted) continue
                if (System.currentTimeMillis() > subDeadline) break
                val cid = cidRaw.ifBlank { bilibiliCid(bv) ?: "" }
                if (cid.isBlank()) continue
                val clip = runCatching { resolveForPair(bv, cid, cacheDir) }.getOrNull() ?: continue
                val tagged = clip.copy(cacheKey = identity)
                cachedMvKey = identity
                cachedMvValue = tagged
                cachedMvAt = System.currentTimeMillis()
                lastFailureType = null
                DiagLog.i("MV_BILI_ALT_BVID", "顺延备选 B 站 MV bvid=$bv")
                return@withMvLock tagged
            }
            null
        }
    }

    private class CandidateEntry(
        val o: JsonObject,
        val bvid: String,
        val cid: String?,
        val durationMs: Long,
        val score: Int,
        val singerHit: Boolean,
        val eligible: Boolean
    )

    private val candidateComparator = compareByDescending<CandidateEntry> { it.score }
        .thenByDescending { it.eligible }

    private fun toCandidate(o: JsonObject, song: Song, upInfoMap: Map<String, String>): CandidateEntry? {
        val bvid = o.get("bvid")?.asString?.takeIf { it.isNotBlank() } ?: return null
        val mid = o.get("mid")?.asLongOrNullSafe()?.toString()
        val score = biliScore(o, song, mid?.let { upInfoMap[it] })
        if (score <= -999) return null
        val singerHit = hasSingerEvidence(o, song, mid?.let { upInfoMap[it] })
        val eligible = score >= PASS_MV && (song.singer.isBlank() || singerHit) && programAndDurationOk(o, song)
        val cid = o.get("cid")?.asString?.takeIf { it.isNotBlank() && it != "null" }
        return CandidateEntry(
            o, bvid, cid, parseBiliDuration(o.get("duration")?.asString ?: ""), score, singerHit, eligible
        )
    }

    private fun buildSearchKeyword(song: Song): String {
        val versionText = "${song.name} ${song.album}"
        val singer = SongMatch.searchSingerTerm(song.singer, versionText)
        val name = com.ld.ktv.source.LyricFallback.cleanBaseTitle(song.name)
            .ifBlank { SongMatch.normalizedSearchTitle(song.name) }
        val pt = com.ld.ktv.source.VersionMatch.firstProgramTag(versionText)
        val parts = if (pt != null) listOf(name, singer, pt) else listOf(singer, name)
        return parts.filter { it.isNotBlank() }.joinToString(" ")
    }

    private fun buildSearchKeywords(song: Song): List<String> {
        val primary = buildSearchKeyword(song)
        val versionText = "${song.name} ${song.album}"
        val tp = com.ld.ktv.source.VersionMatch.programTags(versionText)
        if (tp.isEmpty()) return listOf(primary)
        // 带明确节目的目标：主关键词严筛无货时换「节目 歌手 歌名」再试一次（仅限节目歌曲，不影响普通歌曲的搜索次数契约）
        val singer = SongMatch.searchSingerTerm(song.singer, versionText)
        val name = com.ld.ktv.source.LyricFallback.cleanBaseTitle(song.name)
            .ifBlank { SongMatch.normalizedSearchTitle(song.name) }
        val secondary = listOf(tp.first(), singer, name).filter { it.isNotBlank() }.joinToString(" ")
        return listOf(primary, secondary).distinct()
    }

    internal fun buildSearchKeywordForTest(song: Song): String = buildSearchKeyword(song)

    /** 同一 bvid/cid 重新解析播放地址：链接过期/403 时只重取流一次，不重新搜索。 */
    fun refreshClip(old: MvClip, cacheDir: File?): MvClip? = withMvLock(1_500L) {
        val refreshed = resolveForPair(old.bvid, old.cid, cacheDir)
        if (refreshed != null) {
            clearCachedManifestOnly()
            cachedMvValue = refreshed
            cachedMvAt = System.currentTimeMillis()
            val mergedKey = old.cacheKey.ifBlank { cachedMvKey.orEmpty() }
            cachedMvKey = mergedKey.takeIf { it.isNotBlank() }
            lastFailureType = null
        } else {
            DiagLog.w(MV_FAULT_RESOLVE_FAILED, "refreshClip 重取流失败 bvid=${old.bvid} cid=${old.cid}")
        }
        refreshed
    }

    /** 播放器报错时的 H.264 MP4 应急流（单轨渐进式，原解析可用最高档，不做 ABR）。 */
    fun progressiveFallback(old: MvClip, cacheDir: File?): MvClip? = withMvLock(1_500L) {
        val c = resolveProgressive(old.bvid, old.cid)
        if (c != null) {
            clearCachedManifestOnly()
            if (cacheDir != null) cleanupOrphanManifests(cacheDir)
            cachedMvKey = old.cacheKey.ifBlank { cachedMvKey }
            cachedMvValue = c.copy(cacheKey = cachedMvKey.orEmpty())
            cachedMvAt = System.currentTimeMillis()
        }
        c
    }

    fun clearMvCache() {
        resolveLock.lock()
        try {
            clearCachedManifestOnly()
            cachedMvKey = null
            cachedMvValue = null
            cachedMvAt = 0L
        } finally {
            resolveLock.unlock()
        }
    }

    fun clearMemoryCache() {
        upCardLru.evictAll()
    }

    private fun clearCachedManifestOnly() {
        val old = cachedMvValue
        cachedMvValue = null
        old?.manifestUri?.let { uri ->
            if (uri.startsWith("file://")) runCatching { File(uri.removePrefix("file://")).delete() }
        }
    }

    /** 播放失败/切歌时删除非当前使用的临时 MPD 分片索引。 */
    fun cleanupOrphanManifests(cacheDir: File, keep: File? = null) {
        runCatching {
            cacheDir.listFiles()?.filter {
                it.name.startsWith("mv_fixed_") && it.extension == "mpd" && it != keep
            }?.forEach { it.delete() }
            File(cacheDir, "mv_dash.mpd").takeIf { it.exists() }?.delete()
        }
    }

    private fun resolveForPair(bvid: String, cid: String?, cacheDir: File?): MvClip? {
        if (cid.isNullOrBlank()) return null
        val apiBody = playUrlBody(bvid, cid, dash = true) ?: return null
        val root = runCatching { JsonParser.parseString(apiBody).asJsonObject }.getOrNull() ?: return null
        val code = root.get("code")?.asInt ?: 0
        if (code != 0) {
            val msg = (root.get("message")?.asString ?: root.get("msg")?.asString).orEmpty()
            if (isCopyrightOrRegionVip(code, msg)) {
                lastCandidateRestricted = true
                DiagLog.w("MV_RESTRICTED", "code=$code msg=$msg bvid=$bvid")
            }
            return null
        }
        val data = root.getAsJsonObject("data") ?: return null
        val mediaHeaders = biliMediaHeaders(bvid)

        // 1) HLS 简单分片优先（若上游下发 m3u8）
        val hls = findHlsUrl(data)
        if (!hls.isNullOrBlank() && isUrlFresh(hls)) {
            return MvClip(
                url = hls, headers = mediaHeaders, streamKind = StreamKind.HLS,
                quality = data.get("quality")?.asInt ?: 0,
                expiresAtSec = extractDeadline(hls) ?: 0L, bvid = bvid, cid = cid
            )
        }

        // 2) H.264 分片流：严格 codecid=7 + avc1，跳 HEVC/AV1；单 Representation MPD 禁 ABR
        val dash = data.getAsJsonObject("dash")
        if (dash != null) {
            val avc = avcTracksSorted(dash.getAsJsonArray("video"))
            val chosen = chooseAvcTrack(avc) { w, h -> CodecSupport.canHardwareDecodeSize(w, h) }
            if (chosen != null && cacheDir != null) {
                val candidates = urlsOf(chosen).filter { isUrlFresh(it) }
                    .sortedWith(compareByDescending<String> { isOfficialCdn(it) })
                    .take(4)
                val goodUrl = candidates.firstOrNull { probeMedia(it, mediaHeaders) }
                if (goodUrl != null) {
                    val mpd = buildSingleRepresentationMpd(dash, chosen, goodUrl)
                    val file = writeManifest(cacheDir, mpd)
                    if (mpd != null && file != null) {
                        return MvClip(
                            url = goodUrl,
                            headers = mediaHeaders,
                            manifestUri = "file://${file.absolutePath}",
                            streamKind = StreamKind.DASH_H264,
                            width = chosen.get("width")?.asInt ?: 0,
                            height = chosen.get("height")?.asInt ?: 0,
                            quality = chosen.get("id")?.asInt ?: 0,
                            codecId = 7,
                            expiresAtSec = extractDeadline(goodUrl) ?: 0L,
                            bvid = bvid,
                            cid = cid
                        )
                    }
                    runCatching { file?.delete() }
                }
            }
        }

        // 3) 单文件渐进 H.264 MP4 应急（无 ABR，取解析原始可用档）
        return resolveProgressive(bvid, cid)
    }

    private fun resolveProgressive(bvid: String, cid: String): MvClip? {
        val body = playUrlBody(bvid, cid, dash = false) ?: return null
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        if (root.get("code")?.asInt != 0) return null
        val data = root.getAsJsonObject("data") ?: return null
        val codecId = data.get("video_codecid")?.asInt ?: 7
        if (codecId == 12 || codecId == 13) return null
        val durls = data.getAsJsonArray("durl") ?: return null
        if (durls.size() == 0) return null
        // 多分段只取首段会截断歌曲，因此多段不选渐进 MP4，交由下一候选 DASH
        if (durls.size() > 1) return null
        val first = durls.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val headers = biliMediaHeaders(bvid)
        val urls = (listOfNotNull(first.get("url")?.asString) +
            (first.getAsJsonArray("backup_url") ?: first.getAsJsonArray("backupUrl"))?.mapNotNull { it.asString }.orEmpty())
            .filter { isUrlFresh(it) && it.startsWith("http") }
            .distinct()
            .sortedWith(compareByDescending<String> { isOfficialCdn(it) })
            .take(4)
        val good = urls.firstOrNull { probeMedia(it, headers) } ?: return null
        return MvClip(
            url = good, headers = headers, streamKind = StreamKind.PROGRESSIVE_H264,
            quality = data.get("quality")?.asInt ?: 0,
            codecId = 7,
            expiresAtSec = extractDeadline(good) ?: 0L,
            bvid = bvid, cid = cid
        )
    }

    private fun probeMedia(url: String, headers: Map<String, String>): Boolean =
        probeLoaderForTest?.invoke(url, headers) ?: Http.probeMedia(url, headers, 2_200)

    private fun playUrlBody(bvid: String, cid: String, dash: Boolean): String? {
        val params = if (dash) {
            "?bvid=$bvid&cid=$cid&qn=80&fnval=16&fnver=0&platform=pc&high_quality=1&try_look=1&fourk=0"
        } else {
            "?bvid=$bvid&cid=$cid&qn=80&fnval=1&fnver=0&platform=html5&high_quality=1&try_look=1"
        }
        val url = "https://api.bilibili.com/x/player/playurl$params"
        playUrlLoaderForTest?.let { loader ->
            repeat(2) { attempt ->
                try { return loader(bvid, cid, dash) } catch (t: Throwable) {
                    if (Thread.currentThread().isInterrupted || !isTimeoutError(t) || attempt == 1) {
                        if (isTimeoutError(t)) lastCandidateNetworkTimeout = true
                        return null
                    }
                }
            }
            return null
        }
        val headers = biliApiHeaders(bvid)
        repeat(2) { attempt ->
            try {
                return if (playUrlHttpGetForTest != null) playUrlHttpGetForTest!!.invoke(url)
                else Http.getDirect(url, headers, 2_500, 3_500, 2 * 1024 * 1024, callTimeoutMs = 5_200)
            } catch (t: Throwable) {
                if (Thread.currentThread().isInterrupted || !isTimeoutError(t) || attempt == 1) {
                    if (isTimeoutError(t)) lastCandidateNetworkTimeout = true
                    return null
                }
                DiagLog.w("MV_PLAYURL_TIMEOUT_RETRY", "第1次超时，重试最后1次 bvid=$bvid dash=$dash")
            }
        }
        return null
    }

    private fun isTimeoutError(t: Throwable): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur is java.net.SocketTimeoutException) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    internal fun isCopyrightOrRegionVipForTest(code: Int, msg: String): Boolean = isCopyrightOrRegionVip(code, msg)

    private fun isCopyrightOrRegionVip(code: Int, msg: String): Boolean {
        if (code in setOf(-10403, -87007, 87007, 62002, 62004, 62005, -403)) return true
        val m = msg.lowercase()
        return listOf("版权", "地区", "会员", "大会员", "付费", "不可播放", "区域限制", "copyright", "vip").any { m.contains(it) }
    }

    private fun findHlsUrl(data: JsonObject): String? {
        val durls = data.getAsJsonArray("durl")
        durls?.forEach { e ->
            val u = e.takeIf { it.isJsonObject }?.asJsonObject?.get("url")?.asString.orEmpty()
            if (u.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) return u
        }
        for (k in arrayOf("hlsUrl", "hls_url", "hls")) {
            val v = data.get(k)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
            if (v.startsWith("http") && v.contains("m3u8", ignoreCase = true)) return v
        }
        return null
    }

    private fun avcTracksSorted(arr: JsonArray?): List<JsonObject> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { e -> e.takeIf { it.isJsonObject }?.asJsonObject }
            .filter { v ->
                val codecId = v.get("codecid")?.asInt ?: 7
                val codecs = v.get("codecs")?.asString.orEmpty().lowercase()
                codecId == 7 && codecs.startsWith("avc") &&
                    !codecs.contains("hev") && !codecs.contains("hvc") && !codecs.contains("av01")
            }
            .sortedWith(compareByDescending<JsonObject> { it.get("width")?.asInt ?: 0 }
                .thenByDescending { it.get("height")?.asInt ?: 0 }
                .thenByDescending { it.get("id")?.asInt ?: 0 }
                .thenByDescending { it.get("bandwidth")?.asLong ?: 0L })
    }

    /** 纯逻辑可测：只挑硬解支持的最高分辨率；驱动未给能力信息时保留解析原最高档。 */
    internal fun chooseAvcTrack(tracks: List<JsonObject>, hwSupports: (Int, Int) -> Boolean): JsonObject? {
        if (tracks.isEmpty()) return null
        val supported = tracks.filter { v -> hwSupports(v.get("width")?.asInt ?: 0, v.get("height")?.asInt ?: 0) }
        return (if (supported.isNotEmpty()) supported else tracks).maxWithOrNull(
            compareBy<JsonObject> { it.get("width")?.asInt ?: 0 }
                .thenBy { it.get("height")?.asInt ?: 0 }
                .thenBy { it.get("bandwidth")?.asLong ?: 0L }
        )
    }

    /** 兼容旧单测入口：返回固定单轨 MPD（最高 H.264，HEVC/AV1 永不进入）。 */
    internal fun buildDashMpd(playUrlBody: String): String? = runCatching {
        val root = JsonParser.parseString(playUrlBody).asJsonObject
        if (root.get("code")?.asInt != 0) return@runCatching null
        val dash = root.getAsJsonObject("data")?.getAsJsonObject("dash") ?: return@runCatching null
        val chosen = avcTracksSorted(dash.getAsJsonArray("video")).firstOrNull() ?: return@runCatching null
        buildSingleRepresentationMpd(dash, chosen, urlsOf(chosen).firstOrNull())
    }.getOrNull()

    private fun buildSingleRepresentationMpd(dash: JsonObject, v: JsonObject, overrideUrl: String?): String? = runCatching {
        val duration = dash.get("duration")?.asLong ?: return@runCatching null
        val codecs = v.get("codecs")?.asString ?: return@runCatching null
        if (!codecs.lowercase().startsWith("avc")) return@runCatching null
        val base = overrideUrl ?: urlsOf(v).firstOrNull() ?: return@runCatching null
        val seg = v.getAsJsonObject("SegmentBase") ?: v.getAsJsonObject("segment_base") ?: return@runCatching null
        val init = seg.get("Initialization")?.asString ?: seg.get("initialization")?.asString ?: return@runCatching null
        val index = seg.get("indexRange")?.asString ?: seg.get("index_range")?.asString
            ?: seg.get("Index_Range")?.asString ?: return@runCatching null
        val bw = v.get("bandwidth")?.asLong ?: 1_000_000L
        val w = v.get("width")?.asInt ?: 0
        val h = v.get("height")?.asInt ?: 0
        val id = v.get("id")?.asInt ?: 64

        buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" profiles=\"urn:mpeg:dash:profile:isoff-main:2011\" ")
            append("type=\"static\" mediaPresentationDuration=\"PT").append(duration)
            append("S\" minBufferTime=\"PT1.5S\">\n")
            append("  <Period>\n")
            append("    <AdaptationSet mimeType=\"video/mp4\" contentType=\"video\" segmentAlignment=\"true\" maxWidth=\"").append(w).append("\">\n")
            // 只有 1 个 Representation：ExoPlayer 无其它清晰度可切，杜绝 ABR 自动降分辨率
            append("      <Representation id=\"fixed_h264_").append(id).append("\" bandwidth=\"").append(bw)
                .append("\" width=\"").append(w).append("\" height=\"").append(h)
                .append("\" codecs=\"").append(xmlEscape(codecs)).append("\" mimeType=\"video/mp4\">\n")
            append("        <BaseURL>").append(xmlEscape(base)).append("</BaseURL>\n")
            append("        <SegmentBase indexRange=\"").append(xmlEscape(index)).append("\">\n")
            append("          <Initialization range=\"").append(xmlEscape(init)).append("\"/>\n")
            append("        </SegmentBase>\n")
            append("      </Representation>\n")
            append("    </AdaptationSet>\n")
            append("  </Period>\n")
            append("</MPD>\n")
        }
    }.getOrNull()

    private fun writeManifest(cacheDir: File, mpd: String?): File? {
        if (mpd == null) return null
        cacheDir.mkdirs()
        cleanupOrphanManifests(cacheDir)
        val file = File(cacheDir, "mv_fixed_${System.currentTimeMillis()}_${fixedSeq.getAndIncrement()}.mpd")
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(mpd, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            tmp.delete()
            return null
        }
        return file
    }

    private fun urlsOf(v: JsonObject): List<String> {
        val main = v.get("baseUrl")?.asString ?: v.get("base_url")?.asString
        val backups = (v.getAsJsonArray("backupUrl") ?: v.getAsJsonArray("backup_url"))
            ?.mapNotNull { runCatching { it.asString }.getOrNull() }.orEmpty()
        return (listOfNotNull(main) + backups).filter { it.startsWith("http") }.distinct()
    }

    fun isUrlFresh(url: String, nowSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        if (url.isBlank()) return false
        val deadline = extractDeadline(url) ?: return true
        return deadline > nowSec + 45L
    }

    private fun extractDeadline(url: String): Long? {
        val m = Regex("[?&]deadline=([0-9a-fA-F]+)").find(url) ?: return null
        val raw = m.groupValues[1]
        return raw.toLongOrNull() ?: runCatching { raw.toLong(16) }.getOrNull()
    }

    private fun extractFirstUrl(manifestUri: String?): String {
        // 本地 MPD 文件存活不直接代表 CDN deadline 有效；由 expiresAtSec 兜底判定
        return if (manifestUri != null) "manifest-local" else ""
    }

    private fun isOfficialCdn(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host.orEmpty().lowercase() }.getOrDefault("")
        return host.endsWith(".bilivideo.com") || host == "bilivideo.com" || host.endsWith(".bilivideo.cn")
    }

    private fun fetchUpCardInfo(mid: String): String? = runCatching {
        val body = Http.getDirect("https://api.bilibili.com/x/web-interface/card?mid=$mid", biliApiHeaders(null), 2_000, 2_500, 256 * 1024, callTimeoutMs = 4_000)
        val root = JsonParser.parseString(body).asJsonObject
        if (root.get("code")?.asInt != 0) return@runCatching null
        val card = root.getAsJsonObject("data")?.getAsJsonObject("card") ?: return@runCatching null
        val name = card.get("name")?.asString.orEmpty()
        val sign = card.get("sign")?.asString.orEmpty()
        "$name $sign".trim().takeIf { it.isNotBlank() }
    }.getOrNull()

    private data class SearchOutcome(val items: JsonArray?, val networkTimeoutAfterRetry: Boolean)

    private fun biliSearch(encodedKw: String): SearchOutcome {
        val url = "https://api.bilibili.com/x/web-interface/search/all/v2?keyword=$encodedKw&page=1"
        val headers = biliApiHeaders(null)
        var body: String? = null
        var timeoutAfterRetry = false
        for (attempt in 0 until 2) {
            if (Thread.currentThread().isInterrupted) break
            try {
                body = if (searchHttpGetForTest != null) searchHttpGetForTest!!.invoke(url)
                else Http.getDirect(url, headers, 2_500, 3_500, callTimeoutMs = 5_200)
                timeoutAfterRetry = false
                break
            } catch (t: Throwable) {
                val timeout = isTimeoutError(t)
                if (Thread.currentThread().isInterrupted) break
                if (!timeout && attempt == 1) break
                if (timeout && attempt == 1) {
                    timeoutAfterRetry = true
                    break
                }
                DiagLog.w("MV_SEARCH_RETRY", "B站搜索请求异常第1次失败，重试最后1次 ex=${t.javaClass.simpleName}")
            }
        }
        if (body == null) return SearchOutcome(null, timeoutAfterRetry)
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return SearchOutcome(null, false)
        if (root.get("code")?.asInt != 0) return SearchOutcome(null, false)
        val sections = root.getAsJsonObject("data")?.getAsJsonArray("result")
            ?: return SearchOutcome(JsonArray(), false)
        sections.forEach { sec ->
            val o = sec.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
            if (o.get("result_type")?.asString == "video") {
                val arr = o.getAsJsonArray("data") ?: o.getAsJsonArray("result")
                if (arr != null) return SearchOutcome(arr, false)
            }
        }
        return SearchOutcome(JsonArray(), false)
    }

    fun bilibiliCid(bvid: String): String? = runCatching {
        val body = Http.getDirect("https://api.bilibili.com/x/web-interface/view?bvid=$bvid", biliApiHeaders(bvid), 2_500, 3_500, 2 * 1024 * 1024, callTimeoutMs = 5_200)
        val root = JsonParser.parseString(body).asJsonObject
        if (root.get("code")?.asInt != 0) return@runCatching null
        root.getAsJsonObject("data")?.get("cid")?.asString
    }.getOrNull()

    fun bilibiliPlayUrl(bvid: String, cid: String): String? = resolveProgressive(bvid, cid)?.url

    fun biliMediaHeadersForTest(bvid: String): Map<String, String> = biliMediaHeaders(bvid)

    private fun biliApiHeaders(bvid: String?): Map<String, String> = mapOf(
        "User-Agent" to Http.UA,
        "Referer" to if (bvid.isNullOrBlank()) "https://www.bilibili.com/" else "https://www.bilibili.com/video/$bvid",
        "Cookie" to mergedCookie()
    )

    private fun biliMediaHeaders(bvid: String): Map<String, String> = mapOf(
        "User-Agent" to BILI_MEDIA_UA,
        "Referer" to "https://www.bilibili.com/video/$bvid",
        "Cookie" to mergedCookie()
    )

    private fun mergedCookie(): String {
        val extra = runCatching { CookieVault.load("bilibili") }.getOrNull()
        return if (extra.isNullOrBlank()) BILI_COOKIE else "$BILI_COOKIE; $extra"
    }

    // ---------------------------------------------------------------- 打分与校验（纯函数）

    internal fun biliEligible(o: JsonObject, song: Song): Boolean {
        val score = biliScore(o, song)
        if (score < PASS_MV || score <= -999) return false
        if (song.singer.isNotBlank() && !hasSingerEvidence(o, song, null)) return false
        return programAndDurationOk(o, song)
    }

    /** 节目与片长硬门槛：指定节目的视频元数据必须命中该节目；Live/节目 MV 时长不得是 90~91 秒预告短剪。 */
    private fun programAndDurationOk(o: JsonObject, song: Song): Boolean {
        val versionText = "${song.name} ${song.album}"
        val tp = com.ld.ktv.source.VersionMatch.programTags(versionText)
        val title = stripBiliHtml(o.get("title")?.asString ?: "")
        val tag = stripBiliHtml(o.get("tag")?.asString ?: "")
        val desc = stripBiliHtml(o.get("description")?.asString ?: "")
        val body = "$title $tag $desc"
        if (tp.isNotEmpty()) {
            val cp = com.ld.ktv.source.VersionMatch.programTags(body)
            if (cp.none { it in tp }) return false
        }
        val durMs = parseBiliDuration(o.get("duration")?.asString ?: "")
        if (durMs in 1L until 60_000L) return false
        if (song.durationMs > 0L && durMs > 0L) {
            val diff = kotlin.math.abs(durMs - song.durationMs)
            val targetLiveOrProg = com.ld.ktv.source.VersionMatch.isLive(versionText) || tp.isNotEmpty()
            if (targetLiveOrProg) {
                if (durMs < song.durationMs * 0.65 || diff > maxOf(28_000L, (song.durationMs * 0.15).toLong())) return false
            } else if (diff > 90_000L) return false
        }
        return true
    }

    internal fun biliScore(o: JsonObject, song: Song, upInfoText: String? = null): Int {
        val title = stripBiliHtml(o.get("title")?.asString ?: "").lowercase()
        val author = stripBiliHtml(o.get("author")?.asString ?: "").lowercase()
        val tag = stripBiliHtml(o.get("tag")?.asString ?: "").lowercase()
        val desc = stripBiliHtml(o.get("description")?.asString ?: "").lowercase()
        val upInfo = (upInfoText ?: o.get("up_info")?.asString.orEmpty()).lowercase()
        val body = "$title $author $tag $desc $upInfo"
        val targetName = com.ld.ktv.source.LyricFallback.cleanBaseTitle(song.name).ifBlank { SongMatch.normalizedSearchTitle(song.name) }

        // 卖伴奏广告 UP 主（含 UID 硬封名单）的投稿不得作为 MV 背景视频，防止其伴奏引流视频混入 MV 链路
        val mvMid = o.get("mid")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let { runCatching { it.asString }.getOrDefault("") }.orEmpty()
        if (com.ld.ktv.source.AccompanimentAdFilter.isBannedBiliUp(mvMid, author) ||
            com.ld.ktv.source.AccompanimentAdFilter.isAdBiliCandidate(title, author, desc, tag, mvMid)
        ) return -999

        // 基准只用点歌目标；歌名完全不在标题/简介则不属于这首歌（不拿视频标题反向覆盖基准）
        if (!SongMatch.sameName(title, song.name) &&
            !(targetName.length >= 2 && title.contains(targetName, ignoreCase = true))
        ) return -999
        // 先剔除目标歌名本身，避免歌名含“解析/测评/伴奏”等字样的歌曲把自己的官摄误判为锐评/非MV
        val tagText = body.replace(targetName, "")
        if (CONTENT_BLACKLIST.any { tagText.contains(it) }) return -999

        val singerHit = hasSingerEvidence(o, song, upInfoText)
        val review = REVIEW_WORDS.any { tagText.contains(it) }
        val singerSelfOrStudio = SongMatch.artistMatches(author, song.singer) &&
            (author.length <= SongMatch.canonicalSinger(song.singer).length + 6)
        val stationOfficial = isOfficialAuthor(author)
        val officialScene = OFFICIAL_SCENE_WORDS.any { body.contains(it) }
        val programScene = PROGRAM_SCENE_WORDS.any { body.contains(it) }

        // 三档基础分拉开 60 分差距：歌手官号/官摄 > 节目现场 > 粉丝自制；普通台网官号发节目归节目现场档
        val tierBase = when {
            !review && (singerSelfOrStudio || officialScene) -> 180
            !review && (programScene || (stationOfficial && SCENE_WORDS.any { body.contains(it) })) -> 120
            else -> 60
        }

        var evidence = 20 // 歌名在标题已对上
        if (singerHit) evidence += 15
        if (SongMatch.sameName(desc, song.name)) evidence += 5
        var score = tierBase + evidence

        // 锐评、音高对比、测评解析：大幅降分排到最后，不做 -999 硬拒绝
        if (review) score -= 300
        if (title.replace(targetName, "").contains("cover") || title.replace(targetName, "").contains("翻唱")) score -= 120
        if (!singerHit && song.singer.isNotBlank()) score -= 20
        // 节目归属对齐：目标指定了节目时，命中该节目的候选大幅加分、其他节目/晚会候选大幅压分
        val versionText = "${song.name} ${song.album}"
        val tp = com.ld.ktv.source.VersionMatch.programTags(versionText)
        if (tp.isNotEmpty()) {
            val cp = com.ld.ktv.source.VersionMatch.programTags(body)
            score += if (cp.any { it in tp }) 160 else -280
        }
        if (title.replace(targetName, "").contains("直拍")) score -= 50
        return score
    }

    private fun hasSingerEvidence(o: JsonObject, song: Song, upInfoText: String?): Boolean {
        val target = song.singer
        if (target.isBlank()) return true
        val ctx = "${song.name} ${song.album}"
        val fields = listOf(
            stripBiliHtml(o.get("title")?.asString ?: ""),
            stripBiliHtml(o.get("description")?.asString ?: ""),
            stripBiliHtml(o.get("tag")?.asString ?: ""),
            stripBiliHtml(o.get("author")?.asString ?: ""),
            upInfoText ?: o.get("up_info")?.asString.orEmpty()
        )
        if (fields.any { SongMatch.textMentionsSinger(it, target, ctx) }) return true
        // 阈值不过高：短 UP 名相似度 >=0.65 即认（带明确节目时不靠模糊 UP 名相似度放行）
        if (com.ld.ktv.source.VersionMatch.programTags(ctx).isNotEmpty()) return false
        val shortFields = listOf(fields[3], fields[4])
        return shortFields.any { SongMatch.artistSimilarity(it, target) >= 0.65f }
    }

    private fun isOfficialAuthor(author: String): Boolean = AUTHOR_OFFICIAL_WORDS.any { author.contains(it) }

    private fun stripBiliHtml(text: String): String =
        text.replace(Regex("<[^>]+>"), "").trim()

    private val AUTHOR_OFFICIAL_WORDS = listOf(
        "官方", "卫视", "央视", "cctv", "咪咕音乐", "唱片", "音乐台", "工作室", "歌手本人", "qq音乐", "酷狗音乐"
    )

    private val OFFICIAL_SCENE_WORDS = listOf("官摄", "官方mv", "官方 mv", "官方现场", "官方舞台", "官方版")

    private val PROGRAM_SCENE_WORDS = listOf(
        "时光音乐会", "天赐的声音", "我是歌手", "歌手202", "中国好声音", "综艺", "卫视", "央视",
        "跨年", "晚会", "节目", "演唱会", "音乐会", "舞台", "现场", "live"
    )

    private val SCENE_WORDS = listOf(
        "mv", "官摄", "现场", "舞台", "演唱会", "节目", "live", "晚会"
    )

    private val REVIEW_WORDS = listOf(
        "锐评", "音高对比", "音高测量", "测音", "音高", "音准", "实时音准", "测评", "版本对比", "深度解析", "逐句解析",
        "解析", "发声可视化", "乐评", "点评", "reaction"
    )

    private val CONTENT_BLACKLIST = listOf(
        "伴奏", "纯音乐", "鼓谱", "乐谱", "制谱", "总谱", "翻奏", "独奏",
        "教学", "反应视频", "reaction", "歌单", "循环", "串烧", "排行", "榜单",
        "盘点", "排名", "动态歌词", "歌词排版", "卡拉ok", "ktv字幕", "逐字", "预告", "先导片", "片花", "竖屏"
    )

    fun parseBiliDuration(text: String): Long {
        val parts = text.trim().split(":")
        if (parts.isEmpty() || parts.size > 3) return 0L
        val nums = parts.map { it.trim().toLongOrNull() ?: return 0L }
        return when (nums.size) {
            3 -> (nums[0] * 3600 + nums[1] * 60 + nums[2]) * 1000L
            2 -> (nums[0] * 60 + nums[1]) * 1000L
            else -> 0L
        }
    }

    // ---------------------------------------------------------------- 网易云官方 MV（恢复三级链路的第三优先级）

    @Volatile internal var neteaseHttpGetForTest: ((url: String, headers: Map<String, String>) -> String)? = null

    private fun isRobolectricForMv(): Boolean = runCatching {
        Class.forName("org.robolectric.RobolectricTestRunner") != null
    }.getOrDefault(false)

    fun shouldLoadFromNetease(): Boolean = neteaseHttpGetForTest != null || !isRobolectricForMv()

    private fun neteaseHeaders(): Map<String, String> = mapOf(
        "Referer" to "https://music.163.com/",
        "Origin" to "https://music.163.com",
        "Cookie" to (CookieVault.load("netease")?.takeIf { it.isNotBlank() } ?: "appver=2.0.2")
    )

    private fun getNetease(url: String): String {
        neteaseHttpGetForTest?.let { return it.invoke(url, neteaseHeaders()) }
        if (isRobolectricForMv()) return "{}"
        return Http.getDirect(url, neteaseHeaders(), 1_200, 2_000)
    }

    fun neteaseMv(song: Song): MvClip? = findNeteaseClips(song).firstOrNull()

    /** 老电视内存有限，官方 MV 默认 480p 渐进式 MP4；直链转 https 防明文拦截。 */
    fun neteaseMvUrl(mvId: String, r: Int = 480): String? = runCatching {
        if (mvId.isBlank()) return@runCatching null
        val u = "https://music.163.com/api/song/enhance/play/mv/url?id=" +
            URLEncoder.encode(mvId, "UTF-8") + "&r=" + r
        val root = JsonParser.parseString(getNetease(u)).asJsonObject
        if (root.get("code")?.asInt != 200) return@runCatching null
        val url = root.getAsJsonObject("data")?.get("url")?.asString ?: return@runCatching null
        if (url.isBlank()) null else url.replace("http://", "https://")
    }.getOrNull()

    /**
     * 网易云官方 MV 检索与严筛：按「歌手 基础歌名」与「基础歌名 歌手」两个关键词拉取 type=1004 MV 列表，
     * 必须核心歌名一致、原唱歌手一致（拒绝凤凰传奇版冒充张杰版、Cover 版、后援会饭制）、片长非短剪且与版本/节目匹配。
     */
    fun findNeteaseClips(song: Song, budgetMs: Long = 4_500L): List<MvClip> {
        if (!shouldLoadFromNetease()) return emptyList()
        val start = System.currentTimeMillis()
        val deadline = start + budgetMs
        val ctx = "${song.name} ${song.album}"
        val baseName = com.ld.ktv.source.LyricFallback.cleanBaseTitle(song.name)
            .ifBlank { SongMatch.normalizedSearchTitle(song.name) }
        val singerTerm = SongMatch.searchSingerTerm(song.singer, ctx)
            .ifBlank { SongMatch.resolveEffectiveSinger(song.singer, ctx) }
        val keywords = listOf(
            if (singerTerm.isNotBlank()) "$singerTerm $baseName" else baseName,
            if (singerTerm.isNotBlank()) "$baseName $singerTerm" else baseName
        ).distinct()
        val candidates = LinkedHashMap<String, JsonObject>()
        for ((idx, kw) in keywords.withIndex()) {
            if (idx > 0 && System.currentTimeMillis() > deadline - 600L) break
            val u = "https://music.163.com/api/search/get?s=" + URLEncoder.encode(kw, "UTF-8") +
                "&type=1004&limit=12&offset=0"
            val body = runCatching { getNetease(u) }.getOrNull() ?: continue
            val mvs = runCatching {
                JsonParser.parseString(body).asJsonObject
                    .getAsJsonObject("result")?.getAsJsonArray("mvs")
            }.getOrNull() ?: continue
            for (e in mvs) {
                if (!e.isJsonObject) continue
                val o = e.asJsonObject
                val idEl = o.get("id") ?: continue
                candidates.putIfAbsent(idEl.asString, o)
            }
        }
        val scored = candidates.values.mapNotNull { o ->
            neteaseMvCandidateScore(o, song)?.let { it to o }
        }.sortedByDescending { it.first }
        DiagLog.i("NETEASE_MV_CANDS", "raw=${candidates.size} valid=${scored.size} title=$baseName")
        val out = ArrayList<MvClip>(1)
        for ((_, o) in scored.take(3)) {
            if (System.currentTimeMillis() > deadline - 200L && out.isNotEmpty()) break
            val id = o.get("id").asString
            val url = neteaseMvUrl(id, 480) ?: continue
            out.add(
                MvClip(
                    url = url,
                    headers = mapOf("Referer" to "https://music.163.com/", "User-Agent" to Http.UA),
                    streamKind = StreamKind.PROGRESSIVE_H264,
                    width = 854,
                    height = 480,
                    sourceTag = "netease"
                )
            )
            break // 首个可播完整官方 MV 即可，避免多取链拖慢
        }
        return out
    }

    internal fun neteaseMvCandidateScore(mv: JsonObject, song: Song): Int? {
        val ctx = "${song.name} ${song.album}"
        val name = mv.get("name")?.asString.orEmpty()
        val artist = mv.get("artistName")?.asString.orEmpty()
        val desc = mv.get("briefDesc")?.asString.orEmpty() + " " + mv.get("desc")?.asString.orEmpty()
        val body = "$name $artist $desc"
        if (artist.contains("后援会") || artist.contains("粉丝团")) return null
        val singerEff = SongMatch.resolveEffectiveSinger(song.singer, ctx)
        val baseName = com.ld.ktv.source.LyricFallback.cleanBaseTitle(song.name)
            .ifBlank { SongMatch.normalizedSearchTitle(song.name) }
        val nameLower = name.lowercase()
        if (nameLower.contains("cover") || name.contains("翻唱") || name.contains("翻自") || name.contains("原唱")) return null
        val coreNameOk = SongMatch.sameName(name, song.name) ||
            com.ld.ktv.source.AccompanimentTitle.coreTitleMatches(name, baseName, singerEff)
        if (!coreNameOk) return null
        val artistArr = mv.getAsJsonArray("artists")?.mapNotNull {
            it.takeIf { e -> e.isJsonObject }?.asJsonObject?.get("name")?.asString
        } ?: emptyList()
        val singerOk = if (singerEff.isBlank()) true else {
            (listOf(artist) + artistArr).any { a ->
                a.isNotBlank() && !a.contains("后援会") &&
                    (SongMatch.sameSinger(a, singerEff) || SongMatch.textMentionsSinger(a, singerEff, ctx))
            }
        }
        if (!singerOk) return null
        val badWords = listOf("伴奏", "纯音乐", "动态歌词", "歌词版", "歌词排版", "预告", "花絮", "片段", "试听", "混剪", "饭拍")
        if (badWords.any { name.contains(it) }) return null
        val durMs = if (mv.get("duration") != null && !mv.get("duration").isJsonNull) mv.get("duration").asLong else 0L
        if (durMs in 1L until 60_000L) return null
        val tp = com.ld.ktv.source.VersionMatch.programTags(ctx)
        if (tp.isNotEmpty()) {
            val cp = com.ld.ktv.source.VersionMatch.programTags(body)
            if (cp.none { it in tp }) return null
        }
        val diff = if (song.durationMs > 0L && durMs > 0L) kotlin.math.abs(durMs - song.durationMs) else 0L
        if (song.durationMs > 0L && durMs > 0L) {
            if (tp.isNotEmpty() || com.ld.ktv.source.VersionMatch.isLive(ctx)) {
                if (durMs < song.durationMs * 0.65 || diff > maxOf(28_000L, (song.durationMs * 0.15).toLong())) return null
            } else if (diff > 60_000L) return null
        }
        val durSc = if (diff <= 3_000L) 40 else if (diff <= 10_000L) 20 else 0
        val progSc = if (tp.isNotEmpty()) 60 else 0
        return 100 + durSc + progSc
    }

    fun isMvMatch(mv: JsonObject, song: Song): Boolean {
        val artist = mv.get("artistName")?.asString ?: ""
        val name = mv.get("name")?.asString ?: ""
        return SongMatch.sameName(name, song.name) &&
            (SongMatch.sameSinger(artist, song.singer) || SongMatch.sameSinger(name, song.singer))
    }

    fun builtinStyleOf(song: Song): String =
        if (isGuofeng(song.name) || isGuofeng(song.singer)) "bg_guofeng" else "bg_pop"

    private fun isGuofeng(text: String): Boolean = GUIFENG_KEYWORDS.any { text.contains(it) }

    private val GUIFENG_KEYWORDS = listOf(
        "国风", "古风", "中国风", "江湖", "山河", "水墨", "长安", "侠", "仙",
        "桃花", "红尘", "天涯", "明月", "故乡", "江南", "青衣", "戏"
    )

    private fun xmlEscape(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}

private fun com.google.gson.JsonElement.asLongOrNullSafe(): Long? = runCatching { asLong }.getOrNull()
