package com.ld.ktv.player

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.source.AccompanimentTitle
import com.ld.ktv.source.SongMatch
import com.ld.ktv.source.Track
import com.ld.ktv.source.TrackKind
import com.ld.ktv.source.VersionMatch
import com.ld.ktv.util.CookieVault
import com.ld.ktv.util.DiagLog
import java.net.URLEncoder
import java.util.Locale

/**
 * B 站伴奏解析（2.2.7 增强）：
 *  - 酷狗无原版伴奏时优先拉 B 站：关键词优先「歌手 歌名 伴奏」，未命中再试「歌名 伴奏」「歌名 原版伴奏」；
 *  - 走 Http.getDirect（不占全局 2 路 metaPermits，避免被 MV/歌词请求排队饿死）；
 *  - 过滤钢琴/消音/去伴奏纯人声/鼓点轨/教学曲谱/变速倍速/片段/非同名标题；
 *  - 标题里的 (Live)/（Live）只是标注原曲为 Live 综艺版本，不再一刀切禁掉；
 *  - 取 DASH 最高码率纯音频流，拉流带 BiliTV 裸 UA + 视频页 Referer（实测 CDN 206）。
 */
object BilibiliAccompaniment {

    @Volatile internal var httpGetForTest: ((url: String, headers: Map<String, String>) -> String)? = null

    private const val BILI_COOKIE = "buvid3=LDKTV00-1111-2222-3333-444444444444infoc"
    private const val HTTP_CONNECT_MS = 1_200
    private const val HTTP_READ_MS = 1_500
    private const val DEFAULT_BUDGET_MS = 3_000L
    private const val MAX_CANDIDATES_TRIED = 4

    private val BAN_CN = listOf(
        "钢琴", "导唱", "伴唱", "带唱", "变速", "升调", "降调", "教学", "教程",
        "动态谱", "简谱", "吉他谱", "曲谱", "乐谱", "谱子", "独奏", "指弹", "清唱",
        "片段", "试听", "消音", "消声", "去伴奏", "纯人声", "鼓点", "倍速",
        "视频素材", "背景素材", "led背景", "素材定制", "大屏素材", "屏幕素材",
        "0.88x", "0.9x", "1.1x", "1.25x",
        "led动画素材", "舞台大屏幕", "mp4舞台", "动画素材", "大屏背景",
        "伪原曲", "含低音量原声", "含原声", "带原唱", "微原声", "dy号", "和声版"
    )
    private val RESTRUCTURE_BAN = listOf("全新编曲", "重新编曲", "重编曲", "改编编曲", "乐队版", "不插电")
    private val BAN_RE = listOf(Regex("""\b(dj|remix|mashup|drums?)\b"""))
    private val HTML_TAG = Regex("<[^>]+>")

    data class ScoredCandidate(
        val bvid: String,
        val title: String,
        val durationMs: Long,
        val score: Int
    )

    fun find(song: Song, avoidUrl: String? = null, budgetMs: Long = DEFAULT_BUDGET_MS): Track? =
        find(song, avoidUrl, budgetMs, emptySet())

    fun find(song: Song, avoidUrl: String?, budgetMs: Long, excludeBvids: Set<String>): Track? {
        if (httpGetForTest == null && isRobolectricEnv()) return null
        val deadline = System.currentTimeMillis() + budgetMs
        val baseTitle = com.ld.ktv.source.LyricFallback.cleanBaseTitle(song.name)
            .ifBlank { SongMatch.normalizedSearchTitle(song.name) }.trim()
        if (baseTitle.isBlank()) return null
        val versionText = "${song.name} ${song.album}"
        val programTag = com.ld.ktv.source.VersionMatch.firstProgramTag(versionText)
        val singerTerm = SongMatch.searchSingerTerm(song.singer, versionText)

        val keywords = listOfNotNull(
            if (singerTerm.isNotBlank() && programTag != null) "$singerTerm $baseTitle $programTag 伴奏" else null,
            if (singerTerm.isNotBlank()) "$singerTerm $baseTitle 伴奏" else null,
            "$baseTitle 伴奏",
            "$baseTitle 原版伴奏"
        ).distinct()

        val avoidSet = HashSet<String>()
        if (!avoidUrl.isNullOrBlank()) avoidSet.add(avoidUrl)
        val triedBvids = HashSet<String>(excludeBvids)
        var triedTotal = 0

        for (kw in keywords) {
            if (Thread.currentThread().isInterrupted || System.currentTimeMillis() > deadline - 450L || triedTotal >= MAX_CANDIDATES_TRIED) break
            val kwEnc = URLEncoder.encode(kw, "UTF-8")
            val searchUrl = "https://api.bilibili.com/x/web-interface/search/all/v2?keyword=$kwEnc&page=1"
            val body = try {
                apiGet(searchUrl, null, (deadline - System.currentTimeMillis() - 400L).coerceIn(800L, 2_000L).toInt())
            } catch (e: Throwable) {
                DiagLog.w("BILI_ACCOMP_SEARCH_EX", "B站伴奏搜索异常 kw=$kw ex=${e.javaClass.simpleName}:${e.message?.take(60)}")
                null
            } ?: continue
            val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: continue
            if (root.get("code")?.takeIf { !it.isJsonNull }?.asInt != 0) continue
            val sections = root.getAsJsonObject("data")?.getAsJsonArray("result") ?: continue
            var arr: JsonArray? = null
            sections.forEach { sec ->
                val o = sec.takeIf { it.isJsonObject }?.asJsonObject ?: return@forEach
                if (o.get("result_type")?.takeIf { !it.isJsonNull }?.asString == "video") {
                    arr = o.getAsJsonArray("data") ?: o.getAsJsonArray("result")
                }
            }
            val items = arr ?: continue
            val scored = ArrayList<ScoredCandidate>()
            for (el in items) {
                val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val c = scoreCandidate(o, baseTitle, song.singer, song.durationMs, versionText) ?: continue
                if (c.bvid !in triedBvids) scored.add(c)
            }
            scored.sortWith(compareByDescending<ScoredCandidate> { it.score })
            DiagLog.i("BILI_ACCOMP_CANDS", "kw=$kw raw=${items.size()} valid=${scored.size}")

            // 三方对齐第一原则：先在同一 Live/录音棚版本池里按时长差最接近挑伴奏（前奏长度同源概率最高），
            // 严筛池无可用再放宽到 ±12s 内，最后才回完整 scored 池兜底，绝不因严筛导致无伴奏。
            val targetDurMs = song.durationMs
            val wantLiveTarget = VersionMatch.isLive(versionText) || programTag != null
            fun isLiveCandTitle(t: String): Boolean {
                val lo = t.lowercase(Locale.ROOT)
                return VersionMatch.isLive(t) || lo.contains("live") || lo.contains("现场") || lo.contains("演唱会") ||
                    VersionMatch.programTags(t).isNotEmpty()
            }
            val strictVer = scored.filter { c ->
                val diffOk = targetDurMs <= 0L || kotlin.math.abs(c.durationMs - targetDurMs) <= 12_000L
                val verOk = if (wantLiveTarget) {
                    isLiveCandTitle(c.title)
                } else {
                    !isLiveCandTitle(c.title) || (programTag != null && programTag in VersionMatch.programTags(c.title))
                }
                diffOk && verOk
            }.sortedWith(
                compareBy<ScoredCandidate> { if (targetDurMs > 0L) kotlin.math.abs(it.durationMs - targetDurMs) else 0L }
                    .thenByDescending { it.score }
            )
            val closeDur = scored.filter { targetDurMs <= 0L || kotlin.math.abs(it.durationMs - targetDurMs) <= 12_000L }
            val orderedCands = ArrayList<ScoredCandidate>(scored.size)
            strictVer.forEach { if (it !in orderedCands) orderedCands.add(it) }
            closeDur.forEach { if (it !in orderedCands) orderedCands.add(it) }
            scored.forEach { if (it !in orderedCands) orderedCands.add(it) }

            for (cand in orderedCands) {
                if (triedTotal >= MAX_CANDIDATES_TRIED || System.currentTimeMillis() > deadline - 250L) break
                if (cand.bvid in excludeBvids) continue
                if (!triedBvids.add(cand.bvid)) continue
                triedTotal++
                val urls = runCatching { resolveDashAudioUrls(cand.bvid, avoidSet, deadline, song.durationMs) }.getOrElse {
                    DiagLog.w("BILI_ACCOMP_STREAM_EX", "bvid=${cand.bvid} 取流异常 ${it.javaClass.simpleName}")
                    emptyList()
                }
                val chosen = urls.firstOrNull { it !in avoidSet } ?: continue
                DiagLog.i("BILI_ACCOMP_OK", "bvid=${cand.bvid} score=${cand.score} dur=${cand.durationMs} title=${cand.title}")
                return Track(
                    url = chosen,
                    kind = TrackKind.PLATFORM_ACCOMP,
                    headers = mediaHeaders(cand.bvid),
                    // 稳定的 bvid 作为缓存/歌词作用域锚点，避免 B 站签名 CDN URL 每次变化导致歌词缓存永不命中或串用
                    lyricHint = com.ld.ktv.data.Song(
                        sourceId = "bilibili", id = cand.bvid, name = baseTitle, singer = song.singer,
                        // 把伴奏视频自身的 Live/现场属性透传给选词上下文，避免拿录音棚 KRC 去配 Live 伴奏
                        album = listOfNotNull(
                            if (isLiveCandTitle(cand.title)) "Live 现场" else null,
                            VersionMatch.firstProgramTag(cand.title) ?: (programTag ?: song.album).takeIf { pt ->
                                pt.isNotBlank() && VersionMatch.programTags(pt).isEmpty()
                            }
                        ).filter { it.isNotBlank() }.joinToString(" "),
                        durationMs = cand.durationMs,
                        extra = mapOf("bvid" to cand.bvid, "srcTitle" to cand.title)
                    ),
                    sourceId = "bilibili"
                )
            }
        }
        DiagLog.w("BILI_ACCOMP_MISS", "B站伴奏未找到可用流 name=$baseTitle singer=$singerTerm tried=$triedTotal")
        return null
    }

    private fun objOrNull(parent: com.google.gson.JsonObject?, key: String): com.google.gson.JsonObject? =
        parent?.get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun strField(obj: com.google.gson.JsonObject?, key: String): String {
        val el = obj?.get(key) ?: return ""
        return if (el.isJsonPrimitive) runCatching { el.asString }.getOrDefault("") else ""
    }

    internal fun extractBiliCommentTexts(body: String): List<String> {
        val root = runCatching { JsonParser.parseString(body) }.getOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return emptyList()
        val code = root.get("code")?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asInt }.getOrDefault(-1) } ?: -1
        if (code != 0) return emptyList()
        val data = objOrNull(root, "data") ?: return emptyList()
        val out = ArrayList<String>(8)
        fun collectReply(r: com.google.gson.JsonObject?) {
            val c = objOrNull(r, "content")
            val msg = strField(c, "message").take(500)
            if (msg.isNotBlank()) out.add(msg)
        }
        collectReply(objOrNull(objOrNull(data, "upper"), "top"))
        val topArr = data.get("top_replies")?.takeIf { it.isJsonArray }?.asJsonArray
        if (topArr != null) {
            for (i in 0 until minOf(4, topArr.size())) collectReply(topArr[i].takeIf { it.isJsonObject }?.asJsonObject)
        }
        val replies = data.get("replies")?.takeIf { it.isJsonArray }?.asJsonArray
        if (replies != null) {
            for (i in 0 until minOf(4, replies.size())) collectReply(replies[i].takeIf { it.isJsonObject }?.asJsonObject)
        }
        return out.distinct().take(8)
    }

    private fun isBiliCommentAd(oid: Long, bvid: String, budgetMs: Long): Boolean {
        val url = "https://api.bilibili.com/x/v2/reply?type=1&oid=$oid&sort=2&ps=5"
        val body = try {
            apiGet(url, bvid, budgetMs.toInt().coerceIn(600, 1_200))
        } catch (_: Throwable) { return false }
        val texts = extractBiliCommentTexts(body)
        return texts.any { com.ld.ktv.source.AccompanimentAdFilter.isAdComment(it) }
    }

    private fun apiGet(url: String, bvid: String?, callTimeoutMs: Int = 0): String {
        val headers = apiHeaders(bvid)
        httpGetForTest?.let { return it(url, headers) }
        return Http.getDirect(url, headers, HTTP_CONNECT_MS, HTTP_READ_MS, callTimeoutMs = callTimeoutMs)
    }

    private fun resolveDashAudioUrls(
        bvid: String,
        avoidSet: Set<String>,
        deadlineMs: Long,
        targetDurationMs: Long = 0L
    ): List<String> {
        val viewRemain = (deadlineMs - System.currentTimeMillis())
        if (viewRemain < 500L) return emptyList()
        val viewUrl = "https://api.bilibili.com/x/web-interface/view?bvid=$bvid"
        val viewBody = apiGet(viewUrl, bvid, (viewRemain / 2).coerceIn(600L, 1_600L).toInt())
        val vRoot = JsonParser.parseString(viewBody).asJsonObject
        if (vRoot.get("code")?.takeIf { !it.isJsonNull }?.asInt != 0) return emptyList()
        val data = vRoot.getAsJsonObject("data") ?: return emptyList()

        // 详情页复核：标题/简介/UP主带明显引流特征时直接放弃，防止搜索摘要未暴露广告
        val vTitle = data.get("title")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val vDesc = data.get("desc")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val vOwnerObj = data.getAsJsonObject("owner")
        val vOwner = vOwnerObj?.get("name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        val vOwnerMid = vOwnerObj?.get("mid")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        if (com.ld.ktv.source.AccompanimentAdFilter.isAdBiliCandidate(vTitle, vOwner, vDesc, "", vOwnerMid) ||
            com.ld.ktv.source.AccompanimentAdFilter.isAdDescription(vDesc)
        ) {
            DiagLog.w("BILI_ACCOMP_AD_VIEW_SKIP", "bvid=$bvid 详情页命中推广/引流特征，放弃")
            return emptyList()
        }

        var cid = data.get("cid")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val pages = data.getAsJsonArray("pages")
        fun pageDurOk(p: JsonObject): Boolean {
            val sec = p.get("duration")?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrDefault(0L) } ?: 0L
            val ms = sec * 1_000L
            if (ms <= 0L) return true
            if (ms < 35_000L) return false
            if (targetDurationMs >= 90_000L && ms < targetDurationMs / 2L) return false
            if (targetDurationMs > 0L && kotlin.math.abs(ms - targetDurationMs) > 90_000L) return false
            return true
        }
        if (pages != null && pages.size() > 0) {
            var bestPage: JsonObject? = null
            for (el in pages) {
                val p = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val part = p.get("part")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                if (com.ld.ktv.source.AccompanimentAdFilter.isAdPartName(part) || !pageDurOk(p)) continue
                if (part.contains("纯伴奏") || part.contains("伴奏")) { bestPage = p; if (part.contains("纯伴奏")) break }
            }
            if (bestPage == null) {
                val p0 = pages[0].takeIf { it.isJsonObject }?.asJsonObject
                val p0Part = p0?.get("part")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
                if (p0 != null && !com.ld.ktv.source.AccompanimentAdFilter.isAdPartName(p0Part) && pageDurOk(p0)) bestPage = p0
            }
            if (bestPage == null && pages.size() > 1) {
                DiagLog.w("BILI_ACCOMP_NO_CLEAN_PART", "bvid=$bvid 分P全为广告/异常时长页，剔除")
                return emptyList()
            }
            bestPage?.get("cid")?.takeIf { !it.isJsonNull }?.asString?.let { cid = it }
        }
        if (cid.isBlank()) return emptyList()

        // 选定该 BV 前核查置顶/热评是否含卖伴奏/收费引流（免费网盘分享不误伤；接口异常或超时一律放行不误杀）
        val cidLong = cid.toLongOrNull() ?: 0L
        val aidLong = data.get("aid")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let { runCatching { it.asLong }.getOrDefault(0L) } ?: 0L
        val commentBudgetMs = (deadlineMs - System.currentTimeMillis() - 1_000L).coerceAtMost(1_000L)
        if (commentBudgetMs >= 550L && (aidLong > 0L || cidLong > 0L)) {
            val oid = if (aidLong > 0L) aidLong else cidLong
            if (isBiliCommentAd(oid, bvid, commentBudgetMs)) {
                DiagLog.w("BILI_ACCOMP_AD_COMMENT_SKIP", "bvid=$bvid 置顶/热评命中卖伴奏引流特征，直接不选")
                return emptyList()
            }
        }

        val playRemain = (deadlineMs - System.currentTimeMillis())
        if (playRemain < 500L) return emptyList()
        val playUrl = "https://api.bilibili.com/x/player/playurl?bvid=$bvid&cid=$cid&qn=80&fnval=16&fnver=0&platform=pc&high_quality=1&try_look=1&fourk=0"
        val pBody = apiGet(playUrl, bvid, playRemain.coerceIn(700L, 1_600L).toInt())
        val pRoot = JsonParser.parseString(pBody).asJsonObject
        if (pRoot.get("code")?.takeIf { !it.isJsonNull }?.asInt != 0) return emptyList()
        val dash = pRoot.getAsJsonObject("data")?.getAsJsonObject("dash") ?: return emptyList()
        val audios = dash.getAsJsonArray("audio") ?: return emptyList()
        val list = ArrayList<Pair<Int, JsonObject>>()
        for (el in audios) {
            val o = el.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val bw = o.get("bandwidth")?.takeIf { !it.isJsonNull }?.asInt ?: 0
            list.add(bw to o)
        }
        list.sortByDescending { it.first }

        val out = ArrayList<String>()
        for ((_, o) in list) {
            val primary = o.get("baseUrl")?.takeIf { !it.isJsonNull }?.asString
                ?: o.get("base_url")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val backups = ArrayList<String>()
            val bArr = o.getAsJsonArray("backupUrl") ?: o.getAsJsonArray("backup_url")
            if (bArr != null) {
                for (b in bArr) b.takeIf { it.isJsonPrimitive }?.asString?.let { backups.add(it) }
            }
            for (u in listOf(primary) + backups) {
                if (u.isNotBlank() && (u.startsWith("https://") || u.startsWith("http://")) && u !in avoidSet && u !in out &&
                    !com.ld.ktv.source.AccompanimentAdFilter.isAdUrl(u)
                ) {
                    out.add(u)
                }
            }
        }
        return out
    }

    internal fun scoreCandidate(o: JsonObject, baseTitle: String, singer: String, targetDurationMs: Long = 0L, versionText: String = ""): ScoredCandidate? {
        val bvid = o.get("bvid")?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()
        if (bvid.isBlank()) return null
        if (o.get("is_charge_video")?.takeIf { !it.isJsonNull }?.asBoolean == true ||
            o.get("is_pay")?.takeIf { !it.isJsonNull }?.asInt == 1
        ) return null

        val rawTitle = o.get("title")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val title = HTML_TAG.replace(rawTitle, "").replace("&amp;", "&").trim()
        val lowerTitle = title.lowercase(Locale.ROOT)
        val tagStr = (o.get("tag")?.takeIf { !it.isJsonNull }?.asString.orEmpty() + " " +
            o.get("tags")?.takeIf { !it.isJsonNull }?.asString.orEmpty()).lowercase(Locale.ROOT)

        val hasAccomp = lowerTitle.contains("伴奏") || lowerTitle.contains("instrumental") ||
            lowerTitle.contains("karaoke") || tagStr.contains("伴奏")
        if (!hasAccomp) return null
        if (BAN_CN.any { lowerTitle.contains(it) } || BAN_RE.any { it.containsMatchIn(lowerTitle) }) return null
        if (com.ld.ktv.source.AccompanimentAdFilter.isUnwantedSound(title, tagStr, baseName = baseTitle)) return null
        // 结构重编曲/现场改编版与常规目标版本旋律段落不同：目标本身没标注这些属性时不选，防歌词怎么移都对不上
        val targetVerLower = versionText.lowercase(Locale.ROOT)
        for (w in RESTRUCTURE_BAN) {
            if (lowerTitle.contains(w) && !targetVerLower.contains(w)) return null
        }
        if (lowerTitle.contains("音乐节") && !targetVerLower.contains("音乐节")) return null
        if (!AccompanimentTitle.coreTitleMatches(title, baseTitle, singer)) return null

        val durationMs = parseDurationMs(o.get("duration")?.takeIf { !it.isJsonNull }?.asString.orEmpty())
        if (durationMs in 1L until 35_000L) return null

        val author = o.get("author")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        if (author.trim() == "账号已注销") return null
        val desc = o.get("description")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val biliMid = o.get("mid")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let { runCatching { it.asString }.getOrDefault("") }.orEmpty()
        if (com.ld.ktv.source.AccompanimentAdFilter.isAdBiliCandidate(title, author, desc, tagStr, biliMid)) {
            if (com.ld.ktv.source.AccompanimentAdFilter.isBannedBiliUp(biliMid, author)) {
                DiagLog.i("BILI_ACCOMP_BAN_UP", "屏蔽广告UP主 mid=$biliMid author=$author")
            }
            return null
        }
        if (com.ld.ktv.source.AccompanimentAdFilter.isUnwantedSound(desc, baseName = baseTitle)) return null
        val verCtx = versionText.ifBlank { baseTitle }
        val singerHit = singer.isNotBlank() && (
            SongMatch.allSingersMentioned("$title $author", singer, verCtx) ||
                SongMatch.allSingersMentioned(tagStr, singer, verCtx) ||
                (SongMatch.allSingersMentioned("$title $desc", singer, verCtx) && !tagStr.contains("alan walker"))
            )
        // 指定歌手时必须有本人/该组合歌手证据，拒绝拿 Alan Walker 等其他歌手同名原版伴奏顶替
        if (singer.isNotBlank() && !singerHit) return null

        val candVersionText = "$title $tagStr"
        val tp = com.ld.ktv.source.VersionMatch.programTags(verCtx)
        val cp = com.ld.ktv.source.VersionMatch.programTags(candVersionText)
        // 明确属于其他节目的伴奏直接排除（防把别的节目编曲/前奏当本节目伴奏）
        if (tp.isNotEmpty() && cp.isNotEmpty() && cp.none { it in tp }) return null

        var score = 100
        if (singerHit) score += 50
        if (tp.isNotEmpty() && cp.any { it in tp }) score += 55
        else if (VersionMatch.isLive(verCtx) && (lowerTitle.contains("live") || tagStr.contains("live"))) score += 20
        score += com.ld.ktv.source.VersionMatch.editionScore(verCtx, candVersionText)

        when {
            lowerTitle.contains("原版伴奏") || lowerTitle.contains("官方伴奏") -> score += 14
            lowerTitle.contains("纯伴奏") || lowerTitle.contains("无和声") -> score += 12
            lowerTitle.contains("ktv") || lowerTitle.contains("卡拉ok") -> score += 10
        }
        if (lowerTitle.contains("无损") || lowerTitle.contains("高品质")) score += 5
        if (lowerTitle.contains("演出背景")) score -= 20
        if (Regex("""\bmmo\b""").containsMatchIn(lowerTitle)) score -= 10
        if (lowerTitle.contains("和声") && !lowerTitle.contains("无和声")) score -= 3

        val play = o.get("play")?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.let {
            runCatching { it.asLong }.getOrDefault(0L)
        } ?: 0L
        score += minOf(play / 50_000L, 4L).toInt()

        if (durationMs > 0L && targetDurationMs > 0L) {
            val diff = kotlin.math.abs(durationMs - targetDurationMs)
            if (diff > 60_000L) return null
            // 时长接近代表同母版/同剪辑概率高：权重高于「纯伴奏/卡拉OK」标签差，避免选到剪了前奏/片尾的异版伴奏造成 1~2 秒错位
            score += (when {
                diff <= 2_000L -> 55
                diff <= 5_000L -> 42
                diff <= 10_000L -> 28
                diff <= 20_000L -> 15
                else -> 4
            }) - (diff / 2_000L).toInt()
        }
        return ScoredCandidate(bvid, title, durationMs, score)
    }

    private fun parseDurationMs(raw: String): Long {
        val parts = raw.trim().split(":").map { it.toLongOrNull() ?: return 0L }
        return when (parts.size) {
            2 -> (parts[0] * 60 + parts[1]) * 1_000L
            3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1_000L
            else -> 0L
        }
    }

    private fun apiHeaders(bvid: String?): Map<String, String> = mapOf(
        "User-Agent" to Http.UA,
        "Referer" to if (bvid.isNullOrBlank()) "https://www.bilibili.com/" else "https://www.bilibili.com/video/$bvid",
        "Cookie" to mergedCookie(),
        "Accept" to "application/json"
    )

    private fun mediaHeaders(bvid: String): Map<String, String> = mapOf(
        "User-Agent" to MVResolver.BILI_MEDIA_UA,
        "Referer" to "https://www.bilibili.com/video/$bvid",
        "Cookie" to mergedCookie()
    )

    private fun mergedCookie(): String {
        val extra = runCatching { CookieVault.load("bilibili") }.getOrNull()
        return if (extra.isNullOrBlank()) BILI_COOKIE else "$BILI_COOKIE; $extra"
    }

    private fun isRobolectricEnv(): Boolean = runCatching {
        Class.forName("org.robolectric.Robolectric")
        true
    }.getOrDefault(false)
}
