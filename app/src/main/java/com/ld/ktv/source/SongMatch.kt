package com.ld.ktv.source

import com.ld.ktv.data.Song
import java.text.Normalizer

/**
 * 歌曲标识、歌手别名与匹配工具。
 * 注意：5sing 伴奏打分不走 legacy candidateMatches/accompanimentScore，统一走
 * [fivesingAccompanimentScore]（只读伴奏标题，不读上传者或 originSinger）。
 */
object SongMatch {

    private val VERSION_TAIL = Regex("[（(][^)）]*[)）]")
    private val PUNCT = Regex("[\\s\\p{Z}\\u00A0\\u3000\\p{Punct}·・•_《》〈〉「」『』【】、，。！？；：|｜]+")
    private val SPLIT_ARTIST = Regex("[/、,&，＆和\\s|]+")
    private val INSTRUMENTAL = listOf(
        "伴奏", "伴奏版", "纯音乐", "karaoke", "instrumental", "inst", "伴奏带", "伴奏音乐"
    )

    fun normName(text: String?): String {
        if (text.isNullOrBlank()) return ""
        var t = Normalizer.normalize(text, Normalizer.Form.NFD)
        t = VERSION_TAIL.replace(t, "")
        t = PUNCT.replace(t, "")
        return t.lowercase()
    }

    /** 别名表键必须是归一化后的形式（normSinger 会去掉点号）。 */
    private val ALIAS_CANON: Map<String, String> = linkedMapOf(
        "gem邓紫棋" to "邓紫棋",
        "gem" to "邓紫棋",
        "邓紫棋" to "邓紫棋",
        "jaychou" to "周杰伦",
        "周杰伦" to "周杰伦",
        "jjlin" to "林俊杰",
        "林俊杰" to "林俊杰",
        "gracekinstler" to "gracekinstler",
        "格瑞丝金斯勒" to "gracekinstler",
        "格瑞斯金斯勒" to "gracekinstler",
        "格蕾丝金斯勒" to "gracekinstler",
        "格瑞丝金斯特勒" to "gracekinstler",
        "格瑞丝" to "gracekinstler",
        "格瑞斯" to "gracekinstler"
    )

    private fun normSinger(text: String?): String {
        if (text.isNullOrBlank()) return ""
        val t = Normalizer.normalize(text, Normalizer.Form.NFD)
        return PUNCT.replace(t, "").lowercase()
    }

    fun canonicalSinger(raw: String?): String {
        val n = normSinger(raw)
        if (n.isEmpty()) return ""
        ALIAS_CANON[n]?.let { return it }
        for ((alias, canon) in ALIAS_CANON) {
            if (n.contains(alias)) return canon
        }
        return n
    }

    /** 搜索词用归一化：去 HTML 标签、压缩连续空白、去书名号，保留英文词间空格以免丢失召回。 */
    fun normalizedSearchTitle(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.replace(Regex("<[^>]+>"), "")
            .replace('《', ' ').replace('》', ' ')
            .replace(Regex("[\\s\\u00A0\\u3000]+"), " ")
            .trim()
    }

    /**
     * 上下文消歧后的演唱歌手：
     * 《歌手2025》里 Grace Kinstler 的中文昵称常被写成「格格」，但歌手库「格格」另有一位蒙古歌手（火苗），
     * 因此只在带《歌手2025》上下文（或上下文明确含 Grace/格瑞丝）时把「格格」映射为 Grace Kinstler，平时绝不全局替换。
     */
    fun resolveEffectiveSinger(raw: String?, contextText: String = ""): String {
        val r = raw?.trim().orEmpty()
        if (r == "格格" && isGraceSingerContext(contextText)) return "Grace Kinstler"
        return r
    }

    private fun isGraceSingerContext(contextText: String): Boolean {
        if (contextText.isBlank()) return false
        return contextText.contains("歌手2025") || contextText.contains("歌手·2025") ||
            textMentionsSingerDirect(contextText, "Grace Kinstler")
    }

    private fun textMentionsSingerDirect(text: String, targetSinger: String): Boolean {
        val nt = normSinger(text)
        val t = canonicalSinger(targetSinger)
        return nt.contains(t) || ALIAS_CANON.any { (alias, canon) -> canon == t && nt.contains(alias) }
    }

    /** 搜索词里的歌手：中文别名/已知英文别名用 canonical，多词拉丁歌手保留词间空格避免粘词丢召回。 */
    fun searchSingerTerm(raw: String?, contextText: String = ""): String {
        val eff = resolveEffectiveSinger(raw, contextText)
        if (eff.isBlank()) return ""
        // 多歌手（张韶涵、肖战 / 张韶涵和肖战）拆开后用空格连接各自规范名，避免拼成「张韶涵肖战」连词导致搜索丢召回
        val parts = eff.split(Regex("""[/、,&，＆和|]+""")).map { canonicalSinger(it.trim()) }.filter { it.isNotEmpty() }
        if (parts.size >= 2) return parts.joinToString(" ")
        val c = canonicalSinger(eff)
        if (c.any { it in '一'..'鿿' }) return c
        val cleanRaw = eff.trim().replace(Regex("[\\s\\u00A0　]+"), " ")
        return if (cleanRaw.contains(' ')) cleanRaw else c
    }

    /** 伴奏、MV、歌词统一缓存身份：只由归一化歌手 + 归一化歌名组成。 */
    fun cacheIdentity(song: Song): String = cacheIdentity(song.singer, song.name)

    fun cacheIdentity(singer: String?, name: String?): String =
        "${canonicalSinger(singer)}|${normName(name)}"

    fun sameName(a: String?, b: String?): Boolean {
        val na = normName(a)
        val nb = normName(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        val short = if (na.length <= nb.length) na else nb
        val long = if (na.length <= nb.length) nb else na
        return short.length >= 2 && long.contains(short)
    }

    fun sameSinger(a: String?, b: String?): Boolean = artistMatches(a, b)

    /** 先按对唱分隔符切分原始串再归一化，避免斜杠被标点清洗吞掉。 */
    fun artistMatches(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        val ca = canonicalSinger(a)
        val cb = canonicalSinger(b)
        if (ca.isNotEmpty() && cb.isNotEmpty() &&
            (ca == cb || (ca.length >= 2 && cb.length >= 2 && (ca.contains(cb) || cb.contains(ca))))
        ) return true
        val aa = SPLIT_ARTIST.split(a).map { canonicalSinger(it) }.filter { it.isNotEmpty() }
        val bb = SPLIT_ARTIST.split(b).map { canonicalSinger(it) }.filter { it.isNotEmpty() }
        return aa.any { x -> bb.any { y -> x == y || (x.length >= 2 && y.length >= 2 && (x.contains(y) || y.contains(x))) } }
    }

    /** 目标歌手（含对唱双人）的每一位歌手名都在文本中出现才算覆盖。 */
    fun allSingersMentioned(text: String?, targetSinger: String?, contextText: String = ""): Boolean {
        if (text.isNullOrBlank() || targetSinger.isNullOrBlank()) return false
        val eff = resolveEffectiveSinger(targetSinger, contextText)
        val tokens = eff.split(Regex("""[/、,&，＆和|]+""")).map { it.trim() }.filter { canonicalSinger(it).length >= 2 || it.length >= 2 }
        if (tokens.isEmpty()) return textMentionsSinger(text, eff, contextText)
        return tokens.all { textMentionsSinger(text, it, contextText) }
    }

    /** 在长文本（标题/简介/标签/签名）中查找目标歌手或其已知别名，不比较整段相似度；contextText 仅用于「歌手2025=格格」等上下文消歧。 */
    fun textMentionsSinger(text: String?, targetSinger: String?, contextText: String = ""): Boolean {
        if (text.isNullOrBlank() || targetSinger.isNullOrBlank()) return false
        val eff = resolveEffectiveSinger(targetSinger, contextText)
        val targets = eff.split(Regex("""[/、,&，＆|]+""")).map { canonicalSinger(it) }.filter { it.isNotEmpty() }
        if (targets.isEmpty()) return false
        val nt = normSinger(text)
        val ctxGrace = isGraceSingerContext("$contextText $text")
        for (t in targets) {
            if (nt.contains(t)) return true
            if (ALIAS_CANON.any { (alias, canon) -> canon == t && nt.contains(alias) }) return true
            if (t == "gracekinstler" && ctxGrace && nt.contains("格格")) return true
        }
        return false
    }

    /** MV 歌手相似度：别名/子串优先，短 UP 名再做有界编辑距离（上限 24 字符）。 */
    fun artistSimilarity(candidate: String?, targetSinger: String?): Float {
        if (candidate.isNullOrBlank() || targetSinger.isNullOrBlank()) return 0f
        if (textMentionsSinger(candidate, targetSinger) || artistMatches(candidate, targetSinger)) return 1f
        val ca = normSinger(candidate)
        val cb = normSinger(canonicalSinger(targetSinger))
        if (ca.isEmpty() || cb.isEmpty() || ca.length > 24 || cb.length > 24) return 0f
        val d = levenshtein(ca, cb)
        return 1f - d.toFloat() / maxOf(ca.length, cb.length).coerceAtLeast(1)
    }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + (if (a[i - 1] == b[j - 1]) 0 else 1))
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.length]
    }

    fun isInstrumental(name: String?): Boolean {
        val n = name?.lowercase().orEmpty()
        return INSTRUMENTAL.any { n.contains(it) }
    }

    /**
     * 5sing 伴奏专用标题打分（与 MV、与上传者/originSinger 完全分开）：
     * 标题含完整歌名 +50；含目标歌手 +30；含伴奏/instrumental +20；
     * 含原唱/翻唱/完整版带人声 -40；阈值 >=30 由调用方判断。
     */
    const val FIVESING_PASS_SCORE = 30

    /**
     * 伴奏钢琴版剔除：标题中出现「钢琴」或英文「piano」（如「歌名 歌手(钢琴版)」「(钢琴版) 伴奏」「Piano Ver.」）直接排除。
     * 若「钢琴/piano」只是目标歌名自身的一部分（如歌曲《钢琴家》《Piano》），去掉歌名后不残留该词则不误杀。
     */
    fun isPianoVersion(title: String?, targetName: String?): Boolean {
        if (title.isNullOrBlank()) return false
        var rest = title.replace(Regex("<[^>]+>"), "").lowercase()
        if (!targetName.isNullOrBlank() && targetName.isNotBlank()) {
            rest = rest.replace(targetName.trim().lowercase(), " ")
            val targetCompact = PUNCT.replace(targetName.lowercase(), "")
            if (targetCompact.isNotEmpty()) {
                rest = PUNCT.replace(rest, " ").replace(targetCompact, " ")
            }
        }
        return rest.contains("钢琴") || rest.contains("piano")
    }

    fun fivesingAccompanimentScore(title: String?, targetName: String?, targetSinger: String?): Int {
        if (title.isNullOrBlank() || targetName.isNullOrBlank()) return Int.MIN_VALUE
        val clean = title.replace(Regex("<[^>]+>"), "").trim()
        if (isPianoVersion(clean, targetName)) return Int.MIN_VALUE
        val lower = clean.lowercase()
        val nameRaw = targetName.trim()
        val normTarget = normName(targetName)
        val nameHit = clean.contains(nameRaw, ignoreCase = true) ||
            (normTarget.isNotEmpty() && normName(clean).contains(normTarget))
        if (!nameHit) return Int.MIN_VALUE
        var score = 0
        if (nameHit) score += 50
        if (textMentionsSinger(clean, targetSinger)) score += 30
        if (lower.contains("伴奏") || lower.contains("instrumental")) score += 20
        if (lower.contains("原唱") || lower.contains("翻唱") || lower.contains("完整版带人声")) score -= 40
        return score
    }

    /**
     * 5sing 伴奏栏严选（2.2.20）：
     *  - 歌名核心必须与软件显示歌名完全一致（如《摘》绝不匹配《摘石榴》《摘下满天星》）；
     *  - 歌手必须与软件显示歌手一致：优先核对 originSinger（原唱歌手字段），被屏蔽/广告引流字样污染时才退回标题核对；
     *  - 达标基础上「原版伴奏」关键字额外 +100 分，保证原版伴奏永远排在普通伴奏前。
     */
    fun fivesingExactAccompanimentScore(title: String?, originSinger: String?, targetName: String?, targetSinger: String?): Int {
        if (title.isNullOrBlank() || targetName.isNullOrBlank()) return Int.MIN_VALUE
        val clean = title.replace(Regex("<[^>]+>"), "").replace("&amp;", "&").trim()
        if (isPianoVersion(clean, targetName)) return Int.MIN_VALUE
        if (!AccompanimentTitle.coreTitleMatches(clean, targetName, targetSinger.orEmpty())) return Int.MIN_VALUE

        // 5sing 条目格式为「歌名+歌手」（与 K 歌软件显示一致）：优先认标题里的歌手，不看可能填错的 originSinger
        val titleHasSinger = targetSinger.isNullOrBlank() || textMentionsSinger(clean, targetSinger)
        val os = originSinger.orEmpty().replace(Regex("<[^>]+>"), "").trim()
        val osBlankOrMasked = os.isBlank() || os.contains("*")
        val osBaitOrAd = os.contains("听伴奏") || os.contains("点进来") ||
            AccompanimentAdFilter.isAdText(os) || AccompanimentAdFilter.isAdAuthor(os)
        if (!titleHasSinger) {
            // 标题只有歌名没带歌手时：仅当 originSinger 空白/打码无法核对才作为低分兜底保留；
            // originSinger 明确是其他歌手或广告引流字样的一律拒绝
            if (osBaitOrAd) return Int.MIN_VALUE
            if (!osBlankOrMasked && !textMentionsSinger(os, targetSinger)) return Int.MIN_VALUE
        }

        var score = 50
        if (titleHasSinger) score += 50
        when {
            clean.contains("原版伴奏") -> score += 100
            clean.contains("高音质") || clean.contains("高品质") -> score += 80
        }
        if (clean.contains("伴奏") || clean.contains("instrumental", ignoreCase = true)) score += 10
        val lower = clean.lowercase()
        if (lower.contains("原唱")) score -= 40
        if (lower.contains("翻唱")) score -= 40
        return score
    }

    /**
     * 同分候选的稳定次级排序键（不改 50/30/20/-40 分值公式）：
     * 优先原版纯伴奏，避开与目标歌名本身无关的“男声版/女版/DJ/升降调/和声”等二次改编标签。
     */
    fun fivesingTiePenalty(title: String?, targetName: String?): Int {
        val t = title.orEmpty().lowercase()
        val targetLower = targetName.orEmpty().lowercase()
        val modifiers = listOf("男声版", "女声版", "男版", "女版", "dj", "变速", "升调", "降调", "remix", "和声", "粤语版", "烟嗓")
        var penalty = 0
        for (m in modifiers) {
            if (t.contains(m) && !targetLower.contains(m)) penalty += 2
        }
        if (!t.contains("原版")) penalty += 1
        return penalty
    }

    // ---------- 网易云伴奏严筛规则（无独立伴奏栏，必须防翻唱/串名/钢琴/变速/导唱混入） ----------

    const val NETEASE_ACCOMP_PASS_SCORE = 50
    private val ACCOMP_REMOVE_WORDS = listOf("原版伴奏", "纯伴奏", "伴奏版", "伴奏", "instrumental", "karaoke")
    private val ACCOMP_BAN_CN = listOf("导唱", "伴唱", "带唱", "变速", "加快", "慢速", "现场")
    private val ACCOMP_BAN_RE = listOf(Regex("\\bdj\\b"), Regex("\\blive\\b"), Regex("\\bremix\\b"))

    /**
     * 网易云伴奏候选打分；不达标返回 Int.MIN_VALUE。
     * 硬过滤：非钢琴（含专辑名）、精确歌名（剥掉括号与伴奏后缀后须与目标歌名相等，杜绝「江南」配到「死在江南烟雨中」）、
     * 明确伴奏标记（标题含伴奏/instrumental，或专辑含伴奏且歌手命中原唱）、无导唱/变速/DJ/Live、时长相近（差≤18s）。
     * 排序分：歌手命中原唱 +40 优先；原版 +8；时长差越小同分越优先。
     */
    fun neteaseAccompanimentScore(
        title: String?,
        albumName: String?,
        artistNames: String?,
        durationMs: Long,
        targetName: String?,
        targetSinger: String?,
        targetDurationMs: Long,
        targetVersionText: String = ""
    ): Int {
        if (title.isNullOrBlank() || targetName.isNullOrBlank()) return Int.MIN_VALUE
        val cleanTitle = title.replace(Regex("<[^>]+>"), "").trim()
        val lowerTitle = cleanTitle.lowercase()
        val lowerAlb = albumName.orEmpty().lowercase()
        if (isPianoVersion(cleanTitle, targetName) || isPianoVersion(albumName, targetName)) return Int.MIN_VALUE
        val targetIsLive = VersionMatch.isLive(targetVersionText)
        // Live 目标允许标题带 Live/现场的现场伴奏，但仍禁导唱/变速；非 Live 目标维持原禁词
        val banCn = if (targetIsLive) ACCOMP_BAN_CN - setOf("现场") else ACCOMP_BAN_CN
        if (banCn.any { lowerTitle.contains(it) } ||
            Regex("\\b(dj|remix)\\b").containsMatchIn(lowerTitle) ||
            (!targetIsLive && ACCOMP_BAN_RE.any { it.containsMatchIn(lowerTitle) })
        ) {
            return Int.MIN_VALUE
        }
        val verCtx = targetVersionText.ifBlank { targetName.orEmpty() }
        val tp = VersionMatch.programTags(verCtx)
        val cp = VersionMatch.programTags("$cleanTitle $albumName")
        if (tp.isNotEmpty() && cp.isNotEmpty() && cp.none { it in tp }) return Int.MIN_VALUE
        val singerHit = !artistNames.isNullOrBlank() &&
            (textMentionsSinger(artistNames, targetSinger, verCtx) || artistMatches(artistNames, targetSinger))
        val titleHasBz = lowerTitle.contains("伴奏") || lowerTitle.contains("instrumental")
        val albumHasBz = lowerAlb.contains("伴奏") || lowerAlb.contains("instrumental")
        if (!titleHasBz && !(albumHasBz && singerHit)) return Int.MIN_VALUE

        var coreRaw = cleanTitle.replace(Regex("[（(【\\[][^)）】\\]]*[)）】\\]]"), " ").lowercase()
        repeat(2) {
            for (w in ACCOMP_REMOVE_WORDS) coreRaw = coreRaw.replace(w, " ")
        }
        if (normName(coreRaw) != normName(targetName) || normName(coreRaw).isEmpty()) return Int.MIN_VALUE

        val durDiff = if (durationMs > 0L && targetDurationMs > 0L) kotlin.math.abs(durationMs - targetDurationMs) else 0L
        if (durDiff > 18_000L) return Int.MIN_VALUE

        var score = NETEASE_ACCOMP_PASS_SCORE
        if (singerHit) score += 40
        if (albumHasBz) score += 10
        if (titleHasBz) score += 5
        if (lowerTitle.contains("原版")) score += 8
        if (tp.isNotEmpty() && cp.any { it in tp }) score += 20
        if (targetIsLive && (lowerTitle.contains("live") || lowerTitle.contains("现场"))) score += 12
        if (lowerTitle.contains("翻唱") && !singerHit) score -= 15
        if (durationMs > 0L && targetDurationMs > 0L) {
            score += when {
                durDiff <= 5_000L -> 15
                durDiff <= 10_000L -> 8
                else -> 3
            }
            score -= (durDiff / 1_000L).toInt() // 同档内每秒微差，保证时长更接近者严格更高分
        }
        return score
    }

    // ---------- 酷狗伴奏严筛规则（只收原唱歌手伴奏、排除钢琴版、防剪辑与变调、防 VIP 无 Cookie 盲选） ----------

    const val KUGOU_ACCOMP_PASS_SCORE = 30
    private val KG_BAN_ACCOMP_CN = listOf("降调", "升调", "变速", "加速", "减速", "现场", "翻唱", "女版", "男版", "烟嗓", "抖音")
    private val KG_BAN_ACCOMP_RE = listOf(Regex("\\bdj\\b"), Regex("\\blive\\b"), Regex("\\bremix\\b"))

    fun kugouAccompanimentScore(
        title: String?,
        songOriginalName: String?,
        singerName: String?,
        durationSec: Long,
        payType: Int,
        hasCookie: Boolean,
        targetName: String?,
        targetSinger: String?,
        targetDurationMs: Long
    ): Int {
        if (title.isNullOrBlank() || targetName.isNullOrBlank()) return Int.MIN_VALUE
        val clean = title.replace(Regex("<[^>]+>"), "").trim()
        val lower = clean.lowercase()
        if (isPianoVersion(clean, targetName)) return Int.MIN_VALUE
        // 非免费曲只在有 Cookie（酷狗VIP登录）时尝试，无 Cookie 绝不选 VIP 伴奏白跑一次付费报错
        if (payType != 0 && !hasCookie) return Int.MIN_VALUE
        if (KG_BAN_ACCOMP_CN.any { lower.contains(it) } || KG_BAN_ACCOMP_RE.any { it.containsMatchIn(lower) }) {
            return Int.MIN_VALUE
        }
        // 酷狗 Accompany=1 会把原唱人声也标成有伴奏，必须要求标题本身明确带「伴奏 / instrumental」
        val titleHasBz = lower.contains("伴奏") || lower.contains("instrumental")
        if (!titleHasBz) return Int.MIN_VALUE

        // 歌手字段必须命中目标歌手（如原唱林俊杰的官方伴奏），不拿翻唱者自制/变调伴奏冒充
        val singerHit = !targetSinger.isNullOrBlank() && !singerName.isNullOrBlank() &&
            (textMentionsSinger(singerName, targetSinger) || artistMatches(singerName, targetSinger))
        if (!targetSinger.isNullOrBlank() && !singerHit) return Int.MIN_VALUE

        // 核心歌名精确匹配：优先用酷狗给的 songname_original（原歌名），杜绝「江南」串到「死在江南烟雨中」
        val origNorm = normName(songOriginalName)
        val coreNorm = if (origNorm.isNotEmpty()) {
            origNorm
        } else {
            var core = clean.replace(Regex("[（(【\\[][^)）】\\]]*[)）】\\]]"), " ")
            for (w in listOf("原版伴奏", "纯伴奏", "伴奏版", "伴奏", "instrumental")) core = core.replace(w, " ")
            normName(core)
        }
        if (coreNorm != normName(targetName)) return Int.MIN_VALUE

        val durMs = if (durationSec > 0L) durationSec * 1_000L else 0L
        if (durMs in 1L until 90_000L) return Int.MIN_VALUE // 小于 90 秒的剪辑片段直接排除
        val diffMs = if (durMs > 0L && targetDurationMs > 0L) kotlin.math.abs(durMs - targetDurationMs) else 0L
        if (durMs > 0L && targetDurationMs > 0L && diffMs > 12_000L) return Int.MIN_VALUE

        var score = KUGOU_ACCOMP_PASS_SCORE + 20 // 达标基础分
        if (singerHit) score += 20
        if (lower.contains("原版")) score += 12
        if (lower.contains("消音")) score -= 6
        if (lower.contains("自制")) score -= 4
        if (payType == 0) score += 4 // 同等条件下优先免费条目，取链更稳
        if (durMs > 0L && targetDurationMs > 0L) score -= (diffMs / 1_000L).toInt()
        return score
    }

    // ---------- 以下旧接口仅保留给非 5sing 调用方编译兼容，不作为 5sing 伴奏门槛 ----------

    private val GUIDE_VOCAL = listOf("伴唱", "导唱", "带唱", "人声", "带小声")

    fun matches(name: String?, singer: String?, targetName: String?, targetSinger: String?): Boolean {
        if (!sameName(name, targetName)) return false
        return sameSinger(singer, targetSinger) || sameSinger(name, targetSinger)
    }

    fun candidateMatches(name: String?, origin: String?, targetName: String?, targetSinger: String?): Boolean {
        if (!sameName(name, targetName)) return false
        val originReal = isRealOrigin(origin.orEmpty(), targetName)
        return if (originReal) sameSinger(origin, targetSinger)
        else sameSinger(origin, targetSinger) || sameSinger(name, targetSinger)
    }

    fun accompanimentScore(name: String?, singer: String?, targetName: String?, targetSinger: String?): Int {
        if (!sameName(name, targetName)) return -1
        if (isPianoVersion(name, targetName)) return -1
        val origin = singer ?: ""
        val originReal = isRealOrigin(origin, targetName)
        val originHit = sameSinger(origin, targetSinger)
        val titleHit = sameSinger(name, targetSinger)
        val matched = if (originReal) originHit else (originHit || titleHit)
        if (!matched) return -1
        var score = 0
        val raw = name?.lowercase().orEmpty()
        if (raw.contains("原版")) score += 2
        if (GUIDE_VOCAL.any { raw.contains(it) }) score -= 1
        return score
    }

    private fun isRealOrigin(origin: String, targetName: String?): Boolean {
        val o = normSinger(origin)
        if (o.isEmpty()) return false
        val tn = normName(targetName)
        return tn.isEmpty() || o != tn
    }
}
