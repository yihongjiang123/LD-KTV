package com.ld.ktv.source

/** 伴奏候选歌名一致性核对：兼容《歌名》、「歌手 - 歌名」、「歌名 - 歌手」及常见伴奏后缀词，严格防后缀串歌。 */
object AccompanimentTitle {

    private val BRACKET_GROUP = Regex("""[（(【\[][^)）】\]]*[)）】\]]""")
    private val BOOK_TITLE = Regex("《([^》]+)》")
    private val REMOVE_WORDS = listOf(
        "原版伴奏", "纯伴奏", "伴奏版", "伴奏", "instrumental", "karaoke",
        "和声", "无人声", "纯享版", "纯享"
    )
    private val TOKEN_SPLIT = Regex("[-—–_/｜|\\s，,：:、+]+")

    fun coreTitleMatches(rawTitle: String, baseTitle: String, targetSinger: String): Boolean {
        val cleanTitle = rawTitle.replace(Regex("<[^>]+>"), "").replace("&amp;", "&").trim()
        val targetNorm = SongMatch.normName(baseTitle)
        if (targetNorm.isEmpty()) return false
        val singerNorm = SongMatch.normName(targetSinger)

        val candidates = ArrayList<String>()
        BOOK_TITLE.findAll(cleanTitle).forEach { candidates.add(it.groupValues[1]) }
        candidates.add(BRACKET_GROUP.replace(cleanTitle, " "))

        for (c in candidates) {
            var cleaned = c.lowercase()
            repeat(2) { for (w in REMOVE_WORDS) cleaned = cleaned.replace(w, " ") }
            val pieces = ArrayList<String>()
            pieces.add(cleaned)
            pieces.addAll(TOKEN_SPLIT.split(cleaned))
            for (p in pieces) {
                val n = SongMatch.normName(p)
                if (n.isEmpty()) continue
                if (n == targetNorm) return true
                if (singerNorm.isNotEmpty() && n.replace(singerNorm, "") == targetNorm) return true
            }
        }
        return false
    }
}
