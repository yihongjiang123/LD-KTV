package com.ld.ktv.source

import com.google.gson.JsonParser
import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import java.net.URLEncoder
import kotlin.math.abs

/**
 * LRCLIB 开源歌词库兜底（匿名直连，2026-12 实测）。
 * 仅取带时间轴的 syncedLyrics；候选必须歌名 + 原唱歌手双对上，避免串版本。
 */
object LrclibSource {

    private const val BASE = "https://lrclib.net/api/search"

    fun lyric(song: Song): Lyric? = runCatching {
        val cleanName = LyricFallback.cleanBaseTitle(song.name, song.singer)
        val name = URLEncoder.encode(cleanName, "UTF-8")
        val artist = URLEncoder.encode(song.singer.trim(), "UTF-8")
        // 先带歌手名搜；命中率低时再只按歌名搜，本地再按歌手双核对过滤
        var candidates = eligible(Http.get("$BASE?track_name=$name&artist_name=$artist"), song)
        if (candidates.isEmpty()) candidates = eligible(Http.get("$BASE?track_name=$name"), song)
        val best = candidates.maxWithOrNull(
            compareBy(
                { durationClose(it, song.durationMs) },
                { it.get("duration")?.asFloat?.let { d -> -kotlin.math.abs(d * 1000f - song.durationMs).toFloat() } ?: 0f },
                { it.get("syncedLyrics")?.asString?.isNotBlank() == true }
            )
        ) ?: return@runCatching null
        val lrc = best.get("syncedLyrics")?.asString?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val parsed = LrcParser.parse(lrc)
        val cleaned = LrcParser.cleanForSong(parsed.lines, song.name, song.singer)
        Lyric(cleaned).takeIf { !it.isEmpty }
    }.getOrNull()

    private fun eligible(body: String, song: Song): List<com.google.gson.JsonObject> =
        JsonParser.parseString(body).asJsonArray
            .mapNotNull { it.takeIf { e -> e.isJsonObject }?.asJsonObject }
            .filter { matches(it, song) }

    internal fun matches(o: com.google.gson.JsonObject, song: Song): Boolean {
        val name = o.get("trackName")?.asString ?: return false
        val artist = o.get("artistName")?.asString ?: return false
        val cleanTarget = song.copy(name = LyricFallback.cleanBaseTitle(song.name, song.singer))
        if (LyricFallback.buildContext(cleanTarget, null, cleanTarget.sourceId, song.durationMs).let { ctx ->
                val cand = Song("netease", "", name, artist, durationMs = song.durationMs)
                !LyricFallback.strictMatches(cand, ctx)
            }
        ) return false
        return true
    }

    /** 时长在 ±25s 内视为同版；目标时长未知时不做时长门槛。 */
    private fun durationClose(o: com.google.gson.JsonObject, targetMs: Long): Boolean {
        val dur = o.get("duration")?.asFloat ?: 0f
        if (targetMs <= 0L || dur <= 0f) return true
        return abs(dur * 1000f - targetMs.toFloat()) <= 25_000f
    }
}
