package com.ld.ktv.net

import android.util.Log
import com.ld.ktv.data.Song
import com.ld.ktv.data.SongStore
import com.ld.ktv.play.PlaybackHub
import com.ld.ktv.source.SourceManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 内网扫码点歌服务。
 *
 * 约束（按需求）：
 *  - 只跑在局域网，不依赖任何公网后端；
 *  - 随机端口 + 一次性 token，退出即关；
 *  - 只接受内网来源 IP；
 *  - 状态通过 SSE 实时推送，客户端不支持 SSE 时退化为 2 秒轮询。
 */
class LanWebServer(
    private val onClosed: () -> Unit = {}
) {

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val html by lazy { readAsset("web/index.html") }
    private val sseClients = CopyOnWriteArrayList<Socket>()

    val token: String = randomToken()

    @Volatile
    var port: Int = 0
        private set

    val isRunning: Boolean get() = running.get()

    val url: String get() = "http://${localIpv4()}:$port/?t=$token"

    fun start(): Boolean {
        if (running.get()) return true
        return try {
            val socket = ServerSocket(0)
            serverSocket = socket
            port = socket.localPort
            running.set(true)
            android.util.Log.i("LDKTV_WEB", "url=http://127.0.0.1:$port/?t=$token")
            thread(name = "lan-web-accept", isDaemon = true) { acceptLoop(socket) }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "start failed: ${t.javaClass.simpleName}")
            false
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        sseClients.forEach { runCatching { it.close() } }
        sseClients.clear()
        runCatching { serverSocket?.close() }
        serverSocket = null
        onClosed()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                break
            }
            thread(name = "lan-web-req", isDaemon = true) {
                runCatching { handle(client) }
                runCatching { if (!sseClients.contains(client)) client.close() }
            }
        }
    }

    // ---------------- 请求处理 ----------------

    private fun handle(client: Socket) {
        client.soTimeout = 15000
        if (!isPrivate(client.inetAddress)) {
            respondText(client, 403, "仅限局域网访问")
            return
        }
        val input = BufferedInputStream(client.getInputStream())
        val head = readUntilHeaderEnd(input) ?: return
        val lines = String(head, Charsets.ISO_8859_1).split("\r\n").filter { it.isNotEmpty() }
        val requestLine = lines.firstOrNull() ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val rawPath = parts[1]

        var contentLength = 0
        var chunked = false
        for (line in lines.drop(1)) {
            val lower = line.lowercase()
            if (lower.startsWith("content-length:")) {
                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
            } else if (lower.startsWith("transfer-encoding:") && lower.contains("chunked")) {
                chunked = true
            }
        }

        // 按字节读 body：chunked 的长度是字节数，用字符流读中文会错位卡死
        val bodyBytes = when {
            chunked -> readChunkedBytes(input)
            contentLength > 0 -> readExactly(input, contentLength)
            else -> ByteArray(0)
        }
        val body = String(bodyBytes, Charsets.UTF_8)

        val path = rawPath.substringBefore("?")
        val query = parseQuery(rawPath.substringAfter("?", ""))

        if (!authorized(query)) {
            respondText(client, 401, "链接已失效，请在设备上重新打开扫码点歌")
            return
        }

        try {
            route(client, method, path, query, body)
        } catch (t: Throwable) {
            runCatching {
                respondJson(
                    client,
                    JSONObject().put("ok", false)
                        .put("message", "请求处理失败：" + (t.message ?: t.javaClass.simpleName))
                )
            }
        }
    }

    private fun readUntilHeaderEnd(input: InputStream): ByteArray? {
        val buffer = java.io.ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buffer.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == 13 -> matched + 1
                (matched == 1 || matched == 3) && b == 10 -> matched + 1
                else -> if (b == 13) 1 else 0
            }
            if (matched == 4) break
            if (buffer.size() > 64 * 1024) return null
        }
        return buffer.toByteArray()
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val data = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(data, read, length - read)
            if (n <= 0) break
            read += n
        }
        return if (read == length) data else data.copyOf(read)
    }

    private fun readChunkedBytes(input: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input) ?: break
            val size = sizeLine.trim().substringBefore(";").toIntOrNull(16) ?: break
            if (size <= 0) {
                readAsciiLine(input)
                break
            }
            out.write(readExactly(input, size))
            readAsciiLine(input)
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val buffer = java.io.ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buffer.size() == 0) null else String(buffer.toByteArray(), Charsets.ISO_8859_1)
            if (b == 10) break
            if (b != 13) buffer.write(b)
            if (buffer.size() > 8192) break
        }
        return String(buffer.toByteArray(), Charsets.ISO_8859_1)
    }

    private fun route(
        client: Socket,
        method: String,
        path: String,
        query: Map<String, String>,
        body: String
    ) {
        when {
            method == "GET" && (path == "/" || path == "/index.html") ->
                respond(client, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))

            method == "GET" && path == "/api/state" -> respondJson(client, PlaybackHub.stateJson())

            method == "GET" && path == "/api/events" -> streamEvents(client)

            method == "POST" && path == "/api/search" -> {
                val kw = JSONObject(body).optString("kw").trim()
                val curSrc = SourceManager.current()
                var songs = runCatching { curSrc.search(kw, 30) }.getOrDefault(emptyList())
                if (songs.isEmpty() && curSrc.id == "kugou") {
                    songs = runCatching { SourceManager.get("netease").search(kw, 30) }.getOrDefault(emptyList())
                }
                respondJson(client, JSONObject().put("songs", songsToJson(songs)))
            }

            method == "POST" && path == "/api/source" -> {
                val id = JSONObject(body).optString("id")
                if (SourceManager.ids().contains(id)) {
                    SourceManager.setCurrent(id)
                    respondJson(client, JSONObject().put("ok", true).put("state", PlaybackHub.stateJson()))
                } else {
                    respondJson(client, JSONObject().put("ok", false).put("message", "未知音源"))
                }
            }

            method == "GET" && path == "/api/library" -> {
                val kind = query["kind"] ?: "recent"
                val sourceId = SourceManager.current().id
                val songs = if (kind == "fav") SongStore.favorites(sourceId) else SongStore.recents(sourceId)
                respondJson(client, JSONObject().put("songs", songsToJson(songs)))
            }

            method == "GET" && path == "/api/discover" -> {
                val key = query["key"].orEmpty()
                respondJson(client, JSONObject(discoverJsonForKey(key)))
            }

            method == "POST" && path == "/api/fav" -> {
                val song = parseSong(JSONObject(body))
                val nowFav = if (song == null) false else SongStore.toggleFavorite(song)
                respondJson(client, JSONObject().put("ok", song != null).put("favorite", nowFav))
            }

            method == "POST" && path == "/api/queue/add" -> {
                val song = parseSong(JSONObject(body))
                val res = song?.let { PlaybackHub.orderFromWeb(it) }
                respondJson(
                    client,
                    JSONObject().put("ok", res?.added ?: false)
                        .put("autoPlayed", res?.autoPlayed ?: false)
                        .put("state", PlaybackHub.stateJson())
                )
            }

            method == "POST" && path == "/api/queue/now" -> {
                val song = parseSong(JSONObject(body))
                if (song != null) PlaybackHub.playNow(song)
                respondJson(client, JSONObject().put("ok", song != null).put("state", PlaybackHub.stateJson()))
            }

            method == "POST" && path == "/api/queue/remove" -> {
                val index = JSONObject(body).optInt("index", -1)
                respondJson(client, JSONObject().put("ok", PlaybackHub.removeAt(index)).put("state", PlaybackHub.stateJson()))
            }

            method == "POST" && path == "/api/queue/top" -> {
                val index = JSONObject(body).optInt("index", -1)
                respondJson(client, JSONObject().put("ok", PlaybackHub.moveTop(index)).put("state", PlaybackHub.stateJson()))
            }

            method == "POST" && path == "/api/control" -> {
                val req = JSONObject(body)
                when (req.optString("action")) {
                    "play", "resume" -> if (!PlaybackHub.state.playing) PlaybackHub.togglePlayPause()
                    "pause" -> if (PlaybackHub.state.playing) PlaybackHub.togglePlayPause()
                    "toggle" -> PlaybackHub.togglePlayPause()
                    "next" -> PlaybackHub.skipToNext()
                    "accompaniment" -> PlaybackHub.setAccompaniment(req.optBoolean("value", true))
                    "volume" -> PlaybackHub.setVolume(req.optInt("value", 100))
                    "key" -> PlaybackHub.setKey(req.optInt("value", 0))
                    "retry" -> PlaybackHub.retry()
                    "change_accompaniment" -> PlaybackHub.changeAccompaniment()
                    "exit" -> PlaybackHub.exitPlayback()
                }
                respondJson(client, JSONObject().put("ok", true).put("state", PlaybackHub.stateJson()))
            }

            method == "POST" && path == "/api/exit" -> {
                respondJson(client, JSONObject().put("ok", true))
                stop()
            }

            else -> respondText(client, 404, "页面不存在")
        }
    }

    // ---------------- SSE ----------------

    private fun streamEvents(client: Socket) {
        val out: OutputStream = client.getOutputStream()
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: keep-alive\r\n")
            append("X-Accel-Buffering: no\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.flush()
        sseClients.add(client)

        var last = ""
        var lastSend = System.currentTimeMillis()
        try {
            while (running.get() && !client.isClosed) {
                val snapshot = PlaybackHub.stateJson().toString()
                if (snapshot != last) {
                    out.write("data: $snapshot\n\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                    last = snapshot
                    lastSend = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - lastSend > 15000) {
                    out.write(": ping\n\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    lastSend = System.currentTimeMillis()
                }
                Thread.sleep(700)
            }
        } catch (t: Throwable) {
            // 客户端断开
        } finally {
            sseClients.remove(client)
            runCatching { client.close() }
        }
    }

    // ---------------- 工具 ----------------

    private fun authorized(query: Map<String, String>): Boolean =
        query["t"] == token || query["token"] == token

    private fun parseSong(o: JSONObject): Song? {
        val nested = o.optJSONObject("song") ?: o
        val id = nested.optString("id")
        val name = nested.optString("name")
        if (id.isBlank() || name.isBlank()) return null
        return Song.fromJson(nested)
    }

    private fun songsToJson(songs: List<Song>): JSONArray = JSONArray().apply {
        songs.forEach { put(it.toJson()) }
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split("&").mapNotNull { pair ->
            if (!pair.contains("=")) null else runCatching {
                val k = URLDecoder.decode(pair.substringBefore("="), "UTF-8")
                val v = URLDecoder.decode(pair.substringAfter("="), "UTF-8")
                k to v
            }.getOrNull()
        }.toMap()
    }

    private fun respondJson(client: Socket, json: JSONObject) =
        respond(client, 200, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))

    private fun respondText(client: Socket, code: Int, message: String) =
        respond(client, code, "text/plain; charset=utf-8", message.toByteArray(Charsets.UTF_8))

    private fun respond(client: Socket, code: Int, contentType: String, bytes: ByteArray) {
        val reason = when (code) {
            200 -> "OK"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }
        val header = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        val out = client.getOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    // ---------------- 网页点歌推荐数据（排行榜 / 分类 / 近期热门） ----------------

    private fun discoverJsonForKey(key: String): String {
        val cleanKey = key.ifBlank { "recent_hot" }
        val now = System.currentTimeMillis()
        synchronized(discoverCacheLock) {
            discoverCache[cleanKey]?.let { (ts, cached) ->
                if (now - ts < DISCOVER_CACHE_TTL_MS) return cached
            }
        }
        val json = runCatching {
            when {
                cleanKey == "charts" -> {
                    val lists = arrayOfNulls<List<Song>>(3)
                    val keys = listOf("chart_douyin", "chart_hot", "chart_variety")
                    val threads = keys.mapIndexed { idx, k ->
                        thread(name = "web-chart-$idx", isDaemon = true) { lists[idx] = loadChartSongs(k, 12) }
                    }
                    threads.forEach { runCatching { it.join(12_000L) } }
                    JSONObject()
                        .put("douyin", songsToJson(lists[0] ?: emptyList()))
                        .put("hot", songsToJson(lists[1] ?: emptyList()))
                        .put("variety", songsToJson(lists[2] ?: emptyList()))
                }
                cleanKey == "recent_hot" -> JSONObject().put("songs", songsToJson(loadRecentHot(12)))
                else -> JSONObject().put("songs", songsToJson(loadChartSongs(cleanKey, 12)))
            }.toString()
        }.getOrElse { JSONObject().put("songs", JSONArray()).toString() }
        synchronized(discoverCacheLock) { discoverCache[cleanKey] = now to json }
        return json
    }

    private fun loadRecentHot(limit: Int): List<Song> {
        val cur = SongStore.recents(SourceManager.current().id)
        val ne = if (SourceManager.current().id != "netease") SongStore.recents("netease") else emptyList()
        val merged = LinkedHashMap<String, Song>()
        for (s in cur + ne) merged.putIfAbsent("${s.name}|${s.singer}", s)
        val out = merged.values.take(limit).toMutableList()
        if (out.size < limit) {
            val hot = loadChartSongs("chart_hot", limit)
            for (s in hot) {
                if (out.size >= limit) break
                if (out.none { it.name == s.name && it.singer == s.singer }) out.add(s)
            }
        }
        return out
    }

    private fun loadChartSongs(key: String, limit: Int): List<Song> {
        val spec = chartSpecForKey(key) ?: return emptyList()
        val idList = resolvePlaylistId(spec) ?: return fallbackKeywordSongs(spec.searchKw, limit)
        val idsJson = runCatching {
            val body = Http.getDirect(
                "https://music.163.com/api/v6/playlist/detail?id=$idList",
                neteaseWebHeaders(), 4_000, 6_000
            )
            val root = JSONObject(body)
            val pl = root.optJSONObject("playlist") ?: root.optJSONObject("result") ?: root
            val tids = pl.optJSONArray("trackIds")
            val out = LinkedHashSet<String>()
            if (tids != null) {
                for (i in 0 until tids.length()) {
                    val el = tids.optJSONObject(i)?.optString("id") ?: tids.optString(i)
                    if (!el.isNullOrBlank() && el != "null") out.add(el)
                }
            }
            if (out.isEmpty()) {
                val tr = pl.optJSONArray("tracks")
                for (i in 0 until (tr?.length() ?: 0)) {
                    val sId = tr?.optJSONObject(i)?.optString("id").orEmpty()
                    if (sId.isNotBlank()) out.add(sId)
                }
            }
            out.take(limit * 2).toList()
        }.onFailure { android.util.Log.w("LanWebDiscover", "playlist/detail failed id=$idList: ${it.javaClass.simpleName} ${it.message}") }.getOrDefault(emptyList())
        if (idsJson.isEmpty()) return fallbackKeywordSongs(spec.searchKw, limit)
        val songs = runCatching {
            val body = Http.postForm(
                "https://music.163.com/api/song/detail",
                mapOf("ids" to JSONArray(idsJson).toString()),
                neteaseWebHeaders()
            )
            val arr = JSONObject(body).optJSONArray("songs") ?: return@runCatching emptyList()
            (0 until arr.length()).mapNotNull { i -> parseNeteaseTrack(arr.optJSONObject(i)) }.take(limit)
        }.onFailure { android.util.Log.w("LanWebDiscover", "song/detail failed key=$key: ${it.javaClass.simpleName} ${it.message}") }.getOrDefault(emptyList())
        return if (songs.isNotEmpty()) songs else fallbackKeywordSongs(spec.searchKw, limit)
    }

    internal data class ChartSpec(
        val idHint: String?,
        val searchKw: String,
        val matchKeywords: List<String>,
        val fallbackSongKw: String
    )

    private fun chartSpecForKey(key: String): ChartSpec? = when {
        key == "chart_douyin" -> ChartSpec("2250011882", "抖音热歌排行榜", listOf("抖音"), "抖音热门歌曲")
        key == "chart_hot" -> ChartSpec("3778678", "热歌榜", listOf("热歌榜"), "热门歌曲")
        key == "chart_variety" -> ChartSpec("18251269059", "热门综艺歌曲", listOf("综艺", "歌手"), "歌手 现场 Live")
        key == "chart_soar" -> ChartSpec("19723756", "飙升榜", listOf("飙升"), "热门新歌")
        key.startsWith("cat_") -> when (val tag = key.removePrefix("cat_")) {
            "怀旧" -> ChartSpec("430078393", "怀旧经典歌曲", listOf("怀旧", "经典老歌"), "怀旧经典歌曲")
            "伤感" -> ChartSpec("10085528215", "伤感歌曲", listOf("伤感"), "伤感歌曲")
            "经典" -> ChartSpec("988690134", "经典老歌", listOf("经典老歌", "经典"), "经典老歌")
            "流行" -> ChartSpec(null, "华语流行歌曲精选", listOf("流行"), "华语流行歌曲")
            "粤语" -> ChartSpec(null, "粤语经典歌曲", listOf("粤语"), "粤语经典歌曲")
            "摇滚" -> ChartSpec(null, "摇滚经典歌曲", listOf("摇滚"), "摇滚歌曲")
            "民谣" -> ChartSpec(null, "民谣歌曲精选", listOf("民谣"), "民谣歌曲")
            "影视" -> ChartSpec(null, "经典影视主题曲", listOf("影视", "主题曲"), "影视主题曲")
            "说唱" -> ChartSpec(null, "中文说唱歌曲", listOf("说唱"), "中文说唱")
            else -> ChartSpec(null, tag, listOf(tag), tag)
        }
        else -> null
    }

    private fun resolvePlaylistId(spec: ChartSpec): String? {
        spec.idHint?.let { return it }
        val cacheK = "pl_" + spec.searchKw
        val now = System.currentTimeMillis()
        synchronized(discoverCacheLock) {
            plIdCache[cacheK]?.let { (ts, id) -> if (now - ts < DISCOVER_CACHE_TTL_MS) return id }
        }
        val id = runCatching {
            val kw = java.net.URLEncoder.encode(spec.searchKw, "UTF-8")
            val body = Http.getDirect(
                "https://music.163.com/api/search/get?s=$kw&type=1000&limit=10&offset=0",
                neteaseWebHeaders(), 4_000, 6_000
            )
            val pls = JSONObject(body).optJSONObject("result")?.optJSONArray("playlists")
            if (pls == null || pls.length() == 0) null else {
                var chosen: JSONObject? = null
                for (i in 0 until pls.length()) {
                    val p = pls.optJSONObject(i) ?: continue
                    if (spec.matchKeywords.any { p.optString("name").contains(it) }) { chosen = p; break }
                }
                (chosen ?: pls.optJSONObject(0))?.optLong("id", 0L)?.takeIf { it > 0L }?.toString()
            }
        }.getOrNull()
        if (id != null) synchronized(discoverCacheLock) { plIdCache[cacheK] = now to id }
        return id
    }

    private fun fallbackKeywordSongs(kw: String, limit: Int): List<Song> = runCatching {
        SourceManager.get("netease").search(kw, limit).take(limit)
    }.getOrDefault(emptyList())

    private fun parseNeteaseTrack(o: JSONObject?): Song? {
        if (o == null) return null
        val id = o.optString("id")
        val name = o.optString("name")
        if (id.isBlank() || id == "0" || name.isBlank()) return null
        val artists = o.optJSONArray("artists") ?: o.optJSONArray("ar")
        val singers = LinkedHashSet<String>()
        for (i in 0 until (artists?.length() ?: 0)) {
            val n = artists?.optJSONObject(i)?.optString("name").orEmpty()
            if (n.isNotBlank()) singers.add(n)
        }
        val albumObj = o.optJSONObject("al") ?: o.optJSONObject("album")
        val album = albumObj?.optString("name").orEmpty()
        val dur = o.optLong("dt", 0L).takeIf { it > 0L } ?: o.optLong("duration", 0L)
        val pic = albumObj?.optString("picUrl")?.takeIf { it.startsWith("http") }?.replace("http://", "https://")
        return Song(
            sourceId = "netease", id = id, name = name,
            singer = singers.joinToString("、"), album = album, durationMs = dur,
            extra = if (pic != null) mapOf("picUrl" to pic) else emptyMap()
        )
    }

    private fun neteaseWebHeaders(): Map<String, String> {
        val cookie = runCatching { com.ld.ktv.util.CookieVault.load("netease") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: "appver=2.0.2"
        return mapOf(
            "Referer" to "https://music.163.com/",
            "Origin" to "https://music.163.com",
            "Cookie" to cookie
        )
    }

    private fun readAsset(path: String): String = runCatching {
        com.ld.ktv.KtvApp.instance.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrElse {
        "<!doctype html><meta charset=\"utf-8\"><h1>LD KTV</h1><p>页面加载失败</p>"
    }

    private fun isPrivate(address: InetAddress): Boolean {
        if (address.isLoopbackAddress) return true
        if (address is Inet4Address) {
            val b = address.address.map { it.toInt() and 0xFF }
            if (b[0] == 10) return true
            if (b[0] == 192 && b[1] == 168) return true
            if (b[0] == 172 && b[1] in 16..31) return true
            return false
        }
        return address.isSiteLocalAddress
    }

    companion object {
        private const val TAG = "LanWebServer"
        private const val DISCOVER_CACHE_TTL_MS = 10 * 60 * 1_000L
        private val discoverCacheLock = Any()
        private val discoverCache = HashMap<String, Pair<Long, String>>()
        private val plIdCache = HashMap<String, Pair<Long, String>>()

        private fun randomToken(): String {
            val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
            return (1..24).map { chars.random() }.joinToString("")
        }

        fun localIpv4(): String = try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { it.isSiteLocalAddress }
                ?.hostAddress ?: "127.0.0.1"
        } catch (t: Throwable) {
            "127.0.0.1"
        }
    }
}
