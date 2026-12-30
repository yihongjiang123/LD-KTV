package com.ld.ktv.source

/**
 * LRC 清洗（严格按定稿）：
 * 先剥离行首时间标签和增强 LRC 的 <mm:ss.xx> 逐字标签，再对正文做整行过滤——
 * 正文含 `[`/`]`（含 [] 包裹）或 `【`/`】`、书名号 `《`/`》`（含嵌在句中的）、半角/全角冒号（:/：），或版权标注，整行丢弃；
 * 不做角色前缀剥离后再保留正文（否则“男：歌词”会被错误放行）。
 * 输出按时间升序稳定排序；空行/纯标签行丢弃。
 */
object LrcParser {

    private val TAG = Regex("\\[(\\d{1,3}):(\\d{1,2})(?:[.:,](\\d{1,3}))?]")
    private val OFFSET = Regex("\\[offset:\\s*([-+]?\\d+)]", RegexOption.IGNORE_CASE)
    private val WORD_TAG = Regex("<\\d{1,3}:\\d{1,2}(?:[.:,]\\d{1,3})?>")

    /** 对唱角色前缀：男: / 男： / 女: / 女： 不屏蔽，提取角色后剥离前缀用于干净上屏。 */
    private val ROLE_PREFIX = Regex("""^(男|女)\s*[:：]\s*""")

    private class RoleStrip(val body: String, val role: Char, val leadOffset: Int)

    private val COPYRIGHT_DECL = listOf(
        "未经许可不得翻唱", "未经许可", "未经著作权人许可", "未经许可禁止翻唱",
        "未经授权", "不得翻唱或使用", "歌词仅供学习交流", "仅供试听", "禁止翻唱",
        "版权所有", "版权标注", "侵权必究", "翻唱版权"
    )

    private val CREDIT_PREFIXES = listOf(
        "作词", "作曲", "填词", "编曲", "制作人", "制作", "混音", "录音", "监制",
        "出品", "发行", "版权", "母带", "和声编写", "音乐总监", "词曲", "op", "sp", "原唱", "原唱歌手"
    )
    private val TITLE_ARTIST = Regex("^.+?[-—–][^-—–]*(/|VS)", RegexOption.IGNORE_CASE)
    private val SPACED_DASH_HEADER = Regex("^[^-—–:：]{1,50}\\s+-\\s+[^-—–:：]{1,30}$")
    private val PLACEHOLDER_WORDS = setOf(
        "纯音乐请欣赏", "纯音乐", "音乐请欣赏", "纯伴奏", "instrumental", "musiconly", "karaoke"
    )

    private fun compactText(text: String): String =
        text.lowercase().replace(Regex("[\\s，,。.!！、·~～—_-]+"), "")

    private fun isMusicPlaceholder(text: String): Boolean = compactText(text) in PLACEHOLDER_WORDS

    /** 0~5s 常见的「歌名 - 歌手」带空格连字符头：属于标题署名，不是唱词。 */
    internal fun isEarlySpacedDashHeader(text: String, timeMs: Long): Boolean =
        timeMs <= 5_000L && SPACED_DASH_HEADER.matches(text)
    private val REVIEW_LINES = listOf(
        "锐评", "测评", "测音", "音高", "版本对比", "解析版", "解说", "reaction"
    )

    /** 纯文本/缓存入口同样执行同一清洗规则，防止缓存脏数据绕过滤。 */
    fun cleanLines(raw: String?): List<LyricLine> = parse(raw).lines

    fun parse(raw: String?): Lyric {
        if (raw.isNullOrBlank()) return Lyric.EMPTY
        val bounded = if (raw.length > MAX_RAW_CHARS) raw.take(MAX_RAW_CHARS) else raw
        val normalized = bounded.replace("\r\n", "\n").replace('\r', '\n')
        val offset = OFFSET.find(normalized)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val out = ArrayList<LyricLine>(64)
        val seenAtTime = HashSet<String>(64)

        normalized.lineSequence().take(MAX_RAW_LINES).forEach { rawLine ->
            if (out.size >= MAX_LINES) return@forEach
            val line = rawLine.trim().trim('　')
            if (line.isBlank()) return@forEach
            val matches = TAG.findAll(line).take(8).toList()
            if (matches.isEmpty()) return@forEach

            val afterTags = line.substring(matches.last().range.last + 1)
            // 支持增强 LRC 的 <mm:ss.xx> 逐字标签：剥离出干净正文，同时还原逐字曲线与行尾时间
            val wMatches = WORD_TAG.findAll(afterTags).toList()
            var body = ""
            var role = ' '
            var parsedCurve: LongArray? = null
            var parsedEndMs = -1L
            if (wMatches.isEmpty()) {
                val st = stripRole(afterTags)
                body = st.body
                role = st.role
            }
            if (wMatches.isNotEmpty()) {
                val sb = StringBuilder(afterTags.length)
                val wordPts = ArrayList<Pair<Long, Int>>(wMatches.size + 2)
                var cursor = 0
                var endMarker: Long? = null
                for ((idx, wm) in wMatches.withIndex()) {
                    if (wm.range.first > cursor) sb.append(afterTags, cursor, wm.range.first)
                    val tagInner = wm.value.substring(1, wm.value.length - 1)
                    val mm = tagInner.substringBefore(':').toLongOrNull() ?: 0L
                    val rest = tagInner.substringAfter(':', "0")
                    val ss = rest.substringBefore('.').substringBefore(',').toLongOrNull() ?: 0L
                    val fracStr = when {
                        rest.contains('.') -> rest.substringAfter('.')
                        rest.contains(',') -> rest.substringAfter(',')
                        else -> ""
                    }
                    val fracMs = when (fracStr.length) {
                        0 -> 0L
                        1 -> (fracStr.toLongOrNull() ?: 0L) * 100
                        2 -> (fracStr.toLongOrNull() ?: 0L) * 10
                        else -> (fracStr.take(3).toLongOrNull() ?: 0L)
                    }
                    val wSecRaw = mm * 60_000L + ss * 1_000L + fracMs
                    val wTime = (wSecRaw + offset).coerceAtLeast(0L)
                    val nextStart = if (idx + 1 < wMatches.size) wMatches[idx + 1].range.first else afterTags.length
                    val chunk = afterTags.substring(wm.range.last + 1, nextStart)
                    if (chunk.isEmpty() && idx == wMatches.lastIndex) {
                        endMarker = wTime
                    } else {
                        wordPts.add(wTime to sb.length)
                        sb.append(chunk)
                    }
                    cursor = nextStart
                }
                if (cursor < afterTags.length) sb.append(afterTags, cursor)
                val st = stripRole(sb.toString())
                body = st.body
                role = st.role
                val total = body.length.coerceAtLeast(1)
                if (body.isNotBlank()) {
                    val pts = ArrayList<Pair<Long, Int>>(wordPts.size + 2)
                    for ((wt, csRaw) in wordPts) {
                        val cs = (csRaw - st.leadOffset).coerceIn(0, total)
                        pts.add(wt to (cs * 1_000L / total).toInt().coerceIn(0, 1_000))
                    }
                    val endMs = endMarker ?: ((wordPts.lastOrNull()?.first ?: 0L) + 600L)
                    pts.add(endMs to 1_000)
                    parsedCurve = KugouKrc.packCurve(pts)
                    parsedEndMs = endMs
                }
            }
            if (!isSingable(body)) return@forEach

            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: continue
                val sec = m.groupValues[2].toLongOrNull() ?: continue
                val fracRaw = m.groupValues[3]
                val frac = when {
                    fracRaw.isEmpty() -> 0L
                    fracRaw.length == 1 -> fracRaw.toLong() * 100
                    fracRaw.length == 2 -> fracRaw.toLong() * 10
                    else -> fracRaw.take(3).toLongOrNull() ?: 0L
                }
                val time = (min * 60_000 + sec * 1_000 + frac + offset).coerceAtLeast(0L)
                if (isEarlySpacedDashHeader(body, time)) continue
                val key = "$time\u0000$body"
                if (seenAtTime.add(key) && out.size < MAX_LINES) {
                    val curve = parsedCurve
                    out.add(LyricLine(time, body, if (curve != null) parsedEndMs else -1L, curve, role))
                }
            }
        }
        return if (out.isEmpty()) Lyric.EMPTY else Lyric(out.sortedBy { it.timeMs })
    }

    /** 剥掉开头的男:/男：/女:/女：角色标签（只剥一次），返回正文、角色与角色前缀占掉的字符数（含前导空白）。 */
    private fun stripRole(raw: String): RoleStrip {
        val leadSpaces = raw.takeWhile { it.isWhitespace() || it == '　' }.length
        val afterLead = raw.drop(leadSpaces)
        val m = ROLE_PREFIX.find(afterLead)
        val role = if (m != null) (if (m.groupValues[1] == "男") 'M' else 'F') else ' '
        val consumed = leadSpaces + (m?.value?.length ?: 0)
        val rest = afterLead.drop(m?.value?.length ?: 0).trim()
        return RoleStrip(rest, role, consumed)
    }

    /** 纯函数判定一行清洗后的正文是否保留（供 5sing/网易云/缓存共用）。 */
    fun isSingable(text: String): Boolean {
        // 男:/女: 前缀放行；剥掉前缀后再检查正文其余冒号/符号规则
        val body = ROLE_PREFIX.replace(text.trimStart(), "").trim()
        if (body.isBlank()) return false
        if (isMusicPlaceholder(body)) return false
        if (body.contains('《') || body.contains('》')) return false
        if (body.contains(':') || body.contains('：')) return false
        if (body.contains('[') || body.contains(']') ||
            body.contains("[]") || body.contains('【') || body.contains('】')
        ) return false
        if (COPYRIGHT_DECL.any { body.contains(it) }) return false
        val lower = body.lowercase()
        if (REVIEW_LINES.any { lower.contains(it) }) return false
        if (CREDIT_PREFIXES.any { p -> body.startsWith("$p ", ignoreCase = true) }) return false
        if (TITLE_ARTIST.containsMatchIn(body)) return false
        return true
    }

    /**
     * 针对目标歌曲再清一遍标题署名行（含无空格的「歌名-歌手」、单侧匹配歌名或歌手行的标题格式）。
     * 保持定稿清洗规则与 isSingable 不变，只剔除明确由歌名+歌手拼成的非唱词行。
     */
    fun cleanForSong(lines: List<LyricLine>, songName: String?, singer: String?): List<LyricLine> {
        val nameNorm = SongMatch.normName(songName)
        val singerNorm = SongMatch.normName(singer)
        return lines.filter { line ->
            if (!isSingable(line.text) || line.timeMs < 0L) return@filter false
            val parts = line.text.split(Regex("\\s*[-—–]\\s*")).map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.size == 2) {
                val l = SongMatch.normName(parts[0])
                val r = SongMatch.normName(parts[1])
                fun isSinger(norm: String): Boolean =
                    norm.isNotEmpty() && singerNorm.isNotEmpty() &&
                        (norm.contains(singerNorm) || singerNorm.contains(norm))
                val stripBr = { t: String -> SongMatch.normName(t.replace(Regex("""[（(【\[][^)）】\]]*[)）】\]]"""), " ")) }
                val lCore = stripBr(parts[0])
                val rCore = stripBr(parts[1])
                val leftIsTitle = nameNorm.isNotEmpty() && (l == nameNorm || lCore == nameNorm)
                val rightIsTitle = nameNorm.isNotEmpty() && (r == nameNorm || rCore == nameNorm)
                if ((leftIsTitle && isSinger(r)) || (rightIsTitle && isSinger(l))) return@filter false
            }
            // 无分隔符的标题+歌手拼接署名（如「月亮之上张杰」），且时间在前 20 秒：与歌名全等绝不误杀正常首句
            if (line.timeMs < 20_000L && singerNorm.isNotEmpty() && nameNorm.isNotEmpty()) {
                val fullNorm = SongMatch.normName(line.text)
                if (fullNorm == nameNorm + singerNorm || fullNorm == singerNorm + nameNorm) return@filter false
            }
            // 主题曲/OST 片头无冒号署名残留（如「主题歌音乐专辑工作团队」），前 20 秒出现整行丢弃
            if (line.timeMs < 20_000L && line.text.contains("音乐专辑") && line.text.contains("工作团队")) return@filter false
            true
        }
    }

    /**
     * 播放端验收用完整性判定（不改变 parse/cleanForSong 契约）：
     * 杜绝把「10 行 / 13 秒 Live 片段词」贴到 3~5 分钟正曲上，或把唱词跨度不足三成的残词当作完整歌词缓存。
     */
    fun isCompleteForAudio(lines: List<LyricLine>, targetDurationMs: Long): Boolean {
        if (lines.isEmpty()) return false
        if (targetDurationMs in 1L until 150_000L) return lines.size >= 10
        if (targetDurationMs <= 0L) return lines.size >= 12
        if (lines.size < 16) return false
        val first = lines.first().timeMs
        val last = lines.last()
        val lastEnd = if (last.endMs > last.timeMs) last.endMs else last.timeMs + 4_000L
        // 脏 KRC/错绑词常混入末句远超音频时长的标签（如 205s 音频末句在 384s），不得当完整词放行
        if (lastEnd > targetDurationMs + 15_000L) return false
        val span = lastEnd - first
        return span >= (targetDurationMs * 0.35).toLong() || lastEnd >= (targetDurationMs * 0.55).toLong()
    }

    private const val MAX_RAW_CHARS = 384 * 1024
    private const val MAX_RAW_LINES = 1_200
    private const val MAX_LINES = 800
}
