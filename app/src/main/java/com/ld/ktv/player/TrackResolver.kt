package com.ld.ktv.player

import android.content.Context
import com.ld.ktv.cache.CacheManager
import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.source.MusicSource
import com.ld.ktv.source.KugouSource
import com.ld.ktv.source.SourceManager
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.util.DiagLog
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 音轨解析（2.2.0 定稿：酷狗主源，其他平台全部靠后）：
 *  - 伴奏优先从酷狗获取（酷狗内不做复杂伴奏筛选规则，伴奏 LRC 按同 hash 配套拉取）；
 *  - 酷狗无可用伴奏时，B站 > 网易云 > 5sing 优先级并行竞速：高优先级先出立即用，确认无伴奏后低优先级零等待补位；仍无伴奏才回落原曲；
 *  - 伴奏本地缓存按来源分键（酷狗/网易云/B站/5sing 互不串用），旧缓存不会串源；
 *  - 联网音频直接流式起播；手动缓存与仅 WiFi 下载设置保持有效。
 */
object TrackResolver {

    internal const val ACCOMP_CACHE_NS = "v2220"

    data class Outcome(
        val track: Track,
        val accompaniment: Boolean,
        val note: String
    )

    fun resolve(context: Context, song: Song, wantAccompaniment: Boolean, avoidUrl: String? = null): Outcome? =
        resolveExcluding(context, song, wantAccompaniment, avoidUrl, emptySet())

    /**
     * 支持按「音源唯一 ID + 本地文件」排除的伴奏解析：用于用户标记当前伴奏是广告后换下一条，
     * 或持久黑名单自动剔除历史广告伴奏。黑名单持久生效，不会换签名 URL 后又拿回同一条广告。
     */
    fun resolveExcluding(
        context: Context,
        song: Song,
        wantAccompaniment: Boolean,
        avoidUrl: String? = null,
        extraExcludeKeys: Set<String> = emptySet(),
        skipCachedAccomp: Boolean = false
    ): Outcome? = resolveExcludingInternal(context, song, wantAccompaniment, avoidUrl, extraExcludeKeys, skipCachedAccomp)

    /**
     * 2.2.19 起取消「长按/换伴奏永久拉黑 + 声纹连坐」规则：解析只看本次换一条的临时会话排除键，
     * 首次启动新版时清掉旧版本遗留的持久黑名单与声纹库，让曾被误拉黑的正常伴奏重新回到候选池。
     */
    internal fun clearLegacyBlocklistOnce(context: Context) {
        val appCtx = context.applicationContext ?: context
        val sp = appCtx.getSharedPreferences("ldktv_cleanup_prefs", Context.MODE_PRIVATE)
        if (sp.getBoolean("cleared_v2219_legacy_blacklist", false)) return
        runCatching { AccompanimentBlocklist.clearAll(appCtx) }
        runCatching { AccompanimentFingerprintStore.clearAll(appCtx) }
        sp.edit().putBoolean("cleared_v2219_legacy_blacklist", true).apply()
    }

    private fun resolveExcludingInternal(
        context: Context,
        song: Song,
        wantAccompaniment: Boolean,
        avoidUrl: String?,
        extraExcludeKeys: Set<String>,
        skipCachedAccomp: Boolean
    ): Outcome? {
        clearLegacyBlocklistOnce(context)
        val source = SourceManager.get(song.sourceId)
        val canCache = CacheManager.cacheAllowed(context)
        val identity = com.ld.ktv.source.SongMatch.cacheIdentity(song)
        val allBlocked: Set<String> = extraExcludeKeys

        if (wantAccompaniment) {
            // 伴奏缓存必须按「歌曲版本」隔离：同一歌名不同 Live 期数/前导长度的伴奏不可混用
            val verCacheSuffix = com.ld.ktv.source.VersionMatch.versionCacheKey(song)
            val kgCacheTag = "kugou_${ACCOMP_CACHE_NS}_$verCacheSuffix"
            // 1. 酷狗优先：先查酷狗专属本地缓存，再在线拉酷狗伴奏（内部并行搜索/串行取链，外层硬预算 4.4s，超时立即切兜底源）
            val kg = sourceOrNull("kugou")
            if (kg != null) {
                if (avoidUrl.isNullOrBlank() && !skipCachedAccomp) {
                    readCachedAccomp(song, kgCacheTag, allBlocked)?.let { local ->
                        DiagLog.i("TRACK_RESOLVE", "酷狗伴奏命中专属缓存 identity=$identity")
                        return Outcome(local, true, "酷狗伴奏（已缓存）")
                    }
                }
                val kgExcludeHashes = AccompanimentBlocklist.bareIdsFor("kugou", allBlocked)
                val kgAccomp = callWithBudget(4_500L) {
                    if (kg is KugouSource) {
                        kg.accompanimentAvoiding(song, avoidUrl, skipCache = !avoidUrl.isNullOrBlank() || skipCachedAccomp || kgExcludeHashes.isNotEmpty(), kgExcludeHashes)
                    } else kg.accompaniment(song)
                }
                if (Thread.currentThread().isInterrupted) return null
                if (kgAccomp != null && !AccompanimentBlocklist.isBlocked(kgAccomp, allBlocked)) {
                    val tagged = if (kgAccomp.sourceId.isBlank()) kgAccomp.copy(sourceId = "kugou") else kgAccomp
                    val label = if (avoidUrl.isNullOrBlank() && extraExcludeKeys.isEmpty()) "酷狗伴奏" else "酷狗伴奏（已换一条）"
                    val out = playableOf(context, song, tagged, TrackKind.PLATFORM_ACCOMP, label, canCache && avoidUrl.isNullOrBlank() && !skipCachedAccomp, true, kgCacheTag, allBlocked)
                    if (out != null && out.track.kind == TrackKind.PLATFORM_ACCOMP &&
                        !AccompanimentBlocklist.isBlocked(out.track, allBlocked)
                    ) {
                        protectTrackFile(song, out.track)
                        DiagLog.i("TRACK_RESOLVE", "使用酷狗伴奏 identity=$identity")
                        return out
                    }
                }
            }

            if (Thread.currentThread().isInterrupted) return null
            // 2. 其他平台伴奏靠后兜底：B站优先、其次网易云、最后 5sing（三路并行启动，高优先级未落定前低优先级不抢跑）
            val race = raceFallbackAccompaniment(song, avoidUrl, 7_500L, allBlocked)
            if (Thread.currentThread().isInterrupted) return null
            if (race != null) {
                val (fallbackId, acc) = race
                val tagged = if (acc.sourceId.isBlank()) acc.copy(sourceId = fallbackId) else acc
                val label = when (fallbackId) {
                    "bilibili" -> "B站兜底伴奏"
                    "netease" -> "网易云兜底伴奏"
                    else -> "5sing兜底伴奏"
                }
                val out = playableOf(context, song, tagged, TrackKind.PLATFORM_ACCOMP, label, canCache && avoidUrl.isNullOrBlank() && !skipCachedAccomp, true, "${fallbackId}_${ACCOMP_CACHE_NS}_$verCacheSuffix", allBlocked)
                if (out != null && out.track.kind == TrackKind.PLATFORM_ACCOMP) {
                    protectTrackFile(song, out.track)
                    DiagLog.i("TRACK_RESOLVE", "酷狗未命中，采用$label identity=$identity")
                    return out
                }
            }

            // 3. 四家伴奏都拿不到：整体包在 2s 硬预算内回落原曲，保证找不到伴奏时快速出结果
            DiagLog.w("TRACK_ACCOMP_MISS", "酷狗/网易云/B站/5sing 均无可用伴奏，回落原曲 identity=$identity")
            val origFallback: Outcome? = callWithBudget(2_000L) {
                if (source.id != "kugou") {
                    val kgOrig = kg?.let { runCatching { it.original(song) }.getOrNull() }
                    if (kgOrig != null) {
                        val tagged = tagSource(kgOrig, "kugou")
                        val out = playableOf(context, song, tagged, TrackKind.ORIGINAL, "酷狗原曲（暂无伴奏）", canCache, false)
                        if (out != null) {
                            protectTrackFile(song, out.track)
                            return@callWithBudget out
                        }
                    }
                }
                val original = runCatching { source.original(song) }.getOrNull()
                if (original != null) {
                    val tagged = tagSource(original, source.id)
                    val out = playableOf(context, song, tagged, TrackKind.ORIGINAL, "原曲（暂无平台伴奏）", canCache, false)
                    if (out != null) {
                        protectTrackFile(song, out.track)
                    }
                    out
                } else null
            }
            if (origFallback != null) return origFallback
            return null
        }

        val cached = CacheManager.audioFile(song, TrackKind.ORIGINAL)
        if (cached.exists() && cached.length() > 0) {
            if (CacheManager.isValidAudio(cached)) {
                CacheManager.touch(cached)
                val t = Track(cached.absolutePath, TrackKind.ORIGINAL, localFile = cached, sourceId = song.sourceId)
                CacheManager.protectFile(cached)
                return Outcome(t, false, "原曲（已缓存）")
            }
            runCatching { cached.delete() }
        }
        // 原曲模式外层仍包 5s 硬预算；内部先给酷狗原曲 2.2s（带 URL 内存缓存，切原唱立即播酷狗原曲），未出再走当前源
        val originalPair = callWithBudget(5_000L) {
            if (Thread.currentThread().isInterrupted) null
            val kg = sourceOrNull("kugou")
            val kgOrig = kg?.let { k ->
                callWithBudget(2_200L) {
                    if (Thread.currentThread().isInterrupted) null
                    else if (k is com.ld.ktv.source.KugouSource) runCatching { k.originalForSwitch(song) }.getOrNull()
                    else runCatching { k.original(song) }.getOrNull()
                }
            }
            if (Thread.currentThread().isInterrupted) null
            else if (kgOrig != null) kgOrig to "kugou"
            else originalWithRetry(source, song)?.let { it to source.id }
        } ?: return null
        val original = originalPair.first
        val tagged = tagSource(original, originalPair.second)
        val label = if (originalPair.second == "kugou") "酷狗原曲" else "原曲"
        val out = playableOf(context, song, tagged, TrackKind.ORIGINAL, label, canCache, false, "", emptySet()) ?: return null
        protectTrackFile(song, out.track)
        return out
    }

    private fun readCachedAccomp(song: Song, sourceTag: String, blocked: Set<String>): Track? {
        val f = CacheManager.audioFile(song, TrackKind.PLATFORM_ACCOMP, sourceTag)
        if (!f.exists() || f.length() <= 0L) return null
        if ("file:${f.absolutePath}" in blocked) {
            DiagLog.w("TRACK_ACCOMP_CACHE_BLOCKED", "本地伴奏缓存已被标记广告/黑名单，删除并重新解析 file=${f.name}")
            runCatching { f.delete() }
            return null
        }
        if (!CacheManager.isValidAudio(f)) {
            runCatching { f.delete() }
            return null
        }
        CacheManager.touch(f)
        CacheManager.protectFile(f)
        val cleanSourceId = sourceTag.substringBefore("_v")
        return Track(f.absolutePath, TrackKind.PLATFORM_ACCOMP, localFile = f, sourceId = cleanSourceId,
            lyricHint = com.ld.ktv.data.Song(sourceId = cleanSourceId, id = f.nameWithoutExtension, name = song.name, singer = song.singer, album = song.album, durationMs = song.durationMs))
    }

    private fun cancelCallList(calls: MutableList<okhttp3.Call>) {
        val snapshot = synchronized(calls) { calls.toList() }
        snapshot.forEach { runCatching { it.cancel() } }
    }

    /**
     * 单个音源调用硬超时保护：到点返回 null，且主动 cancel 内部发起的全部 OkHttp Call——
     * 否则 Future.cancel(true) 打断不了阻塞中的 Socket read，孤儿线程会继续占住 metaPermits 与连接槽位，
     * 让下一首歌的伴奏请求越点越慢。外部线程被切歌取消时同样立即清理。
     */
    private fun <T> callWithBudget(budgetMs: Long, block: () -> T?): T? {
        if (Thread.currentThread().isInterrupted) return null
        val calls = ArrayList<okhttp3.Call>(8)
        val f: Future<T?> = fallbackPool.submit(Callable {
            Http.setCurrentCallList(calls)
            try {
                block()
            } finally {
                Http.setCurrentCallList(null)
                cancelCallList(calls)
                Thread.interrupted()
            }
        })
        return try {
            f.get(budgetMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            f.cancel(true)
            cancelCallList(calls)
            if (Thread.currentThread().isInterrupted) Thread.currentThread().interrupt()
            null
        }
    }

    /** 并行竞速兜底：先出非 null 音轨者直接胜出；全部源都快速返回空时立即结束，不等满超时。 */
    @Volatile internal var biliAccompLoaderForTest: ((song: com.ld.ktv.data.Song, avoidUrl: String?) -> Track?)? = null

    private data class RaceResult(val id: String, val track: Track?)

    /**
     * 并行竞速兜底：网易云/B站 任一先出有效伴奏立即胜出；5sing 若先出结果，最多让路 600ms 给网易云/B站，
     * 避免 5sing 的次优/钢琴版抢占 B 站与网易云正在返回的正规伴奏。全部源快速返回空时立即结束。
     */
    private fun raceFallbackAccompaniment(
        song: com.ld.ktv.data.Song,
        avoidUrl: String?,
        budgetMs: Long,
        blockedKeys: Set<String>
    ): Pair<String, Track>? {
        // 顺序即优先级：0=B站，1=网易云，2=5sing
        val suppliers = ArrayList<Pair<String, () -> Track?>>()
        DiagLog.i("TRACK_FALLBACK_RACE", "酷狗伴奏未命中/不可用，正式启动 B站 > 网易云 > 5sing 兜底竞速 avoid=${!avoidUrl.isNullOrBlank()}")
        val excludeBvids = AccompanimentBlocklist.bareIdsFor("bilibili", blockedKeys)
        val excludeNeIds = AccompanimentBlocklist.bareIdsFor("netease", blockedKeys)
        val excludeFiveIds = AccompanimentBlocklist.bareIdsFor("fivesing", blockedKeys)
        suppliers.add("bilibili" to {
            DiagLog.i("BILI_ACCOMP_INVOKE", "已发起 B 站伴奏解析 name=${song.name} singer=${song.singer}")
            val fn = biliAccompLoaderForTest
            if (fn != null) fn(song, avoidUrl) else BilibiliAccompaniment.find(
                song, avoidUrl, budgetMs = (budgetMs - 300L).coerceIn(2_000L, 5_500L), excludeBvids = excludeBvids
            )
        })
        sourceOrNull("netease")?.let { src ->
            suppliers.add("netease" to {
                if (src is com.ld.ktv.source.NeteaseSource) src.accompanimentExcluding(song, excludeNeIds) else src.accompaniment(song)
            })
        }
        sourceOrNull("fivesing")?.let { src ->
            suppliers.add("fivesing" to {
                if (src is com.ld.ktv.source.FivesingSource) src.accompanimentExcluding(song, excludeFiveIds) else src.accompaniment(song)
            })
        }
        if (suppliers.isEmpty()) return null

        val n = suppliers.size
        val branchCalls = ArrayList<MutableList<okhttp3.Call>>(n).apply {
            repeat(n) { add(ArrayList<okhttp3.Call>(4)) }
        }
        val q = LinkedBlockingQueue<RaceResult>()
        for ((idx, s) in suppliers.withIndex()) {
            fallbackPool.execute {
                if (Thread.currentThread().isInterrupted) return@execute
                val calls = branchCalls[idx]
                Http.setCurrentCallList(calls)
                try {
                    val t = runCatching { s.second() }.getOrNull()
                    q.offer(RaceResult(s.first, t))
                } finally {
                    Http.setCurrentCallList(null)
                    Thread.interrupted()
                }
            }
        }

        val done = BooleanArray(n)
        val results = arrayOfNulls<Track>(n)
        val idByIndex = suppliers.map { it.first }.toTypedArray()
        fun isUsable(t: Track?): Boolean = t != null &&
            (avoidUrl.isNullOrBlank() || t.url != avoidUrl) &&
            !AccompanimentBlocklist.isBlocked(t, blockedKeys)
        fun allHigherDone(rank: Int): Boolean = (0 until rank).all { done[it] }

        val deadline = System.currentTimeMillis() + budgetMs
        var completed = 0
        var fiveYieldSince = 0L
        try {
            while (completed < n) {
                if (Thread.currentThread().isInterrupted) break
                val now = System.currentTimeMillis()
                // 1) 常规选择：最低可落定 rank 的所有更高优先级源都已跑完
                if (now < deadline) {
                    for (r in 0 until n) {
                        if (!done[r]) continue
                        if (!allHigherDone(r)) continue
                        val t = results[r]
                        if (isUsable(t)) return idByIndex[r] to t!!
                        // 已跑完但结果为空：继续看更低 rank（更高 rank 也已空才走到这）
                    }
                    // 5sing 已出可用结果但 B站/网易云 仍在慢搜索：只让路 1.5s，避免 B站卡满预算把已到手的 5sing 拖丢
                    val fiveIdx = n - 1
                    if (done[fiveIdx] && isUsable(results[fiveIdx]) && !allHigherDone(fiveIdx)) {
                        if (fiveYieldSince == 0L) fiveYieldSince = now
                        if (now - fiveYieldSince >= 1_500L) return idByIndex[fiveIdx] to results[fiveIdx]!!
                    } else {
                        fiveYieldSince = 0L
                    }
                    // 若所有源都跑完且全空则结束
                    if ((0 until n).all { done[it] }) return null
                } else {
                    // 2) 到点超时：在已出结果里按优先级挑可用的
                    for (r in 0 until n) {
                        val t = results[r]
                        if (done[r] && isUsable(t)) return idByIndex[r] to t!!
                    }
                    break
                }

                val waitMs = (deadline - System.currentTimeMillis()).coerceIn(20L, 120L)
                val item = try {
                    q.poll(waitMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } ?: continue
                val idx = idByIndex.indexOf(item.id)
                if (idx >= 0 && !done[idx]) {
                    done[idx] = true
                    results[idx] = item.track
                    completed++
                }
            }
            // 中断/收尾兜底：按优先级顺序找可用结果
            for (r in 0 until n) {
                val t = results[r]
                if (done[r] && isUsable(t)) return idByIndex[r] to t!!
            }
            return null
        } finally {
            // 胜者产生或超时退出时，立即取消未完成的落败分支 HTTP 请求，释放连接与全局许可给下一首
            branchCalls.forEach { cancelCallList(it) }
        }
    }

    private val fallbackPool: ExecutorService by lazy {
        // 缓存守护线程池：竞速与预算调用即时拿到线程、绝不因前序超时未断开的请求占满固定池而排队漏调 B 站
        Executors.newCachedThreadPool { r -> Thread(r, "accomp-resolve-race-${System.nanoTime() % 100000}").apply { isDaemon = true } }
    }

    /** SourceManager.get 在目标 id 缺失时会退化成第一个源，这里必须核对 id 防止串用其它源。 */
    private fun sourceOrNull(id: String): MusicSource? {
        val s = runCatching { SourceManager.get(id) }.getOrNull() ?: return null
        return if (s.id == id) s else null
    }

    private fun originalWithRetry(source: MusicSource, song: Song): Track? {
        try {
            source.original(song)?.let { return it }
            DiagLog.w("TRACK_ORIGINAL_RETRY", "原曲接口首次返回空，180ms 后重试最后1次 id=${song.id}")
        } catch (t: Throwable) {
            DiagLog.w("TRACK_ORIGINAL_RETRY", "原曲接口首次异常 ex=${t.javaClass.simpleName}:${t.message}，180ms 后重试最后1次")
        }
        if (Thread.currentThread().isInterrupted) return null
        try { Thread.sleep(180L) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return null }
        return runCatching { source.original(song) }.getOrNull()
            ?: run { DiagLog.w("TRACK_ORIGINAL_FAIL", "原曲重试1次仍失败 id=${song.id}"); null }
    }

    private fun protectTrackFile(song: Song, track: Track) {
        CacheManager.unprotectAll()
        CacheManager.protectFile(CacheManager.audioFile(song, track.kind))
        CacheManager.protectFile(CacheManager.audioFile(song, track.kind, track.sourceId))
        track.localFile?.let { CacheManager.protectFile(it) }
    }

    private fun tagSource(track: Track, fallback: String): Track =
        if (track.sourceId.isNotBlank()) track else track.copy(sourceId = track.lyricHint?.sourceId ?: fallback)

    private fun playableOf(
        context: Context,
        song: Song,
        track: Track,
        kind: TrackKind,
        label: String,
        canCache: Boolean,
        accompaniment: Boolean,
        cacheTag: String = "",
        blocked: Set<String> = emptySet()
    ): Outcome? {
        val file = CacheManager.audioFile(song, kind, cacheTag)
        val fileBlocked = "file:${file.absolutePath}" in blocked
        if (fileBlocked) runCatching { file.delete() }
        if (canCache && !fileBlocked && file.exists() && file.length() > 0) {
            if (CacheManager.isValidAudio(file)) {
                CacheManager.touch(file)
                return Outcome(track.copy(localFile = file, url = file.absolutePath), accompaniment, label + "（已缓存）")
            }
            runCatching { file.delete() }
        }
        if (kind == TrackKind.PLATFORM_ACCOMP && blocked.isNotEmpty() && AccompanimentBlocklist.trackKeyOf(track) in blocked) return null
        // 不启动后台整首下载；手动“缓存歌曲”入口仍会下载并校验格式
        return Outcome(track, accompaniment, label)
    }

    fun obtainOriginalLocal(context: Context, song: Song, source: MusicSource, canCache: Boolean): File? {
        val file = CacheManager.audioFile(song, TrackKind.ORIGINAL)
        if (file.exists() && file.length() > 0) {
            if (CacheManager.isValidAudio(file)) return file
            runCatching { file.delete() }
        }
        if (!canCache) return null
        val track = runCatching { source.original(song) }.getOrNull() ?: return null
        return if (CacheManager.download(track.url, track.headers, file)) file else null
    }

    /** 手动缓存：原曲 + 清洗后歌词 + 封面，仅 WiFi/缓存开关逻辑仍由 CacheManager/Prefs 约束。 */
    fun cacheSong(context: Context, song: Song): Boolean {
        val source = SourceManager.get(song.sourceId)
        var ok = obtainOriginalLocal(context, song, source, true) != null
        runCatching {
            val lyric = source.lyric(song)
            if (lyric != null && !lyric.isEmpty) {
                CacheManager.writeLyric(song, toLrc(lyric))
                ok = true
            }
        }
        runCatching {
            val cover = source.coverUrl(song)
            if (!cover.isNullOrBlank()) CacheManager.downloadCover(song, cover)
        }
        return ok
    }

    /**
     * 序列化歌词缓存：含逐字曲线时写成标准增强 LRC（<mm:ss.SSS> 字词标签 + 末尾结束标记），
     * 使缓存再读时 LrcParser 仍能还原逐字渐变曲线和真实句尾，退回普通 LRC 时不丢原有行时间戳。
     */
    fun toLrc(lyric: com.ld.ktv.source.Lyric): String =
        lyric.lines.joinToString("\n") { line ->
            val head = tagMs(line.timeMs, '[', ']')
            val roleTag = if (line.role == 'M') "男:" else if (line.role == 'F') "女:" else ""
            val curve = line.krcCurve
            if (curve == null || curve.size < 2 || line.text.isEmpty()) {
                return@joinToString head + roleTag + line.text
            }
            val n = curve.size
            val sb = StringBuilder()
            sb.append(head).append(roleTag)
            for (i in 0 until n) {
                val t = curve[i] ushr 32
                val p0 = ((curve[i] and 0xFFFFFFFFL).toInt() * line.text.length) / 1_000
                val p1 = if (i + 1 < n) (((curve[i + 1] and 0xFFFFFFFFL).toInt() * line.text.length) / 1_000) else line.text.length
                sb.append(tagMs(t, '<', '>'))
                if (i < n - 1 && p1 > p0) {
                    sb.append(line.text, p0.coerceIn(0, line.text.length), p1.coerceIn(p0, line.text.length))
                }
            }
            sb.toString()
        }

    private fun tagMs(ms: Long, open: Char, close: Char): String {
        val total = ms.coerceAtLeast(0L)
        val min = total / 60_000L
        val sec = (total % 60_000L) / 1_000L
        val milli = total % 1_000L
        return "$open%02d:%02d.%03d$close".format(min, sec, milli)
    }
}
