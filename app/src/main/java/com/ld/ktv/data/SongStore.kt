package com.ld.ktv.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray

/**
 * 收藏 / 最近演唱：仅本机保存，且按音源隔离（只显示当前音源的记录）。
 */
object SongStore {

    private const val FILE = "ld_ktv_store"
    private const val MAX_RECENT = 100

    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        sp = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    private fun key(kind: String, sourceId: String) = "${kind}_$sourceId"

    private fun load(kind: String, sourceId: String): MutableList<Song> {
        val raw = sp.getString(key(kind, sourceId), null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { i -> Song.fromJson(arr.getJSONObject(i)) }
        } catch (t: Throwable) {
            mutableListOf()
        }
    }

    private fun save(kind: String, sourceId: String, list: List<Song>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        sp.edit().putString(key(kind, sourceId), arr.toString()).apply()
    }

    fun favorites(sourceId: String): List<Song> = load("fav", sourceId)

    fun isFavorite(song: Song): Boolean =
        favorites(song.sourceId).any { it.id == song.id }

    /** 返回操作后的收藏状态。 */
    fun toggleFavorite(song: Song): Boolean {
        val list = load("fav", song.sourceId).toMutableList()
        val idx = list.indexOfFirst { it.id == song.id }
        return if (idx >= 0) {
            list.removeAt(idx)
            save("fav", song.sourceId, list)
            false
        } else {
            list.add(0, song)
            save("fav", song.sourceId, list)
            true
        }
    }

    fun recents(sourceId: String): List<Song> = load("recent", sourceId)

    fun addRecent(song: Song) {
        val list = load("recent", song.sourceId).toMutableList()
        list.removeAll { it.id == song.id }
        list.add(0, song)
        while (list.size > MAX_RECENT) list.removeAt(list.size - 1)
        save("recent", song.sourceId, list)
    }

    fun clearRecents(sourceId: String) {
        save("recent", sourceId, emptyList())
    }
}
