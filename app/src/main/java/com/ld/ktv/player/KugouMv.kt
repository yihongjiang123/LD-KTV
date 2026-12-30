package com.ld.ktv.player

import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.source.AccompanimentTitle
import com.ld.ktv.source.LyricFallback
import com.ld.ktv.source.SongMatch
import com.ld.ktv.source.VersionMatch
import com.ld.ktv.util.DiagLog
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 酷狗 MV 解析（MV 链路第一优先级；B 站 MV 仅作靠后兜底）：
 *  1. 歌曲搜索自带 mvhash 时直接取该 MV（与酷狗歌曲同库配对，官方原版 MV）；
 *  2. mvhash 为空或无可用流时，走酷狗 MV 搜索「歌名 歌手」按歌名/歌手/时长挑前 3 个候选；
 *  3. 取流接口 m.kugou.com/app/i/mv.php?cmd=100&hash=<mvhash>&ismp3=1：
 *     mvdata 下 hd（高清 H.264 progressive MKV）→ sq → sd（标清 MKV）；
 *     CDN 只支持 HTTP（HTTPS 实测 502），保留 http:// 直链并带酷狗 UA/Referer。
 */
object KugouMv {

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    private const val REFERER = "https://www.kugou.com/"
    private const val FIND_BUDGET_MS = 6_000L

    /** PlayerActivity 测试注入入口；非空时优先使用。 */
    internal var findClipsLoaderForTest: ((Song) -> List<MVResolver.MvClip>)? = null

    /** 纯解析单测注入的 HTTP 替身。 */
    internal var httpGetForTest: ((url: String, headers: Map<String, String>) -> String)? = null

    fun resetForTest() {
        findClipsLoaderForTest = null
        httpGetForTest = null
    }

    private fun isRobolectric(): Boolean = runCatching {
        Class.forName("org.robolectric.RobolectricTestRunner") != null
    }.getOrDefault(false)

    /** Robolectric 下未显式设置注入钩子时不发起酷狗网络请求，避免老测试变慢或误打外网。 */
    fun shouldLoadFromKugou(): Boolean = findClipsLoaderForTest != null || !isRobolectric()

    private fun get(url: String): String {
        if (httpGetForTest == null && isRobolectric()) return "{}"
        val headers = mapOf("User-Agent" to UA, "Referer" to REFERER)
        return httpGetForTest?.invoke(url, headers) ?: Http.getDirect(url, headers, 1_800, 2_500)
    }

    /**
     * 返回该歌可依次尝试的酷狗 MV 流列表（通常 hd + sd 两个清晰度），空列表表示酷狗无可用 MV。
     */
    fun findClips(song: Song): List<MVResolver.MvClip> {
        findClipsLoaderForTest?.let { return runCatching { it.invoke(song) }.getOrDefault(emptyList()) }
        val start = System.currentTimeMillis()
        val deadline = start + FIND_BUDGET_MS
        val out = LinkedHashMap<String, MVResolver.MvClip>()

        val versionText = "${song.name} ${song.album}"
        val targetTags = VersionMatch.programTags(versionText)
        val programTag = targetTags.firstOrNull()
        val pureName = LyricFallback.cleanBaseTitle(song.name).ifBlank { SongMatch.normalizedSearchTitle(song.name) }
        val singerWords = SongMatch.searchSingerTerm(song.singer, versionText)

        val songMvHash = song.extra["mvhash"]?.trim().orEmpty()
        val triedHashes = LinkedHashSet<String>()

        // 非特定节目/Live 歌曲：歌曲自带 mvhash 直取最快最准（保留官方 MV 快路径）
        if (songMvHash.isNotBlank() && programTag == null && !VersionMatch.isLive(versionText)) {
            triedHashes.add(songMvHash)
            val clips = runCatching { clipsForMvHash(songMvHash, song) }.getOrDefault(emptyList())
            if (clips.isNotEmpty()) {
                DiagLog.i("KUGOU_MV_HIT", "via=mvhash mvHash=${songMvHash.take(8)} clips=${clips.size}")
                return clips
            }
        }
        if (pureName.isBlank()) return emptyList()

        // 搜索关键词：有节目归属时节目名优先；录音室无节目时基础搜 + 时光音乐会现场补池
        val keywords = if (programTag != null) {
            listOfNotNull(
                "$pureName $programTag $singerWords",
                "$pureName $programTag",
                "$pureName $singerWords"
            ).distinct()
        } else {
            listOfNotNull(
                if (singerWords.isNotBlank()) "$pureName $singerWords" else pureName,
                if (!VersionMatch.isLive(versionText)) "$pureName 时光音乐会" else null
            ).distinct()
        }

        val merged = LinkedHashMap<String, MvCandidate>()
        for ((idx, kw) in keywords.withIndex()) {
            if (System.currentTimeMillis() > deadline - 450L) break

            val cands = runCatching { searchMvCandidates(kw, song, versionText) }.getOrDefault(emptyList())
            for (c in cands) {
                val prev = merged[c.hash]
                if (prev == null || c.score > prev.score) merged[c.hash] = c
            }
        }

        // 严格池：目标指定了节目（如 音乐缘计划 / 时光音乐会 / 我们的歌）时，只在标题命中该节目且有歌手证据的候选里挑；
        // 严格池有候选但全部取流失败时宁可交棒 B 站兜底，也不退回去播跨年/其他现场 MV。
        val strictPool = if (targetTags.isNotEmpty()) {
            merged.values.filter { c ->
                VersionMatch.programTags(c.filename).any { it in targetTags } && c.singerHit
            }.sortedWith(compareByDescending<MvCandidate> { it.score }.thenBy { it.order })
        } else emptyList()

        val poolToTry = when {
            strictPool.isNotEmpty() -> strictPool.take(3)
            targetTags.isNotEmpty() -> emptyList() // 有明确节目目标但搜不到该节目 MV -> 不拿其他节目冒充，直接走 B 站兜底
            else -> merged.values.filter { it.score > 0 }.sortedWith(compareByDescending<MvCandidate> { it.score }.thenBy { it.order }).take(4)
        }

        for (cand in poolToTry) {
            if (Thread.currentThread().isInterrupted || System.currentTimeMillis() > deadline) break
            if (!triedHashes.add(cand.hash)) continue
            val clips = runCatching { clipsForMvHash(cand.hash, song) }.getOrDefault(emptyList())
            if (clips.isNotEmpty()) {
                clips.forEach { out[it.url] = it }
                DiagLog.i("KUGOU_MV_HIT", "via=search mvHash=${cand.hash.take(8)} clips=${clips.size} title=${cand.filename} score=${cand.score} costMs=${System.currentTimeMillis() - start}")
                return out.values.toList()
            }
        }

        // 未设严格节目池时，mvhash 直取作为末位兜底
        if (targetTags.isEmpty() && songMvHash.isNotBlank() && songMvHash !in triedHashes && System.currentTimeMillis() < deadline) {
            val clips = runCatching { clipsForMvHash(songMvHash, song) }.getOrDefault(emptyList())
            if (clips.isNotEmpty()) return clips
        }

        DiagLog.w("KUGOU_MV_MISS", "酷狗MV未匹配到对应版本/节目 MV identity=${SongMatch.cacheIdentity(song)} strict=${strictPool.size} costMs=${System.currentTimeMillis() - start}")
        return emptyList()
    }

    internal data class MvCandidate(
        val hash: String,
        val score: Int,
        val order: Int,
        val filename: String = "",
        val singerHit: Boolean = true
    )

    private fun searchMvCandidates(kw: String, song: Song, versionText: String): List<MvCandidate> {
        val url = "http://mobilecdn.kugou.com/api/v3/search/mv?format=json&keyword=" +
            URLEncoder.encode(kw, "UTF-8") + "&page=1&pagesize=25"
        val body = get(url)
        return scoreSearchCandidates(body, song, versionText)
    }

    /**
     * 纯函数：MV 候选版本与节目打分。
     *  - singername 字段在酷狗 MV 库里常是 UP 主昵称，因此歌手证据同时认「视频标题 filename」；
     *  - 排除伴奏版 MV、串烧合集、短副歌片段、时长偏离过大的短片；
     *  - 指定节目严格排斥其他节目；录音室无官方全长 MV 时优先知名节目现场（时光音乐会）而非随机混剪。
     */
    internal fun scoreSearchCandidates(json: String, song: Song, versionText: String = "${song.name} ${song.album}"): List<MvCandidate> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        val targetName = LyricFallback.cleanBaseTitle(song.name).ifBlank { SongMatch.normalizedSearchTitle(song.name) }
        val targetNorm = SongMatch.normName(targetName)
        val tp = VersionMatch.programTags(versionText)
        val tl = VersionMatch.isLive(versionText)
        val out = ArrayList<MvCandidate>()

        for (i in 0 until minOf(arr.length(), 25)) {
            val o = arr.optJSONObject(i) ?: continue
            val hash = o.optString("hash").trim()
            if (hash.isEmpty()) continue
            val fn = o.optString("filename").replace(Regex("<[^>]+>"), "").replace("&amp;", "&").trim()
            val singer = o.optString("singername").trim()
            val durSec = o.optLong("duration", 0L)
            val lowFn = fn.lowercase()
            val checkFn = lowFn.replace(targetName.lowercase(), " ")
            if (fn.contains("副歌版") || fn.contains("片段") || durSec in 1L until 45L) continue
            if (lowFn.contains("伴奏版") || lowFn.contains("纯伴奏")) continue
            if (fn.contains("串烧") || fn.contains("合集") || fn.contains("教学") || fn.contains("教程")) continue
            if (listOf("动态歌词", "歌词排版", "音准", "测评", "锐评", "纯音频", "音频版", "预告", "先导").any { checkFn.contains(it) }) continue
            if (fn.contains("+") && !targetName.contains("+")) continue
            if (targetNorm.isNotBlank() && !AccompanimentTitle.coreTitleMatches(fn, targetName, song.singer) &&
                SongMatch.normName(fn.replace(Regex("""[（(【\[][^)）】\]]*[)）】\]]"""), " ")) != targetNorm
            ) continue

            val targetIsLiveOrProg = tl || tp.isNotEmpty()
            if (durSec > 0L && song.durationMs > 0L) {
                val targetSec = song.durationMs / 1_000L
                val diffSec = kotlin.math.abs(durSec - targetSec)
                if (diffSec > 60L) continue
                // Live/节目版本必须接近完整曲长：90~91 秒官方短剪绝不冒充 4 分钟完整现场
                if (targetIsLiveOrProg && (durSec < targetSec * 0.65 || diffSec > maxOf(28L, (targetSec * 0.15).toLong()))) continue
            } else if (targetIsLiveOrProg && durSec in 1L until 60L) continue

            val singerHit = if (song.singer.isBlank()) true
            else SongMatch.allSingersMentioned("$fn $singer", song.singer, versionText) ||
                SongMatch.textMentionsSinger(fn, song.singer, versionText)

            val cp = VersionMatch.programTags(fn)
            val cl = VersionMatch.isLive(fn)
            var sc = 50
            if (singerHit) sc += 45 else if (song.singer.isNotBlank()) sc -= 80

            if (durSec > 0L && song.durationMs > 0L) {
                val diffSec = kotlin.math.abs(durSec - song.durationMs / 1_000L)
                sc += when {
                    diffSec <= 6L -> 30
                    diffSec <= 20L -> 20
                    diffSec <= 40L -> 10
                    else -> 0
                }
            }

            if (tp.isNotEmpty()) {
                sc += if (cp.any { it in tp }) 160 else -250
            } else if (tl) {
                if (cl) sc += 20 else sc -= 30
                if (cp.isNotEmpty()) sc += 40
                if (lowFn.contains("跨年")) sc -= 35
                if (fn.contains("饭拍") || fn.contains("录屏")) sc -= 30
            } else {
                // 录音室版：官方全长 MV 最优先；无官方全长 MV 时优先音综节目现场（尤其时光音乐会），避免乱挑混剪
                val officialStudio = !cl && cp.isEmpty() && song.singer.isNotBlank() && SongMatch.artistMatches(singer, song.singer)
                when {
                    officialStudio -> sc += 80
                    cp.isNotEmpty() -> {
                        sc += 50
                        if ("时光音乐会" in cp) sc += 35
                    }
                    cl -> sc += 10
                }
                if (fn.contains("混剪")) sc -= 30
            }
            if (fn.contains("混剪")) sc -= 30
            if (fn.contains("直拍") || fn.contains("饭拍")) sc -= 40
            out.add(MvCandidate(hash, sc, i, fn, singerHit))
        }
        return out.filter { it.score > 0 }.sortedWith(compareByDescending<MvCandidate> { it.score }.thenBy { it.order })
    }

    /** 拉取某个 mvhash 的清晰度直链（hd → sq → sd 顺序），返回 progressive MKV 列表。 */
    internal fun clipsForMvHash(mvHash: String, song: Song? = null): List<MVResolver.MvClip> {
        val url = "https://m.kugou.com/app/i/mv.php?cmd=100&hash=" +
            URLEncoder.encode(mvHash, "UTF-8") + "&ismp3=1"
        val body = get(url)
        if (song != null) {
            // mv.php 的 timelength（毫秒）才是视频真实片长：个别搜索 duration 虚标，二次拦截 90 秒预告短片
            val tlMs = runCatching { JSONObject(body).optLong("timelength", 0L) }.getOrDefault(0L)
            val versionText = "${song.name} ${song.album}"
            if (tlMs > 0L && song.durationMs > 0L && (VersionMatch.isLive(versionText) || VersionMatch.programTags(versionText).isNotEmpty())) {
                val diff = kotlin.math.abs(tlMs - song.durationMs)
                if (tlMs < song.durationMs * 0.6 || diff > maxOf(30_000L, (song.durationMs * 0.16).toLong())) {
                    DiagLog.i("KUGOU_MV_SHORT_SKIP", "mv.php 实际片长 ${tlMs}ms 与目标 ${song.durationMs}ms 偏差过大，放弃 mvhash=${mvHash.take(8)}")
                    return emptyList()
                }
            }
        }
        return parseMvPlayJson(mvHash, body)
    }

    internal fun parseMvPlayJson(mvHash: String, body: String): List<MVResolver.MvClip> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        if (root.optInt("status", 0) != 1 && root.optInt("errcode", 0) != 0) return emptyList()
        val mvdata = root.optJSONObject("mvdata") ?: return emptyList()
        val result = ArrayList<MVResolver.MvClip>()
        val seenUrls = HashSet<String>()
        // hd（实测 960x540 H.264，1Mbps 低内存友好）优先；sq/sd 作为清晰度兜底
        val qualityOrder = listOf(
            Triple("hd", 960, 540),
            Triple("sq", 1280, 720),
            Triple("sd", 640, 360)
        )
        for ((key, w, h) in qualityOrder) {
            val obj = mvdata.optJSONObject(key) ?: continue
            val down = obj.optString("downurl").orEmpty().ifBlank {
                val backups = obj.optJSONArray("backupdownurl")
                backups?.optString(0).orEmpty()
            }
            if (down.isBlank() || !down.startsWith("http://")) continue
            if (!seenUrls.add(down)) continue
            result.add(
                MVResolver.MvClip(
                    url = down,
                    headers = mapOf("User-Agent" to UA, "Referer" to REFERER),
                    streamKind = MVResolver.StreamKind.PROGRESSIVE_H264,
                    width = w,
                    height = h,
                    quality = obj.optLong("bitrate", 0L).toInt(),
                    cid = mvHash,
                    cacheKey = "kugou_mv_${mvHash}_${key}",
                    sourceTag = "kugou"
                )
            )
        }
        return result
    }
}
