package com.ld.ktv.source

import com.ld.ktv.data.Song

/**
 * 歌曲「版本/节目归属」统一识别：
 *  - 从歌名/专辑名/歌词条目名里提取音综节目标签（歌手年份系列按年份独立成标签，绝不把歌手2025与歌手2024/我是歌手混为一组）；
 *  - 区分录音室版与 Live/现场版，并识别「典藏」「MIX-POP」等同一节目内的不同音频母版标签；
 *  - 歌词、伴奏与 MV 候选排序共用版本亲和度，避免「错年份节目 LRC 配现场」「典藏母版词配非典藏现场」。
 */
object VersionMatch {

    /** 规范节目名 -> 候选文本中可命中的别名关键字（同一规范名归为一组，兼容别名互认）。 */
    private val PROGRAM_GROUPS: List<Pair<String, List<String>>> = listOf(
        "时光音乐会" to listOf("时光音乐会"),
        "音乐缘计划" to listOf("音乐缘计划", "音乐源计划"),
        "我们的歌" to listOf("我们的歌", "中国梦之声"),
        "天赐的声音" to listOf("天赐的声音"),
        "声生不息" to listOf("声生不息"),
        "歌手2026" to listOf("歌手2026", "歌手·2026", "歌手 2026", "歌手第2026", "singer2026"),
        "歌手2025" to listOf("歌手2025", "歌手·2025", "歌手 2025", "singer2025"),
        "歌手2024" to listOf("歌手2024", "歌手·2024", "歌手 2024", "singer2024"),
        "歌手当打之年" to listOf("歌手当打之年", "歌手·当打之年", "当打之年"),
        "我是歌手" to listOf("我是歌手"),
        "中国好声音" to listOf("中国好声音"),
        "中国新说唱" to listOf("中国新说唱"),
        "说唱巅峰对决" to listOf("说唱巅峰对决"),
        "乐队的夏天" to listOf("乐队的夏天"),
        "披荆斩棘" to listOf("披荆斩棘"),
        "乘风破浪" to listOf("乘风破浪", "乘风202"),
        "我想和你唱" to listOf("我想和你唱"),
        "蒙面唱将" to listOf("蒙面唱将"),
        "王牌对王牌" to listOf("王牌对王牌"),
        "经典咏流传" to listOf("经典咏流传"),
        "梦想的声音" to listOf("梦想的声音"),
        "明日之子" to listOf("明日之子"),
        "创造营" to listOf("创造营"),
        "青春有你" to listOf("青春有你")
    )

    /** 芒果 TV（湖南卫视系）拥有官方完整纯享/正片版权的节目标签。 */
    private val MANGO_PROGRAM_PREFIXES = listOf("歌手20", "我是歌手", "歌手当打之年")
    private val MANGO_PROGRAM_TAGS = setOf(
        "时光音乐会", "声生不息", "乘风破浪", "披荆斩棘", "我想和你唱"
    )

    private val LIVE_REGEX = Regex("""(?<![a-z])live(?![a-z])""", RegexOption.IGNORE_CASE)

    fun programTags(text: String?): Set<String> {
        if (text.isNullOrBlank()) return emptySet()
        val low = text.lowercase().replace("　", " ").replace('\u00A0', ' ')
        val out = LinkedHashSet<String>()
        for ((canon, aliases) in PROGRAM_GROUPS) {
            if (aliases.any { low.contains(it.lowercase()) }) out.add(canon)
        }
        // 带年份的《歌手》不得再被误标为旧版《我是歌手》；具体年份《歌手2025》与《歌手2024》同时出现时按年严格区分（调用方硬过滤）
        if (out.any { it.startsWith("歌手20") || it == "歌手当打之年" }) {
            out.remove("我是歌手")
        }
        return out
    }

    fun firstProgramTag(text: String?): String? = programTags(text).firstOrNull()

    fun isMangoProgram(text: String?): Boolean {
        val tp = programTags(text)
        if (tp.isEmpty()) return false
        return tp.any { tag -> tag in MANGO_PROGRAM_TAGS || MANGO_PROGRAM_PREFIXES.any { tag.startsWith(it) } }
    }

    /** 同一节目/同歌手下的不同音频母版修饰词：不同标签对应不同剪辑长度或前奏（如歌手2025 Live vs Live|典藏相差约0.87s）。 */
    fun editionTags(text: String?): Set<String> {
        if (text.isNullOrBlank()) return emptySet()
        val low = text.lowercase()
        val out = LinkedHashSet<String>()
        if (low.contains("典藏")) out.add("典藏")
        if (low.contains("mix-pop") || low.contains("mixpop") || low.contains("mix pop")) out.add("MIX-POP")
        return out
    }

    /** 子版本亲和分：双方都带同一修饰词加分；一方带另一方不带则重罚（避免拿典藏母版词配普通现场伴奏）。 */
    fun editionScore(targetText: String, candText: String): Int {
        val te = editionTags(targetText)
        val ce = editionTags(candText)
        var s = 0
        for (k in setOf("典藏", "MIX-POP")) {
            if (k in te && k in ce) s += 45
            else if ((k in te) != (k in ce)) s -= 85
        }
        return s
    }

    fun isLive(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        return LIVE_REGEX.containsMatchIn(text) || text.contains("现场") || text.contains("演唱会") ||
            text.contains("音乐会") || programTags(text).isNotEmpty()
    }

    /**
     * 歌词候选版本亲和分：节目命中大幅加分、错节目重罚；目标有具体节目时无节目标签的候选也降权；
     * Live 目标不选纯录音室 LRC、录音室目标不选 Live LRC；子版本（典藏/MIX-POP）不一致额外扣分。
     */
    fun lyricVersionScore(targetText: String, candTitle: String, candAlbum: String = ""): Int {
        val tp = programTags(targetText)
        val cp = programTags("$candTitle $candAlbum")
        val tl = isLive(targetText)
        val cl = isLive("$candTitle $candAlbum")
        var s = 0
        if (tp.isNotEmpty()) {
            s += if (tp.any { it in cp }) 140 else -120
            if (cp.isNotEmpty() && !tp.any { it in cp }) s -= 60
        }
        s += when {
            tl && cl -> 30
            tl && !cl -> -110
            !tl && cl -> -70
            else -> 20
        }
        s += editionScore(targetText, "$candTitle $candAlbum")
        return s
    }

    /** 缓存隔离键：包含歌名、歌手、专辑/节目、子版本标签和时长桶（10秒粒度），同曲不同版本不再共用一份歌词/伴奏文件。 */
    fun versionCacheKey(song: Song): String = versionCacheKey(song.singer, song.name, song.album, song.durationMs)

    fun versionCacheKey(singer: String?, name: String?, album: String?, durationMs: Long): String {
        val verText = "$name $album"
        val programs = programTags(verText).sorted().joinToString(",")
        val editions = editionTags(verText).sorted().joinToString(",")
        val durBucket = if (durationMs > 0L) durationMs / 10_000L else 0L
        val raw = "${SongMatch.canonicalSinger(singer)}|${SongMatch.normName(name)}|$programs|$editions|$durBucket"
        val md = java.security.MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return md.joinToString("") { "%02x".format(it) }.take(10)
    }
}
