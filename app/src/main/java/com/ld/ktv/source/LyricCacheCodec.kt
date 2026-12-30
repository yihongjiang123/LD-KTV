package com.ld.ktv.source

/**
 * 无损歌词缓存编解码（专门保留酷狗逐字 KRC 的完整曲线点）。
 *
 * 旧路径 TrackResolver.toLrc 把曲线转成 <mm:ss.SSS> 增强 LRC 时，会把同一字的起/止两个曲线点压缩成一个标签，
 * 重新 LrcParser.parse 后逐字时间发生移位。这里用纯文本行格式完整保存 timeMs / endMs / role / text 与每个 (t, permille)，
 * 与增强 LRC 互不影响；非本格式（旧 LRC 文件）由 parseOrLrc 回退给 LrcParser。
 */
object LyricCacheCodec {

    const val MAGIC = "#LDKRC1"

    fun serialize(lyric: Lyric): String {
        val sb = StringBuilder(lyric.lines.size * 160 + 16)
        sb.append(MAGIC).append('\n')
        for (ln in lyric.lines.take(800)) {
            val text = ln.text.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
            sb.append(ln.timeMs).append('\t').append(ln.endMs).append('\t').append(ln.role.code).append('\t').append(text).append('\t')
            val c = ln.krcCurve
            if (c != null && c.isNotEmpty()) {
                val n = minOf(c.size, 4_000)
                for (i in 0 until n) {
                    if (i > 0) sb.append(',')
                    val t = c[i] ushr 32
                    val p = c[i] and 0xFFFFFFFFL
                    sb.append(t).append(':').append(p)
                }
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    fun parse(raw: String?): Lyric? {
        if (raw.isNullOrBlank() || !raw.startsWith(MAGIC)) return null
        val out = ArrayList<LyricLine>(128)
        val lines = raw.lineSequence().iterator()
        lines.next() // magic
        while (lines.hasNext() && out.size < 800) {
            val line = lines.next()
            if (line.isBlank()) continue
            val parts = line.split('\t')
            if (parts.size < 5) continue
            val st = parts[0].toLongOrNull() ?: continue
            val end = parts[1].toLongOrNull() ?: -1L
            val role = parts[2].toIntOrNull()?.toChar() ?: ' '
            val text = parts[3]
            if (text.isBlank()) continue
            val cField = parts[4]
            var curve: LongArray? = null
            if (cField.isNotEmpty()) {
                val entries = cField.split(',')
                if (entries.size <= 4_000) {
                    val arr = ArrayList<Long>(entries.size)
                    var valid = true
                    for (e in entries) {
                        val sep = e.indexOf(':')
                        if (sep <= 0) { valid = false; break }
                        val t = e.substring(0, sep).toLongOrNull()
                        val p = e.substring(sep + 1).toLongOrNull()
                        if (t == null || p == null || t < 0L) { valid = false; break }
                        arr.add((t shl 32) or (p.coerceIn(0L, 1_000L) and 0xFFFFFFFFL))
                    }
                    if (valid && arr.isNotEmpty()) curve = arr.toLongArray()
                }
            }
            out.add(LyricLine(st.coerceAtLeast(0L), text, end, curve, role))
        }
        if (out.isEmpty()) return Lyric.EMPTY
        out.sortBy { it.timeMs }
        return Lyric(out)
    }

    /** 优先解析无损 KRC 缓存格式，旧增强/普通 LRC 缓存回退 LrcParser。 */
    fun parseOrLrc(raw: String): Lyric = parse(raw) ?: LrcParser.parse(raw)
}
