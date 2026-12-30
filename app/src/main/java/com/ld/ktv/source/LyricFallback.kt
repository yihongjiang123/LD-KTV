package com.ld.ktv.source

import com.ld.ktv.data.Song
import com.ld.ktv.util.DiagLog
import kotlin.math.abs

/**
 * 歌词兜底与伴奏同版匹配：
 * 1. 伴奏实际播放的是哪一版（Live / 录音棚、时长多少），歌词就必须找同一版；
 * 2. 歌名基础名归一后必须全等（拒绝子串串歌），歌手按艺人分隔项精确匹配（拒绝“王少杰”撞“王峰”）；
 * 3. 伴奏/纯音乐条目（如“纯音乐，请欣赏”）一律不当人唱歌词；
 * 4. 5sing 伴奏标题里的脏 originSinger（例如“野草 Live”被填成原唱）在提取清洗歌名/歌手时剔除。
 */
object LyricFallback {

    data class TrackLyricContext(
        val baseTitle: String,
        val singer: String,
        val wantLive: Boolean,
        val audioDurationMs: Long,
        val targetName: String,
        val versionText: String = ""
    )

    data class MatchedLyric(val lyric: Lyric, val candidateId: String)

    private val LIVE_WORD = Regex("(?<![a-z])live(?![a-z])", RegexOption.IGNORE_CASE)
    private val INSTRUMENTAL_TAG = Regex(
        "伴奏|纯音乐|karaoke|(?<![a-z])instrumental(?![a-z])|(?<![a-z])inst(?![a-z])",
        RegexOption.IGNORE_CASE
    )
    private val SPLIT_ARTIST = Regex("[/、,&，＆|]+")
    private val DASH_SPLIT = Regex("\\s*[-—–]\\s*")
    private val HTML_TAG = Regex("<[^>]+>")
    private val PAREN_BLOCK = Regex("[（(][^)）]*[)）]")
    private val MODIFIER_ONLY = setOf("伴奏", "原版伴奏", "和声伴奏", "纯伴奏", "纯音乐", "原版", "伴奏带", "instrumental")
    private val ALLOWED_PAREN = listOf(
        "live", "现场", "演唱会", "原版", "录音棚", "伴奏", "纯音乐", "dj", "remix", "国语", "粤语",
        "男声", "女声", "独唱", "合唱", "官方", "新版", "经典", "版", "inst", "instrumental"
    )
    private val FAN_WORDS = listOf(
        "翻唱", "cover", "Cover", "翻自", "钢琴", "伴奏", "纯音乐", "片段",
        "饭制", "反应", "reaction", "教学", "字幕版", "翻唱版", "钢琴版"
    )

    private fun cleanHtml(raw: String): String = raw.replace(HTML_TAG, "").trim()

    private fun norm(text: String?): String = SongMatch.normName(text)

    private fun isModifierOnly(part: String): Boolean {
        val n = norm(part)
        if (n.isEmpty()) return true
        return MODIFIER_ONLY.any { n == norm(it) } || n.all { ch -> ch.isDigit() || ch in "xX倍速版" }
    }

    private fun hasInstrumentalTag(name: String): Boolean = INSTRUMENTAL_TAG.containsMatchIn(name)

    fun isLiveTitle(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return LIVE_WORD.containsMatchIn(text) || text.contains("现场") || text.contains("演唱会")
    }

    private fun dashParts(raw: String): List<String> =
        cleanHtml(raw).split(DASH_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }

    private fun pickTitlePartIndex(parts: List<String>, singerHint: String?): Int {
        if (parts.isEmpty()) return -1
        val singerN = norm(singerHint)
        val idx = parts.indexOfFirst { p ->
            val pn = norm(p)
            pn.isNotEmpty() && !isModifierOnly(p) && (singerN.isEmpty() || pn != singerN)
        }
        return if (idx >= 0) idx else 0
    }

    /** 从任意来源（网易云 / 5sing 原始长标题）提取基础歌名：去掉歌手段、Live/伴奏修饰词与括号注释。 */
    fun cleanBaseTitle(raw: String?, singerHint: String? = null): String {
        if (raw.isNullOrBlank()) return ""
        val clean = cleanHtml(raw)
        val book = Regex("《([^》]+)》").find(clean)?.groupValues?.get(1)
        val core = if (book != null) {
            book
        } else {
            val parts = dashParts(clean)
            if (parts.size >= 2) parts[pickTitlePartIndex(parts, singerHint)] else clean
        }
        var s = core
            .substringBefore('_')
            .replace(PAREN_BLOCK, " ")
        val sh = singerHint?.trim().orEmpty()
        if (sh.isNotEmpty() && s.contains(sh, ignoreCase = true)) {
            // 仅当移除后还剩至少两个字时才移除，避免歌名本身与歌手名同字（如《演员》薛之谦）被清空
            val rest = s.replace(sh, " ", ignoreCase = true)
            if (norm(rest).isNotEmpty()) s = rest
        }
        s = s.replace(LIVE_WORD, " ")
            .replace(Regex("伴奏|纯音乐|instrumental|karaoke", RegexOption.IGNORE_CASE), " ")
        return s.trim(' ', '-', '—', '–', '_', '·', '|', '，', ',', ':', '：')
    }

    /** 兼容旧名：基础名归一值。 */
    private fun baseNorm(text: String?, singerHint: String? = null): String =
        norm(cleanBaseTitle(text, singerHint))

    private fun extractNeighborSinger(rawTitle: String?, baseN: String): String? {
        if (rawTitle.isNullOrBlank()) return null
        val parts = dashParts(rawTitle)
        if (parts.size < 2) return null
        val ti = parts.indexOfFirst { p -> norm(cleanBaseTitle(p, null)) == baseN }.takeIf { it >= 0 }
            ?: pickTitlePartIndex(parts, null)
        for (idx in listOf(ti - 1, ti + 1)) {
            if (idx !in parts.indices) continue
            val rawPart = parts[idx]
            val cand = rawPart.substringBefore('_').substringBefore('（').substringBefore('(')
                .replace(Regex("原版.*$|高质量.*$|伴奏.*$"), "")
                .trim(' ', '-', '·', '，', ',')
            if (isPlausibleSinger(cand, baseN)) return cand
        }
        return null
    }

    private fun isPlausibleSinger(singer: String?, baseN: String): Boolean {
        if (singer.isNullOrBlank()) return false
        val s = singer.trim()
        if (s.length !in 1..24) return false
        if (s.contains("伴奏") || s.contains("原版") || s.contains("翻唱") || s.contains("纯音乐")) return false
        val sn = norm(s)
        if (sn.isEmpty() || sn == baseN || sn == baseN + "live") return false
        return true
    }

    /** 艺人匹配：按分隔符拆成单个艺人后做归一全等；不做子串匹配，避免“王少杰”匹配“王峰”。 */
    fun strictSingerMatch(candidateSinger: String?, targetSinger: String?): Boolean {
        if (targetSinger.isNullOrBlank()) return true
        if (candidateSinger.isNullOrBlank()) return false
        val ca = candidateSinger.split(SPLIT_ARTIST).map { SongMatch.canonicalSinger(it) }.filter { it.isNotEmpty() }.toSet()
        val cb = targetSinger.split(SPLIT_ARTIST).map { SongMatch.canonicalSinger(it) }.filter { it.isNotEmpty() }.toSet()
        if (ca.isNotEmpty() && cb.isNotEmpty()) return ca.any { it in cb }
        return SongMatch.canonicalSinger(candidateSinger) == SongMatch.canonicalSinger(targetSinger)
    }

    /**
     * 伴奏已选定后，歌词查询的版本词必须服从「伴奏自身版本」而非点歌条目版本：
     *  - 伴奏本身是 Live/现场/节目版：用 Live（或其实际节目名）查 Live 词；
     *  - 伴奏是录音棚/普通卡拉OK版（即使点歌条目是 Live）：去掉点歌条目的 Live/节目名，按纯歌名查录音棚词。
     * 返回 Pair(查词标题参数, albumHint 参数)。
     */
    fun accompanimentQueryText(target: Song, hint: Song?): Pair<String, String> {
        val baseName = cleanBaseTitle(target.name).ifBlank { target.name }
        val srcTitle = hint?.extra?.get("srcTitle").orEmpty()
        val accText = listOf(srcTitle, hint?.name.orEmpty(), hint?.album.orEmpty())
            .filter { it.isNotBlank() }.joinToString(" ")
        val accLive = VersionMatch.isLive(accText)
        val accProgram = VersionMatch.firstProgramTag(accText)
        val hintAlbum = hint?.album.orEmpty()
        return if (accLive) {
            val title = if (!accProgram.isNullOrBlank()) "$baseName ($accProgram)" else "$baseName (Live)"
            val albumOut = hintAlbum.ifBlank { if (!target.album.isNullOrBlank()) target.album else "" }
            Pair(title, albumOut)
        } else {
            val plainTargetAlbum = target.album.takeIf {
                it.isNotBlank() && !VersionMatch.isLive(it) && VersionMatch.programTags(it).isEmpty()
            }.orEmpty()
            Pair(baseName, hintAlbum.ifBlank { plainTargetAlbum })
        }
    }

    fun buildContext(
        song: Song,
        hint: Song?,
        trackSourceId: String,
        audioDurationMs: Long
    ): TrackLyricContext {
        val songBase = cleanBaseTitle(song.name, song.singer)
        val hintTitle = hint?.name.orEmpty()
        val baseTitle = songBase.ifBlank { cleanBaseTitle(hintTitle, hint?.singer) }
        val baseN = norm(baseTitle)

        val songSingerOk = isPlausibleSinger(song.singer, baseN)
        val neighborSinger = extractNeighborSinger(hintTitle, baseN)
        val hintSingerOk = isPlausibleSinger(hint?.singer, baseN)
        val originKnown = song.extra.containsKey("origin") && song.extra["origin"].isNullOrBlank().not()

        val singer = when {
            song.sourceId == "netease" && songSingerOk -> song.singer.trim()
            neighborSinger != null -> neighborSinger
            songSingerOk && (song.sourceId != "fivesing" || originKnown) -> song.singer.trim()
            hintSingerOk -> hint!!.singer.trim()
            songSingerOk -> song.singer.trim()
            else -> ""
        }

        val versionText = "${song.name} ${song.album} $hintTitle ${hint?.album.orEmpty()}".trim()
        val effSinger = SongMatch.resolveEffectiveSinger(singer, versionText)
        val wantLive = if (trackSourceId == "fivesing" && hintTitle.isNotBlank() && song.album.isBlank()) {
            VersionMatch.isLive(hintTitle) || VersionMatch.isLive("$hintTitle ${hint?.album.orEmpty()}")
        } else {
            VersionMatch.isLive(versionText)
        }
        return TrackLyricContext(
            baseTitle = baseTitle,
            singer = effSinger,
            wantLive = wantLive,
            audioDurationMs = audioDurationMs,
            targetName = song.name,
            versionText = versionText
        )
    }

    fun strictMatches(c: Song, ctx: TrackLyricContext): Boolean {
        if (c.name.isBlank() || hasInstrumentalTag(c.name)) return false
        val cb = baseNorm(c.name, c.singer)
        if (cb.isEmpty() || cb != norm(ctx.baseTitle)) return false
        if (ctx.singer.isNotBlank() && !strictSingerMatch(c.singer, ctx.singer)) return false
        return true
    }

    private fun hasUnknownParenTag(name: String): Boolean {
        val ms = Regex("[（(]([^)）]+)[)）]").findAll(name).map { it.groupValues[1].trim().lowercase() }.toList()
        for (m in ms) {
            if (ALLOWED_PAREN.none { m.contains(it) } && VersionMatch.programTags(m).isEmpty() && !m.contains("期")) return true
        }
        return false
    }

    fun scoreCandidate(c: Song, ctx: TrackLyricContext, preferredId: String? = null): Int {
        var sc = 10
        val cLive = VersionMatch.isLive("${c.name} ${c.album}")
        sc += if (cLive == ctx.wantLive) 30 else -30
        val verText = ctx.versionText.ifBlank { "${ctx.targetName}" }
        val tp = VersionMatch.programTags(verText)
        val cp = VersionMatch.programTags("${c.name} ${c.album}")
        if (tp.isNotEmpty()) {
            sc += if (cp.any { it in tp }) 55 else -40
        }
        sc += VersionMatch.editionScore(verText, "${c.name} ${c.album}")
        val ref = ctx.audioDurationMs
        if (ref > 0L && c.durationMs > 0L) {
            val diff = abs(c.durationMs - ref)
            sc += when {
                diff <= 6_000L -> 25
                diff <= 15_000L -> 10
                diff > 45_000L -> -25
                else -> 0
            }
        }
        if (hasUnknownParenTag(c.name)) sc -= 25
        if (FAN_WORDS.any { c.name.contains(it) || c.singer.contains(it) }) sc -= 4
        if (preferredId != null && c.id == preferredId) sc += 12
        return sc
    }

    private fun cleanUsable(l: Lyric?, targetName: String, singer: String): List<LyricLine>? {
        if (l == null || l.isEmpty) return null
        val cl = l.lines.asSequence()
            .filter { it.timeMs >= 0L }
            .distinctBy { it.timeMs to it.text }
            .sortedBy { it.timeMs }
            .toList()
        val cleaned = LrcParser.cleanForSong(cl, targetName, singer)
        return cleaned.takeIf { it.isNotEmpty() }
    }

    /** 旧接口保留：严格同名+歌手匹配后拉取，拉不到再走 LRCLIB。 */
    fun lyric(song: Song): Lyric? = runCatching {
        val ctx = TrackLyricContext(
            baseTitle = cleanBaseTitle(song.name, song.singer),
            singer = song.singer,
            wantLive = isLiveTitle(song.name),
            audioDurationMs = song.durationMs,
            targetName = song.name
        )
        lyricFromNetease(
            ctx, SourceManager.get("netease"),
            preferredId = song.id.takeIf { song.sourceId == "netease" },
            extraSeed = song.takeIf { it.sourceId == "netease" }
        )?.lyric
            ?: runCatching { LrclibSource.lyric(song) }.getOrNull()?.let { l ->
                cleanUsable(l, ctx.targetName, ctx.singer)?.let { Lyric(it) }
            }
    }.getOrNull()

    /**
     * 按实际在播音轨匹配同版人唱歌词（只读网络在后台线程执行；最多尝试前 4 个候选，失败快速收敛）。
     */
    /** 三路并行预取用搜索词：歌手 + 基础歌名（与 lyricFromNetease 首个查询完全一致，提前拉候选不串版）。 */
    fun presearchQuery(song: Song, hint: Song?, trackSourceId: String): String {
        val ctx = buildContext(song, hint, trackSourceId, 0L)
        return listOf(ctx.singer, ctx.baseTitle).filter { it.isNotBlank() }.joinToString(" ")
    }

    fun lyricForTrack(
        song: Song,
        hint: Song?,
        trackSourceId: String,
        audioDurationMs: Long,
        neSource: MusicSource = SourceManager.get("netease"),
        tryLrclib: Boolean = neSource is NeteaseSource,
        preSearched: List<Song>? = null
    ): MatchedLyric? = runCatching {
        val ctx = buildContext(song, hint, trackSourceId, audioDurationMs)
        if (ctx.baseTitle.isBlank()) return@runCatching null
        DiagLog.i(
            "LYRIC_MATCH_START",
            "base=${ctx.baseTitle} singer=${ctx.singer} wantLive=${ctx.wantLive} refDurMs=${ctx.audioDurationMs} hintTitle=${hintTitleLog(hint)}"
        )
        lyricFromNetease(
            ctx, neSource,
            preferredId = if (song.sourceId == "netease") song.id else null,
            extraSeed = song.takeIf { it.sourceId == "netease" },
            preSearched = preSearched
        )
            ?: run {
                if (!tryLrclib) return@run null
                val cleanSong = song.copy(name = ctx.baseTitle, singer = ctx.singer.ifBlank { song.singer })
                val l = runCatching { LrclibSource.lyric(cleanSong) }.getOrNull()
                val cl = cleanUsable(l, ctx.targetName, ctx.singer)
                if (cl != null) MatchedLyric(Lyric(cl), "lrclib") else null
            }
    }.getOrNull()

    private fun hintTitleLog(h: Song?): String = h?.name.orEmpty().take(50)

    private fun lyricFromNetease(
        ctx: TrackLyricContext,
        ne: MusicSource,
        preferredId: String?,
        extraSeed: Song? = null,
        preSearched: List<Song>? = null
    ): MatchedLyric? {
        val found = LinkedHashMap<String, Song>()
        val q1 = listOf(ctx.singer, ctx.baseTitle).filter { it.isNotBlank() }.joinToString(" ")
        // preSearched 仅替代同一条 q1 查询结果，后续 strictMatches/版本池/打分规则完全不变
        val r1 = preSearched ?: runCatching { ne.search(q1, 20) }.getOrNull().orEmpty()
        r1.filter { strictMatches(it, ctx) }.forEach { found[it.id] = it }
        if (found.size < 3) {
            val r2 = runCatching { ne.search(ctx.baseTitle, 15) }.getOrNull().orEmpty()
            r2.filter { strictMatches(it, ctx) }.forEach { if (!found.containsKey(it.id)) found[it.id] = it }
        }
        if (extraSeed != null && strictMatches(extraSeed, ctx) && !found.containsKey(extraSeed.id)) {
            found[extraSeed.id] = extraSeed
        }
        val strict = ArrayList(found.values)

        // 版本池收敛：非 Live 目标优先只保留非 Live；Live 目标优先只保留 Live（有同版本池时不跨版本凑合）
        val sameLivePool = strict.filter { VersionMatch.isLive("${it.name} ${it.album}") == ctx.wantLive }
        val pool = (if (sameLivePool.isNotEmpty()) sameLivePool else strict)
            .sortedWith(
                compareByDescending<Song> { scoreCandidate(it, ctx, preferredId) }
                    .thenBy { c -> if (ctx.audioDurationMs > 0L && c.durationMs > 0L) abs(c.durationMs - ctx.audioDurationMs) else 0L }
            )
        DiagLog.i("LYRIC_POOL", "strict=${strict.size} afterLive=${pool.size} top=" +
            pool.take(4).joinToString(",") { "${it.id}:${it.name}:${it.durationMs}" })
        for (cand in pool.take(4)) {
            val l = runCatching { ne.lyric(cand) }.getOrNull()
            val cl = cleanUsable(l, ctx.targetName, ctx.singer)
            if (!cl.isNullOrEmpty()) {
                DiagLog.i("LYRIC_PICKED", "id=${cand.id} name=${cand.name} dur=${cand.durationMs} firstMs=${cl.first().timeMs} lines=${cl.size}")
                return MatchedLyric(Lyric(cl), cand.id)
            }
            DiagLog.w("LYRIC_CAND_SKIP", "id=${cand.id} LRC为空或清洗后无有效演唱行")
        }
        return null
    }

    /** 旧入口兼容（测试直接调用）：严格歌名 + 歌手匹配。 */
    internal fun matches(c: Song, s: Song): Boolean {
        val ctx = TrackLyricContext(
            baseTitle = cleanBaseTitle(s.name, s.singer),
            singer = s.singer,
            wantLive = isLiveTitle(s.name),
            audioDurationMs = s.durationMs,
            targetName = s.name
        )
        return strictMatches(c, ctx)
    }
}
