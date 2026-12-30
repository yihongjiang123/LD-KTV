package com.ld.ktv.source

import android.content.Context
import com.ld.ktv.util.Prefs

/**
 * 音源管理：不聚合搜索，任何时刻只有一个"当前音源"。
 * 默认记住上次选择（保存在本机 Prefs）。
 */
object SourceManager {

    private val sources = linkedMapOf<String, MusicSource>()

    fun init(@Suppress("UNUSED_PARAMETER") context: Context) {
        sources.clear()
        // 酷狗第一主源；网易云、5sing 仅作靠后兜底仍保留在注册表中供兜底链路调用
        sources["kugou"] = KugouSource()
        sources["netease"] = NeteaseSource()
        sources["fivesing"] = FivesingSource()
    }

    /** 注册音源：生产环境由 init 调用，测试可注入替身。 */
    fun register(source: MusicSource) {
        sources[source.id] = source
    }

    fun all(): List<MusicSource> = sources.values.toList()

    fun ids(): List<String> = sources.keys.toList()

    fun get(id: String): MusicSource = sources[id] ?: sources.values.first()

    fun current(): MusicSource {
        val id = Prefs.currentSource()
        return sources[id] ?: sources["kugou"]!!
    }

    fun setCurrent(id: String) {
        if (sources.containsKey(id)) Prefs.setCurrentSource(id)
    }
}
