package com.ld.ktv.source

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * 酷狗官方逐字歌词 KRC 解码与解析。
 *
 * 二进制格式：4 字节魔数 "krc1" + 循环 16 字节 XOR 密文，XOR 解开后经 zlib 解压为 UTF-8 文本。
 * 文本行格式：[句首ms,句长ms]<字偏移ms,字长ms,0>字<字偏移ms,字长ms,0>字...
 * 由此得到每行真实演唱结束时间 endMs 和逐字进度曲线 krcCurve，供按伴奏音频时钟实时走秒渐变。
 */
object KugouKrc {

    private val XOR_KEY = byteArrayOf(
        64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, 206.toByte(), 210.toByte(), 110, 105
    )
    private val LINE_HEADER = Regex("""^\[(\d+),(\d+)(?:,[^\]]*)?\]""")
    private val WORD_TAG = Regex("""<(\d+),(\d+),(\d+)>""")
    private val ROLE_KRC_PREFIX = Regex("""^(男|女)\s*[:：]\s*""")
    private const val MAX_INFLATE_BYTES = 4 * 1024 * 1024

    fun decodeAndParse(b64Content: String): Lyric? {
        if (b64Content.isBlank()) return null
        return runCatching {
            decodeBytesToLyric(Base64.decode(b64Content, Base64.DEFAULT))
        }.getOrNull()
    }

    fun decodeBytesToLyric(raw: ByteArray): Lyric? {
        if (raw.size < 16 || String(raw, 0, 4, Charsets.US_ASCII) != "krc1") return null
        val bodyLen = raw.size - 4
        val xored = ByteArray(bodyLen)
        for (i in 0 until bodyLen) {
            xored[i] = (raw[4 + i].toInt() xor XOR_KEY[i % 16].toInt()).toByte()
        }
        val text = inflateUtf8(xored)?.trimStart('﻿') ?: return null
        return parseText(text)
    }

    private fun inflateUtf8(data: ByteArray): String? = runCatching {
        val inflater = Inflater()
        inflater.setInput(data)
        val out = ByteArrayOutputStream(maxOf(8_192, data.size * 8))
        val buf = ByteArray(8_192)
        while (!inflater.finished()) {
            val n = inflater.inflate(buf)
            if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
            out.write(buf, 0, n)
            if (out.size() > MAX_INFLATE_BYTES) break
        }
        inflater.end()
        out.toString("UTF-8")
    }.getOrNull()

    fun parseText(text: String): Lyric? {
        val out = ArrayList<LyricLine>(128)
        for (rawLine0 in text.lineSequence()) {
            if (out.size >= 800) break
            val line = rawLine0.trim().trim('﻿')
            val m = LINE_HEADER.find(line) ?: continue
            val startMs = m.groupValues[1].toLongOrNull() ?: continue
            val lineDurMs = m.groupValues[2].toLongOrNull() ?: 0L
            val contentStart = m.range.last + 1
            if (contentStart > line.length) continue
            val segment = line.substring(contentStart)
            val tagMatches = WORD_TAG.findAll(segment).toList()

            val sb = StringBuilder(segment.length)
            val spans = ArrayList<LongArray>(tagMatches.size) // (offMs, durMs, startCharIdx, charCount)
            var cursor = 0
            for ((idx, tm) in tagMatches.withIndex()) {
                if (tm.range.first > cursor) {
                    sb.append(segment, cursor, tm.range.first)
                }
                val offMs = tm.groupValues[1].toLongOrNull() ?: 0L
                val durMs = tm.groupValues[2].toLongOrNull() ?: 0L
                val nextStart = if (idx + 1 < tagMatches.size) tagMatches[idx + 1].range.first else segment.length
                val wordText = segment.substring(tm.range.last + 1, nextStart)
                val charStart = sb.length
                sb.append(wordText)
                spans.add(longArrayOf(offMs, durMs, charStart.toLong(), wordText.length.toLong()))
                cursor = nextStart
            }
            if (cursor < segment.length) sb.append(segment, cursor, segment.length)

            val rawBody = sb.toString()
            val leadSpaces = rawBody.takeWhile { it.isWhitespace() || it == '　' }.length
            val afterLead = rawBody.drop(leadSpaces)
            val rm = ROLE_KRC_PREFIX.find(afterLead)
            val role = if (rm != null) (if (rm.groupValues[1] == "男") 'M' else 'F') else ' '
            val prefixConsumed = leadSpaces + (rm?.value?.length ?: 0)
            val bodyText = afterLead.drop(rm?.value?.length ?: 0).trim()
            if (bodyText.isEmpty() || !LrcParser.isSingable(bodyText) || LrcParser.isEarlySpacedDashHeader(bodyText, startMs)) continue
            val totalChars = bodyText.length.coerceAtLeast(1)

            // 窄防错闸：拦截异常超长行时长/字偏移标签（脏 KRC 偶发把行尾推到上千万毫秒），不影响正常 KRC
            val safeLineDurMs = if (lineDurMs in 0L..120_000L) lineDurMs else 0L
            var maxWordEnd = startMs + safeLineDurMs
            val pts = ArrayList<Pair<Long, Int>>(spans.size * 2 + 3)
            pts.add(startMs to 0)
            for ((offMs, durMs, charStartRaw, charCount) in spans) {
                if (durMs <= 0L || offMs > 600_000L || durMs > 120_000L) continue
                val cs = (charStartRaw.toInt() - prefixConsumed).coerceIn(0, totalChars)
                val ce = (charStartRaw.toInt() + charCount.toInt() - prefixConsumed).coerceIn(cs, totalChars)
                pts.add((startMs + offMs) to permille(cs, totalChars))
                pts.add((startMs + offMs + durMs) to permille(ce, totalChars))
                if (startMs + offMs + durMs > maxWordEnd) maxWordEnd = startMs + offMs + durMs
            }
            val endMs = maxOf(maxWordEnd, startMs + safeLineDurMs).coerceAtLeast(startMs)
            pts.add(endMs to 1_000)
            val curve = packCurve(pts)
            out.add(LyricLine(startMs, bodyText, endMs, curve, role))
        }
        val sorted = out.sortedBy { it.timeMs }
        return if (sorted.isEmpty()) null else Lyric(sorted)
    }

    private fun permille(part: Int, total: Int): Int =
        if (total <= 0) 0 else (part * 1_000L / total).toInt().coerceIn(0, 1_000)

    /** 打包 (timeMs, permille) 列表：时间递增（同时间合并取较大进度），进度单调不减。 */
    fun packCurve(points: List<Pair<Long, Int>>): LongArray {
        val out = ArrayList<Long>(points.size)
        for ((t0, p0) in points.sortedBy { it.first }) {
            val t = t0.coerceAtLeast(0L)
            val p = p0.coerceIn(0, 1_000)
            if (out.isNotEmpty()) {
                val lastT = out.last() ushr 32
                if (t == lastT) {
                    val lastP = (out.last() and 0xFFFFFFFFL).toInt()
                    out[out.lastIndex] = (t shl 32) or (maxOf(lastP, p).toLong() and 0xFFFFFFFFL)
                    continue
                }
            }
            val lastP = if (out.isEmpty()) 0 else (out.last() and 0xFFFFFFFFL).toInt()
            val mp = maxOf(lastP, p)
            out.add((t shl 32) or (mp.toLong() and 0xFFFFFFFFL))
        }
        return out.toLongArray()
    }

    /** 按逐字曲线实时插值：单字时长内平滑推进，字间停顿原地保持，唱完该行恒为 1。 */
    fun curveProgress(curve: LongArray?, positionMs: Long): Float? {
        if (curve == null || curve.isEmpty()) return null
        val firstT = curve.first() ushr 32
        if (positionMs <= firstT) return 0f
        val lastT = curve.last() ushr 32
        if (positionMs >= lastT) return 1f
        for (i in 0 until curve.size - 1) {
            val t0 = curve[i] ushr 32
            val t1 = curve[i + 1] ushr 32
            if (positionMs >= t0 && positionMs < t1) {
                if (t1 <= t0) continue
                val p0 = (curve[i] and 0xFFFFFFFFL).toDouble()
                val p1 = (curve[i + 1] and 0xFFFFFFFFL).toDouble()
                val ratio = (positionMs - t0).toDouble() / (t1 - t0).toDouble()
                return ((p0 + (p1 - p0) * ratio) / 1_000.0).toFloat().coerceIn(0f, 1f)
            }
        }
        return 1f
    }
}
