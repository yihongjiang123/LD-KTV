package com.ld.ktv.cache

import android.content.Context
import com.ld.ktv.data.Song
import com.ld.ktv.net.Http
import com.ld.ktv.source.SongMatch
import com.ld.ktv.source.TrackKind
import com.ld.ktv.util.DiagLog
import com.ld.ktv.util.Network
import com.ld.ktv.util.Prefs
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** 应用私有缓存：统一以「归一化歌手+歌名」身份键绑定，保护当前在播文件与在途 .part。 */
object CacheManager {

    private const val DIR_AUDIO = "audio"
    private const val DIR_LYRIC = "lyric"
    private const val DIR_COVER = "cover"
    private const val MAX_LYRIC_BYTES = 384L * 1024L

    private lateinit var root: File
    private val protectedFiles = java.util.concurrent.CopyOnWriteArraySet<String>()
    private val activeDownloadCalls = ConcurrentHashMap<String, okhttp3.Call>()
    private val activeDownloads: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun init(context: Context) {
        root = File(context.filesDir, "ktv_cache")
        File(root, DIR_AUDIO).mkdirs()
        File(root, DIR_LYRIC).mkdirs()
        File(root, DIR_COVER).mkdirs()
        val marker = File(root, ".cache_schema_v2")
        if (!marker.exists()) {
            runCatching {
                File(root, DIR_AUDIO).listFiles()?.forEach { it.delete() }
                File(root, DIR_LYRIC).listFiles()?.forEach { it.delete() }
                File(root, DIR_COVER).listFiles()?.forEach { it.delete() }
                marker.writeText("2")
            }
        }
        // v2.0.6 一次性清理旧歌词缓存：旧版键不含版本/音轨作用域，Live 与录音棚词互相覆盖；
        // 只清歌词小文件，绝不动音频与封面缓存。
        val lyricMarker = File(root, ".lyric_cache_v3")
        if (!lyricMarker.exists()) {
            runCatching {
                File(root, DIR_LYRIC).listFiles()?.forEach { it.delete() }
                lyricMarker.writeText("3")
            }
        }
    }

    private fun dir(name: String) = File(root, name)

    private fun keyOf(song: Song, suffix: String): String {
        val raw = "${SongMatch.cacheIdentity(song)}|$suffix"
        val md = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        return md.joinToString("") { "%02x".format(it) }
    }

    fun audioFile(song: Song, kind: TrackKind, sourceTag: String = ""): File {
        val suffix = if (sourceTag.isBlank()) kind.name else "${kind.name}_$sourceTag"
        return File(dir(DIR_AUDIO), keyOf(song, suffix) + ".mp3")
    }

    fun lyricFile(song: Song, scope: String = ""): File =
        File(dir(DIR_LYRIC), keyOf(song, if (scope.isBlank()) "lyric" else "lyric_$scope") + ".lrc")
    fun vocalsFile(song: Song): File = File(dir(DIR_AUDIO), keyOf(song, "vocals") + ".wav")
    fun coverFile(song: Song): File = File(dir(DIR_COVER), keyOf(song, "cover") + ".img")

    fun cacheAllowed(context: Context): Boolean {
        if (!Prefs.wifiOnlyCache()) return Network.isOnline(context)
        return Network.isWifi(context)
    }

    fun readLyric(song: Song, scope: String = ""): String? {
        val f = lyricFile(song, scope)
        if (!f.exists()) return null
        if (f.length() <= 0L || f.length() > MAX_LYRIC_BYTES) {
            if (f.length() > MAX_LYRIC_BYTES) runCatching { f.delete() }
            return null
        }
        return runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun writeLyric(song: Song, content: String, scope: String = "") {
        if (content.isBlank() || content.length > MAX_LYRIC_BYTES) return
        runCatching {
            val target = lyricFile(song, scope)
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        }
    }

    fun readCover(song: Song): ByteArray? {
        val f = coverFile(song)
        return if (f.exists() && f.length() in 1..3_000_000L) runCatching { f.readBytes() }.getOrNull() else null
    }

    fun protectFile(file: File) {
        protectedFiles.add(file.absolutePath)
    }

    fun unprotectAll() {
        protectedFiles.clear()
    }

    fun protectedCount(): Int = protectedFiles.size

    fun download(url: String, headers: Map<String, String>, target: File): Boolean {
        if (!activeDownloads.add(target.absolutePath)) return false
        val tmp = File(target.parentFile, target.name + ".part")
        var call: okhttp3.Call? = null
        return try {
            val c = Http.client.newBuilder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(90, java.util.concurrent.TimeUnit.SECONDS)
                .build().newCall(
                    okhttp3.Request.Builder().url(url)
                        .header("User-Agent", Http.UA)
                        .apply { headers.forEach { (k, v) -> header(k, v) } }.build()
                )
            call = c
            activeDownloadCalls[target.absolutePath] = c
            c.execute().use { resp ->
                if (!resp.isSuccessful) return false
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                val body = resp.body ?: return false
                body.byteStream().use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output, 32 * 1024) }
                }
                if (tmp.length() <= 0L || tmp.length() > 80L * 1024 * 1024) {
                    tmp.delete(); return false
                }
                val looksOk = if (target.extension.equals("img", ignoreCase = true)) {
                    !contentType.contains("text/html") && contentType.startsWith("image/")
                } else looksLikeAudio(tmp, contentType)
                if (!looksOk) {
                    tmp.delete(); return false
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) return false
                trimToLimit()
                true
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            false
        } finally {
            call?.let { activeDownloadCalls.remove(target.absolutePath, it) }
            activeDownloads.remove(target.absolutePath)
        }
    }

    /** 内存告警时取消非当前播放保护文件的下载并清理临时文件。 */
    fun cancelNonEssentialDownloads() {
        val entries = activeDownloadCalls.entries.toList()
        for ((path, call) in entries) {
            if (!protectedFiles.contains(path)) runCatching { call.cancel() }
        }
    }

    fun isValidAudio(file: File): Boolean {
        if (!file.exists() || file.length() < 12) return false
        return runCatching {
            java.io.RandomAccessFile(file, "r").use { raf ->
                val h = ByteArray(16)
                val n = raf.read(h)
                if (n < 4) return@use false
                when {
                    h[0] == 0x49.toByte() && h[1] == 0x44.toByte() && h[2] == 0x33.toByte() -> true
                    h[0] == 0x52.toByte() && h[1] == 0x49.toByte() && h[2] == 0x46.toByte() && h[3] == 0x46.toByte() -> true
                    h[0] == 0x66.toByte() && h[1] == 0x4C.toByte() && h[2] == 0x41.toByte() && h[3] == 0x43.toByte() -> true
                    h[0] == 0x4F.toByte() && h[1] == 0x67.toByte() && h[2] == 0x67.toByte() -> true
                    h[0] == 0xFF.toByte() && (h[1].toInt() and 0xE0) == 0xE0 -> true
                    else -> false
                }
            }
        }.getOrDefault(false)
    }

    private fun looksLikeAudio(file: File, contentType: String): Boolean {
        if (contentType.isNotBlank()) {
            if (contentType.contains("text/") || contentType.contains("html") ||
                contentType.contains("json") || contentType.contains("xml") ||
                contentType.contains("javascript") || contentType.contains("x-www-form")
            ) return false
            if (contentType.startsWith("audio/")) return true
        }
        java.io.RandomAccessFile(file, "r").use { raf ->
            val h = ByteArray(2)
            if (raf.read(h) < 2) return false
            val c0 = h[0].toInt().toChar()
            if (c0 == '<' || c0 == '{' || c0 == '[') return false
        }
        return isValidAudio(file)
    }

    fun downloadCover(song: Song, url: String): Boolean {
        if (url.isBlank() || coverFile(song).exists()) return coverFile(song).exists()
        return download(url, emptyMap(), coverFile(song))
    }

    fun totalSize(): Long {
        var sum = 0L
        runCatching {
            root.listFiles()?.forEach { d -> d.listFiles()?.forEach { sum += it.length() } }
        }
        return sum
    }

    fun totalSizeMb(): Long = totalSize() / (1024 * 1024)
    fun limitBytes(): Long = Prefs.cacheLimitMb().toLong() * 1024L * 1024L

    fun trimToLimit() {
        val limit = limitBytes()
        val now = System.currentTimeMillis()
        val files = root.listFiles()?.flatMap { d ->
            d.listFiles()?.filter { f ->
                when {
                    f.name.endsWith(".part") -> !activeDownloads.contains(f.absolutePath.removeSuffix(".part")) &&
                        now - f.lastModified() > 10 * 60_000L
                    f.name.endsWith(".tmp") -> now - f.lastModified() > 60_000L
                    else -> true
                }
            } ?: emptyList()
        } ?: return
        var total = files.sumOf { it.length() }
        if (total <= limit) return
        files.sortedBy { it.lastModified() }.forEach { f ->
            if (total <= limit) return@forEach
            if (protectedFiles.contains(f.absolutePath)) return@forEach
            val len = f.length()
            if (f.delete()) total -= len
        }
        DiagLog.i("CACHE_TRIM", "after=${total / (1024 * 1024)}MB protected=${protectedFiles.size}")
    }

    fun clearAll(): Long {
        val before = totalSize()
        protectedFiles.clear()
        runCatching { root.listFiles()?.forEach { d -> d.listFiles()?.forEach { it.delete() } } }
        return before
    }

    fun touch(file: File) {
        runCatching { file.setLastModified(System.currentTimeMillis()) }
    }
}
