package com.ld.ktv.player

import android.content.Context
import com.ld.ktv.source.Track
import java.util.LinkedHashSet

/**
 * 用户标记/命中广告伴奏后的持久黑名单：
 *  - 按「音源唯一 ID」记录（酷狗 hash、B 站 bvid、网易云/5sing 歌曲 ID），而不是带时效签名的临时 URL；
 *  - 同一个 bvid / 音频 hash 本身就是固定文件，被拉黑后在任何歌曲里再搜到都不再用；
 *  - 上限 600 条 LRU，存于独立 SharedPreferences，重启 App 与覆盖安装后仍然有效。
 */
object AccompanimentBlocklist {

    private const val SP_FILE = "ldktv_ad_blocklist_v1"
    private const val KEY_ITEMS = "blocked_track_keys"
    private const val MAX_ITEMS = 600

    /** 生成音轨唯一稳定键；无法提取源条目 ID 时退回 url 去参数后的哈希键。 */
    fun trackKeyOf(track: Track): String {
        val src = (track.sourceId.ifBlank { track.lyricHint?.sourceId.orEmpty() }).lowercase()
        val hint = track.lyricHint
        val hash = hint?.extra?.get("hash")?.takeIf { it.isNotBlank() }
        val bvid = hint?.extra?.get("bvid")?.takeIf { it.isNotBlank() }
        val songId = hint?.extra?.get("songId")?.takeIf { it.isNotBlank() }
        val id = when (src) {
            "kugou" -> hash ?: hint?.id?.takeIf { it.isNotBlank() }
            "bilibili" -> bvid ?: hint?.id?.takeIf { it.isNotBlank() }
            "netease", "fivesing" -> songId ?: hint?.id?.takeIf { it.isNotBlank() }
            else -> hash ?: bvid ?: songId ?: hint?.id?.takeIf { it.isNotBlank() }
        }
        if (track.localFile != null) return "file:${track.localFile.absolutePath}"
        if (!id.isNullOrBlank()) return "$src:$id"
        val cleanUrl = track.url.substringBefore('?')
        return "$src@url:$cleanUrl"
    }

    /**
     * 音源条目唯一键（忽略本地缓存文件路径，优先 BV 号 / 酷狗 hash / 平台 songId）：
     * 用户点「换伴奏」屏蔽广告伴奏时，除本地文件键外同时写入本键，确保换签名 URL、清缓存后也不会再选中同一条伴奏。
     */
    fun sourceKeyOf(track: Track): String {
        val src = (track.sourceId.ifBlank { track.lyricHint?.sourceId.orEmpty() }).lowercase()
        val hint = track.lyricHint
        val hash = hint?.extra?.get("hash")?.takeIf { it.isNotBlank() }
        val bvid = hint?.extra?.get("bvid")?.takeIf { it.isNotBlank() }
            ?: hint?.id?.takeIf { it.startsWith("BV") }
        val songId = hint?.extra?.get("songId")?.takeIf { it.isNotBlank() }
        val id = when (src) {
            "kugou" -> hash ?: hint?.id?.takeIf { it.isNotBlank() && !it.startsWith("BV") }
            "bilibili" -> bvid
            "netease", "fivesing" -> songId ?: hint?.id?.takeIf { it.isNotBlank() }
            else -> hash ?: bvid ?: songId
        }
        if (!id.isNullOrBlank()) return "$src:$id"
        return trackKeyOf(track)
    }

    fun isBlocked(track: Track, blocked: Set<String>): Boolean =
        trackKeyOf(track) in blocked || sourceKeyOf(track) in blocked

    /** 提取各来源可直接在内部候选阶段过滤的裸 ID 集合（小写，B 站 BV 保留原大小写同时存小写不区分）。 */
    fun bareIdsFor(sourceId: String, keys: Set<String>): Set<String> {
        val prefix = "$sourceId:"
        val out = LinkedHashSet<String>()
        for (k in keys) {
            if (k.startsWith(prefix)) out.add(k.removePrefix(prefix))
        }
        return out
    }

    @Synchronized
    fun blockedKeys(context: Context): Set<String> {
        val raw = runCatching {
            context.applicationContext.getSharedPreferences(SP_FILE, Context.MODE_PRIVATE)
                .getString(KEY_ITEMS, "").orEmpty()
        }.getOrDefault("")
        if (raw.isBlank()) return emptySet()
        return LinkedHashSet(raw.split('\n').filter { it.isNotBlank() })
    }

    @Synchronized
    fun block(context: Context, track: Track): String {
        val key = trackKeyOf(track)
        blockKey(context, key)
        return key
    }

    /** 直接持久化任意唯一键（如 sourceKeyOf 生成的 kugou:hash / bilibili:BV）。 */
    @Synchronized
    fun blockKey(context: Context, key: String): Boolean {
        if (key.isBlank()) return false
        val keys = LinkedHashSet(blockedKeys(context))
        keys.remove(key)
        keys.add(key)
        while (keys.size > MAX_ITEMS) {
            val eldest = keys.firstOrNull()
            if (eldest != null) keys.remove(eldest) else break
        }
        runCatching {
            context.applicationContext.getSharedPreferences(SP_FILE, Context.MODE_PRIVATE)
                .edit().putString(KEY_ITEMS, keys.joinToString("\n")).apply()
        }
        return true
    }

    @Synchronized
    fun clearAll(context: Context) {
        runCatching {
            context.applicationContext.getSharedPreferences(SP_FILE, Context.MODE_PRIVATE)
                .edit().clear().apply()
        }
    }
}
