package com.ld.ktv.source

import com.ld.ktv.data.Song

/**
 * 一首歌的时间轴歌词行。
 * endMs：该行真实演唱结束毫秒（KRC 逐字可得；普通 LRC 未知为 -1）。
 * krcCurve：打包逐字进度曲线 LongArray（每项 = (timeMs shl 32) or 进度千分比 0..1000），用于按字实时渐变。
 */
data class LyricLine(
    val timeMs: Long,
    val text: String,
    val endMs: Long = -1L,
    val krcCurve: LongArray? = null,
    /** 对唱角色：'M' 男声（源文本男:/男：）、'F' 女声（源文本女:/女：）、' ' 未标注。 */
    val role: Char = ' '
)

data class Lyric(val lines: List<LyricLine>) {
    val isEmpty: Boolean get() = lines.isEmpty()

    companion object {
        val EMPTY = Lyric(emptyList())
    }
}

/** 伴奏来源优先级：平台伴奏 -> 本地消人声 -> 原曲。 */
enum class TrackKind { PLATFORM_ACCOMP, LOCAL_REMOVED, ORIGINAL }

/** 一个可播放音轨。localFile 非空表示已经是本地缓存文件。 */
data class Track(
    val url: String,
    val kind: TrackKind,
    val headers: Map<String, String> = emptyMap(),
    val localFile: java.io.File? = null,
    /** 产生这条音轨的源条目（如 5sing 匹配到的伴奏条目），其自带时间轴与该音频对齐。 */
    val lyricHint: Song? = null,
    /** 音频实际来源（伴奏即使点的是网易云歌也固定为 fivesing），用于气泡分支与资源归属。 */
    val sourceId: String = ""
) {
    val isLocal: Boolean get() = localFile != null
}

/** 排行榜榜单口。 */
data class Chart(val id: String, val name: String)

/** 分类歌单（网易云歌单目录）。 */
data class Playlist(val id: String, val name: String, val cover: String = "", val count: Int = 0)

/** 歌星条目。 */
data class Artist(val id: String, val name: String, val avatar: String = "")

/** 扫码登录句柄。 */
data class QrHandle(
    val sourceId: String,
    val key: String,
    val payload: String
)

enum class QrState { WAITING, SCANNED, CONFIRMED, EXPIRED, ERROR }

data class QrPollResult(
    val state: QrState,
    val cookie: String? = null,
    val nickname: String? = null,
    val message: String? = null
)

/**
 * 音源适配接口。实现均按网页版登录态协议（非官方接口），
 * 接口随时可能失效，属于已知风险。
 */
interface MusicSource {

    val id: String
    val label: String

    fun cookie(): String?
    fun isLoggedIn(): Boolean = !cookie().isNullOrBlank()
    fun nickname(): String?

    /** 校验 Cookie 是否可用；成功则保存并返回昵称，失败返回 null。 */
    fun saveCookieAndVerify(cookie: String): String?

    fun clearLogin()

    fun search(keyword: String, limit: Int = 40): List<Song>

    /** 榜单目录；音源不支持时返回空列表。 */
    fun charts(): List<Chart> = emptyList()

    /** 某个榜单下的歌曲。 */
    fun chartSongs(chartId: String): List<Song> = emptyList()

    /** 某个分类下的热门歌单（网易云目录）。 */
    fun playlists(category: String): List<Playlist> = emptyList()

    /** 某个歌单下的歌曲。 */
    fun playlistSongs(playlistId: String): List<Song> = emptyList()

    /** 歌手目录（按页，每页 30）。 */
    fun artists(page: Int = 0): List<Artist> = emptyList()

    /** 按歌手页分类栏下标筛选歌手目录（默认回落不分页普通目录）。 */
    fun artistsByCategory(categoryIndex: Int, page: Int): List<Artist> = artists(page)

    /** 按关键词搜索歌手（type=100），空关键字时返回空列表，由上层回落榜单。 */
    fun searchArtists(keyword: String): List<Artist> = emptyList()

    /** 某位歌手的热门歌曲。 */
    fun artistSongs(artistId: String): List<Song> = emptyList()

    fun lyric(song: Song): Lyric?

    fun coverUrl(song: Song): String?

    /** 原曲音轨。 */
    fun original(song: Song): Track?

    /** 平台伴奏音轨，找不到返回 null。 */
    fun accompaniment(song: Song): Track?

    fun qrCreate(): QrHandle
    fun qrPoll(handle: QrHandle): QrPollResult
}
