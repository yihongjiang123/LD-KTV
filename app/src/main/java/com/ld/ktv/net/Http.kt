package com.ld.ktv.net

import android.os.Handler
import android.os.Looper
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.net.SocketTimeoutException
import java.nio.charset.Charset
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 统一网络层：元数据请求并发闸门（最多 2 路同时执行，其余排队且带超时）、
 * 小连接池（最多保留 2 个空闲连接）、有界响应体读取、Range 小探针和按任务取消 OkHttp Call。
 */
object Http {

    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    private val metaPermits = Semaphore(2, true)
    private val threadCalls = ThreadLocal<MutableList<Call>?>()

    val client: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 4
            maxRequestsPerHost = 2
        })
        .connectionPool(ConnectionPool(2, 20, TimeUnit.SECONDS))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true) // 允许 OkHttp 对陈旧 keep-alive 连接做一次有限底层恢复；业务层仍各自有界重试
        .build()

    internal fun setCurrentCallList(list: MutableList<Call>?) {
        if (list == null) threadCalls.remove() else threadCalls.set(list)
    }

    /**
     * 直连 API 专用客户端：独立 Dispatcher（不占普通元数据请求的 maxRequests=4 / 单域名 2 并发队列），
     * 避免 MV 搜索、歌词请求把伴奏搜索与取链在 OkHttp 调度队列里饿死。newBuilder 必须基于本客户端而非 client，
     * 否则仍会共享同一个 Dispatcher 队列。
     */
    private val directClient: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply {
            maxRequests = 10
            maxRequestsPerHost = 4
        })
        .connectionPool(ConnectionPool(4, 20, TimeUnit.SECONDS))
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    internal fun directDispatcherForTest(): Dispatcher = directClient.dispatcher

    private fun clientFor(connectMs: Int, readMs: Int, direct: Boolean = false, callTimeoutMs: Int = 0): OkHttpClient {
        val base = if (direct) directClient else client
        val defaultCall = if (direct) {
            (maxOf(connectMs, readMs) + 700).coerceIn(1_200, 6_000)
        } else {
            (maxOf(connectMs, readMs) + 1_500).coerceIn(1_000, 12_000)
        }
        val callCap = if (callTimeoutMs > 0) callTimeoutMs.toLong() else defaultCall.toLong()
        return base.newBuilder()
            .connectTimeout(connectMs.coerceIn(500, 30_000).toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(readMs.coerceIn(500, 30_000).toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(callCap.coerceAtLeast(800L), TimeUnit.MILLISECONDS)
            .build()
    }

    fun get(url: String, headers: Map<String, String> = emptyMap()): String =
        get(url, headers, 5_000, 8_000)

    fun get(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        maxBytes: Int = 2 * 1024 * 1024
    ): String {
        val r = execute(clientFor(connectTimeoutMs, readTimeoutMs), url, headers, "GET", null, maxBytes)
        return String(r.first, bodyCharset(r.second))
    }

    /**
     * 独立直连 GET：不占用全局 2 路 metaPermits（避免 MV/歌词请求把兜底伴奏的搜索与取链饿死排队超时），
     * 仍复用连接池客户端参数、有界读取和当前线程 Call 追踪（可随任务取消）。
     */
    fun getDirect(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        maxBytes: Int = 2 * 1024 * 1024,
        callTimeoutMs: Int = 0
    ): String {
        val rb = Request.Builder().url(url)
        if (!headers.containsKey("User-Agent")) rb.header("User-Agent", UA)
        headers.forEach { (k, v) -> rb.header(k, v) }
        val realCall = clientFor(connectTimeoutMs, readTimeoutMs, direct = true, callTimeoutMs = callTimeoutMs).newCall(rb.build())
        trackCall(realCall)
        try {
            realCall.execute().use { resp ->
                if (!resp.isSuccessful) throw HttpError(resp.code)
                val body = resp.body ?: throw IllegalStateException("empty body")
                val bytes = readLimited(body, maxBytes)
                return String(bytes, bodyCharset(resp.header("Content-Type")))
            }
        } finally {
            untrackCall(realCall)
        }
    }

    fun getResp(url: String, headers: Map<String, String> = emptyMap()): Resp {
        if (!acquirePermit(12_000)) throw SocketTimeoutException("元数据请求排队超时")
        val call = client.newCall(Request.Builder().url(url)
            .header("User-Agent", UA).apply { headers.forEach { (k, v) -> header(k, v) } }.build())
        trackCall(call)
        try {
            call.execute().use { resp ->
                val body = resp.body ?: throw IllegalStateException("empty body")
                val bytes = readLimited(body, 1024 * 1024)
                return Resp(resp.code, String(bytes, bodyCharset(resp.header("Content-Type"))), resp.headers("Set-Cookie"))
            }
        } finally {
            untrackCall(call)
            metaPermits.release()
        }
    }

    fun getBytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray =
        getBytes(url, headers, 5_000, 10_000, 3 * 1024 * 1024)

    fun getBytes(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        maxBytes: Int
    ): ByteArray = execute(clientFor(connectTimeoutMs, readTimeoutMs), url, headers, "GET", null, maxBytes).first

    /** 封面/头像图片专用下载：不占用 metaPermits 元数据许可（避免一屏图片挤死分类/歌词请求）。 */
    fun getImageBytes(url: String, headers: Map<String, String> = emptyMap(), maxBytes: Int = 2 * 1024 * 1024): ByteArray {
        val c = client.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(7, TimeUnit.SECONDS)
            .build()
        val rb = Request.Builder().url(url)
        if (!headers.containsKey("User-Agent")) rb.header("User-Agent", UA)
        headers.forEach { (k, v) -> rb.header(k, v) }
        c.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw HttpError(resp.code)
            val body = resp.body ?: throw IllegalStateException("empty image body")
            return readLimited(body, maxBytes)
        }
    }

    fun postForm(url: String, form: Map<String, String>, headers: Map<String, String> = emptyMap()): String {
        val body = form.entries.joinToString("&") {
            "${java.net.URLEncoder.encode(it.key, "UTF-8")}=${java.net.URLEncoder.encode(it.value, "UTF-8")}"
        }.toRequestBody("application/x-www-form-urlencoded; charset=utf-8".toMediaTypeOrNull())
        val r = execute(client, url, headers, "POST", body, 2 * 1024 * 1024)
        return String(r.first, bodyCharset(r.second))
    }

    /** 视频流 Range 探针独立单路闸门：仍严格串行 1 路，但不占歌词/伴奏/搜索共用的 metaPermits(2路)。 */
    private val probePermits = Semaphore(1, true)

    private fun acquireProbePermit(waitMs: Long): Boolean = try {
        probePermits.tryAcquire(waitMs.coerceIn(200L, 1_200L), TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    /** 只发 Range 0-1023 并读取首 16 字节即关闭，不下载正片。 */
    fun probeMedia(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 2_500): Boolean {
        if (!acquireProbePermit(timeoutMs.toLong())) return false
        var call: Call? = null
        try {
            if (Thread.currentThread().isInterrupted) return false
            val h = LinkedHashMap(headers)
            if (!h.containsKey("User-Agent")) h["User-Agent"] = UA
            h["Range"] = "bytes=0-1023"
            val rb = Request.Builder().url(url)
            h.forEach { (k, v) -> rb.header(k, v) }
            val c = clientFor(1_800, timeoutMs).newCall(rb.build())
            call = c
            trackCall(c)
            c.execute().use { resp ->
                val hostPath = url.substringBefore('?').removePrefix("https://").removePrefix("http://")
                if (resp.code != 200 && resp.code != 206) {
                    com.ld.ktv.util.DiagLog.w("PROBE_FAIL", "http=${resp.code} url=$hostPath")
                    return false
                }
                val body = resp.body ?: run {
                    com.ld.ktv.util.DiagLog.w("PROBE_FAIL", "emptyBody url=$hostPath"); return false
                }
                val ct = resp.header("Content-Type").orEmpty().lowercase()
                if (ct.contains("text/html") || ct.contains("application/json") || ct.contains("xml")) {
                    com.ld.ktv.util.DiagLog.w("PROBE_FAIL", "badContentType=$ct http=${resp.code} url=$hostPath")
                    return false
                }
                val head = ByteArray(16)
                val n = body.byteStream().read(head)
                if (n <= 0) {
                    com.ld.ktv.util.DiagLog.w("PROBE_FAIL", "zeroHead http=${resp.code} ct=$ct url=$hostPath")
                    return false
                }
                if (url.substringBefore('?').endsWith(".m3u8", ignoreCase = true) || ct.contains("mpegurl")) {
                    return String(head, 0, n, Charsets.UTF_8).trimStart().startsWith("#EXTM3U")
                }
                return true
            }
        } catch (t: Throwable) {
            com.ld.ktv.util.DiagLog.w("PROBE_FAIL", "ex=${t.javaClass.simpleName}:${t.message} url=${url.substringBefore('?').take(90)}")
            return false
        } finally {
            call?.let { untrackCall(it) }
            probePermits.release()
        }
    }

    fun queuedMetaRequests(): Int = metaPermits.queueLength
    fun maxMetaInFlight(): Int = 2

    private fun acquirePermit(waitMs: Long): Boolean = try {
        metaPermits.tryAcquire(waitMs.coerceAtLeast(200L), TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private fun trackCall(call: Call) {
        threadCalls.get()?.let { list -> synchronized(list) { list.add(call) } }
    }

    private fun untrackCall(call: Call) {
        threadCalls.get()?.let { list -> synchronized(list) { list.remove(call) } }
    }

    private fun execute(
        c: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        method: String,
        body: RequestBody?,
        maxBytes: Int
    ): Pair<ByteArray, String?> {
        if (!acquirePermit(8_000)) throw SocketTimeoutException("元数据请求排队超时")
        var call: Call? = null
        try {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
            val rb = Request.Builder().url(url)
            if (method == "POST" && body != null) rb.post(body) else rb.get()
            if (!headers.containsKey("User-Agent")) rb.header("User-Agent", UA)
            headers.forEach { (k, v) -> rb.header(k, v) }
            val realCall = c.newCall(rb.build())
            call = realCall
            trackCall(realCall)
            realCall.execute().use { resp ->
                if (!resp.isSuccessful) throw HttpError(resp.code)
                val b = resp.body ?: throw IllegalStateException("empty body")
                return readLimited(b, maxBytes) to resp.header("Content-Type")
            }
        } finally {
            call?.let { untrackCall(it) }
            metaPermits.release()
        }
    }

    private fun bodyCharset(contentType: String?): Charset {
        val m = contentType?.let { Regex("charset=([\\w-]+)", RegexOption.IGNORE_CASE).find(it) }
        return runCatching { if (m != null) Charset.forName(m.groupValues[1]) else Charsets.UTF_8 }
            .getOrDefault(Charsets.UTF_8)
    }

    private fun readLimited(body: okhttp3.ResponseBody, maxBytes: Int): ByteArray {
        val cap = maxBytes.coerceIn(1024, 16 * 1024 * 1024)
        val len = body.contentLength()
        if (len > cap) throw IllegalStateException("响应过大: $len > $cap")
        body.byteStream().use { input ->
            val out = ByteArrayOutputStream(minOf(cap, 32 * 1024))
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > cap) throw IllegalStateException("响应超过大小上限")
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    data class Resp(val code: Int, val body: String, val setCookies: List<String>)
}

/** 轻量异步执行器：核心 3 线程（伴奏/歌词/MV 三路解析各占 1 线程不互排，空闲 15s 自动退出）、有界队列、分组取消。 */
object Async {

    private val threadSeq = AtomicInteger(1)
    private val pool = ThreadPoolExecutor(
        4, 6, 15, TimeUnit.SECONDS,
        ArrayBlockingQueue(64),
        ThreadFactory { r ->
            Thread(r, "ld-async-${threadSeq.getAndIncrement()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }
    ).apply { allowCoreThreadTimeOut(true) }

    // 主池溢出时的备用单线程执行器（守护线程，保证业务任务必达）
    private val fallbackPool = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ld-async-fallback").apply { isDaemon = true }
    }

    private val main = Handler(Looper.getMainLooper())
    private val handles = java.util.concurrent.CopyOnWriteArrayList<TaskHandle>()

    @JvmField
    @Volatile
    var directForTest: Boolean = false

    class TaskHandle internal constructor(
        private val group: String?,
        private val calls: MutableList<Call>,
        private val cancelledFlag: AtomicBoolean,
        private val worker: AtomicReference<Thread>
    ) {
        private var future: FutureTask<*>? = null
        @Volatile var cancelled: Boolean = false
            private set

        internal fun attach(f: FutureTask<*>) {
            future = f
        }

        fun cancel() {
            if (cancelled) return
            cancelled = true
            cancelledFlag.set(true)
            future?.cancel(true)
            future?.let { pool.remove(it) }
            synchronized(calls) {
                calls.forEach { runCatching { it.cancel() } }
                calls.clear()
            }
            worker.get()?.interrupt()
            handles.remove(this)
        }

        fun groupName(): String? = group
    }

    fun <T> run(work: () -> T, onResult: (Result<T>) -> Unit): TaskHandle =
        runInGroup(null, work, onResult)

    fun <T> runInGroup(
        group: String?,
        work: () -> T,
        onResult: (Result<T>) -> Unit
    ): TaskHandle = runInGroup(group, null, work, onResult)

    /** 可指定独立执行器（如长耗时声学对齐专用单线程池），避免长时间任务占满公共 Async 核心线程导致切歌/歌词排队。 */
    fun <T> runInGroup(
        group: String?,
        executor: java.util.concurrent.ExecutorService?,
        work: () -> T,
        onResult: (Result<T>) -> Unit
    ): TaskHandle {
        val calls = ArrayList<Call>(4)
        val cancelledFlag = AtomicBoolean(false)
        val worker = AtomicReference<Thread>()
        val handle = TaskHandle(group, calls, cancelledFlag, worker)
        val realFt = FutureTask<Unit>({
            // 清理同池上一个被取消任务遗留的中断标记，防止后续任务被误抛取消且不回调卡死加载页
            Thread.interrupted()
            if (cancelledFlag.get()) throw CancellationException()
            worker.set(Thread.currentThread())
            Http.setCurrentCallList(calls)
            try {
                val result: Result<T> = try { Result.success(work()) } catch (t: Throwable) {
                    if (cancelledFlag.get()) throw CancellationException()
                    Result.failure(t)
                }
                if (!cancelledFlag.get()) {
                    main.post { if (!cancelledFlag.get()) onResult(result) }
                }
            } catch (_: CancellationException) {
                // 主动切歌取消，不回调旧任务
            } finally {
                Thread.interrupted()
                Http.setCurrentCallList(null)
                handles.remove(handle)
            }
        })
        handle.attach(realFt)
        if (directForTest) {
            Http.setCurrentCallList(calls)
            try {
                val result = try { Result.success(work()) } catch (t: Throwable) { Result.failure(t) }
                onResult(result)
            } finally {
                Http.setCurrentCallList(null)
            }
            return handle
        }
        handles.add(handle)
        try {
            if (executor != null) executor.execute(realFt) else pool.execute(realFt)
        } catch (_: RejectedExecutionException) {
            // 兜底保护：主池瞬时拥挤时转备用守护线程执行，绝不把用户点击触发的业务任务直接丢弃
            try {
                fallbackPool.execute(realFt)
            } catch (t2: Throwable) {
                handles.remove(handle)
                main.post { if (!cancelledFlag.get()) onResult(Result.failure(IllegalStateException("后台任务队列繁忙", t2))) }
            }
        }
        return handle
    }

    fun main(block: () -> Unit) {
        main.post(block)
    }

    fun cancelGroup(group: String) {
        handles.filter { it.groupName() == group }.forEach { it.cancel() }
    }

    fun cancelAll() {
        handles.toList().forEach { it.cancel() }
        handles.clear()
    }

    fun trimForMemory() {
        cancelGroup("background")
        cancelGroup("download")
    }

    fun activeTaskCount(): Int = handles.size
}
