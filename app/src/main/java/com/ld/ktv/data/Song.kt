package com.ld.ktv.data

import org.json.JSONObject

/**
 * 一首歌的唯一描述。id 与 sourceId 组合才能定位音源。
 * extra 保存音源私有的定位信息（如 5sing songId/type，网易云 fee 等）。
 */
data class Song(
    val sourceId: String,
    val id: String,
    val name: String,
    val singer: String,
    val album: String = "",
    val durationMs: Long = 0L,
    val extra: Map<String, String> = emptyMap()
) {
    /** 列表行直接用的封面地址：优先解析阶段已带在 extra 里的 picUrl，不额外发请求。 */
    fun coverUrl(): String? =
        extra["picUrl"]?.takeIf { it.isNotBlank() }?.replace("http://", "https://")

    /** 封面图床校验用的 Referer。 */
    fun referer(): String? = when (sourceId) {
        "netease" -> "https://music.163.com/"
        "fivesing" -> "https://5sing.kugou.com/"
        "kugou" -> "https://www.kugou.com/"
        else -> null
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("source", sourceId)
        put("id", id)
        put("name", name)
        put("singer", singer)
        put("album", album)
        put("duration", durationMs)
        val e = JSONObject()
        extra.forEach { (k, v) -> e.put(k, v) }
        put("extra", e)
    }

    companion object {
        fun fromJson(o: JSONObject): Song {
            val extraObj = o.optJSONObject("extra")
            val map = mutableMapOf<String, String>()
            if (extraObj != null) {
                extraObj.keys().forEach { k -> map[k] = extraObj.optString(k) }
            }
            return Song(
                sourceId = o.optString("source"),
                id = o.optString("id"),
                name = o.optString("name"),
                singer = o.optString("singer"),
                album = o.optString("album", ""),
                durationMs = o.optLong("duration", 0L),
                extra = map
            )
        }
    }
}
