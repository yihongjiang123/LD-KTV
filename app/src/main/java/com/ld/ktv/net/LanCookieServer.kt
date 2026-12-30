package com.ld.ktv.net

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 局域网 Cookie 填写页。
 *
 * 约束：
 *  - 只监听局域网地址、只接受内网来源 IP；
 *  - 局域网内可直接访问，不再带一次性 token（点歌台网页的 token 校验另在 LanWebServer）；
 *  - 填完立即关闭，并有超时兜底（默认 5 分钟）；
 *  - 不写入任何日志内容，只记录状态。
 */
class LanCookieServer(
    private val sourceLabel: String,
    private val onCookie: (String) -> Unit,
    private val onClosed: () -> Unit = {},
    /**
     * 可选：同步校验并保存。成功返回昵称（Result.success），失败返回 Result.failure(带原因)。
     * 传入后：失败时页面直接报错并保留表单可原地重填，不关闭服务；成功后才回成功页并关闭服务。
     */
    private val verifyAndSave: ((String) -> Result<String>)? = null
) {

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    val isRunning: Boolean get() = running.get()
    var port: Int = 0
        private set

    val url: String
        get() = "http://${localIpv4()}:$port/"

    fun start(): Boolean {
        return try {
            val socket = ServerSocket(0)
            serverSocket = socket
            port = socket.localPort
            running.set(true)
            thread(name = "lan-cookie-server") { loop(socket) }
            thread(name = "lan-cookie-timeout") {
                Thread.sleep(TIMEOUT_MS)
                stop()
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "start failed: ${t.javaClass.simpleName}")
            false
        }
    }

    fun stop() {
        if (running.compareAndSet(true, false)) {
            runCatching { serverSocket?.close() }
            onClosed()
        }
    }

    private fun loop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                break
            }
            runCatching { handle(client) }
            runCatching { client.close() }
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = 25_000
        if (!isPrivate(client.inetAddress)) {
            respond(client, 403, "仅限局域网访问", "请使用与电视同一 WiFi 的手机访问。")
            return
        }
        val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
        val requestLine = reader.readLine() ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 3) return
        val method = parts[0].uppercase()
        val path = parts[1]

        var contentLength = 0
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.lowercase().startsWith("content-length:")) {
                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
            }
        }

        val uri = path.substringBefore("?")

        when {
            method == "GET" && (uri == "/" || uri == "/index.html") ->
                respond(client, 200, "填写 Cookie", hintFor(sourceLabel), form = true)
            method == "POST" && uri == "/fill" -> {
                val body = readBody(reader, contentLength)
                val form = parseQuery(body)
                val cookie = (form["cookie"] ?: "").trim()
                val verifier = verifyAndSave
                if (verifier != null) {
                    val result = runCatching { verifier(cookie) }
                        .getOrElse { Result.failure(IllegalArgumentException("提交内容异常，请重新粘贴 Cookie")) }
                    val nickname = result.getOrNull()
                    if (nickname != null) {
                        respond(
                            client, 200, "登录成功",
                            "<p style=\"color:#7CE495;font-size:16px\">✔ 校验通过：${esc(nickname)}</p>" +
                                "<p>Cookie 已保存到电视本机并生效，电视会自动返回。你现在可以关闭本页面。</p>"
                        )
                        thread(name = "lan-cookie-close") {
                            Thread.sleep(600L)
                            stop()
                        }
                    } else {
                        val reason = result.exceptionOrNull()?.message ?: "Cookie 校验未通过，请检查是否已登录酷狗后再复制完整 Cookie"
                respond(
                    client, 200, "校验未通过",
                    hintFor(sourceLabel),
                    form = true,
                    errorBanner = "<div class=\"err\">✘ 校验未通过：${esc(reason)}</div>",
                    oldCookie = cookie
                )
                return
                    }
                    return
                }
                if (cookie.isEmpty()) {
                    respond(client, 400, "内容为空", "请粘贴完整的 Cookie 后重新提交。")
                    return
                }
                onCookie(cookie)
                respond(client, 200, "填写完成", "Cookie 已提交到电视本机，校验结果请以电视屏幕显示为准。")
                stop()
            }
            else -> respond(client, 404, "页面不存在", "")
        }
    }

    private fun readBody(reader: BufferedReader, length: Int): String {
        if (length <= 0) return ""
        val buf = CharArray(length)
        var read = 0
        while (read < length) {
            val n = reader.read(buf, read, length - read)
            if (n <= 0) break
            read += n
        }
        return String(buf, 0, read)
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split("&").mapNotNull { pair ->
            if (!pair.contains("=")) null else {
                val k = URLDecoder.decode(pair.substringBefore("="), "UTF-8")
                val v = URLDecoder.decode(pair.substringAfter("="), "UTF-8")
                k to v
            }
        }.toMap()
    }

    private fun respond(
        client: Socket,
        code: Int,
        title: String,
        body: String,
        form: Boolean = false,
        errorBanner: String = "",
        oldCookie: String = ""
    ) {
        val content = if (form) formBody(body, errorBanner, oldCookie) else body
        val html = """
            <!doctype html><html lang="zh"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>$title · LD KTV</title>
            <style>
            body{margin:0;background:#0E1116;color:#F5F7FA;font-family:-apple-system,"PingFang SC",sans-serif;padding:24px}
            h1{font-size:20px;margin:0 0 12px;color:#4FC3F7}
            p{color:#9AA5B1;font-size:14px;line-height:1.6}
            textarea{width:100%;height:180px;background:#171B22;border:1px solid #2A3340;border-radius:12px;color:#F5F7FA;padding:12px;font-size:13px;box-sizing:border-box}
            button{margin-top:16px;width:100%;height:48px;border:0;border-radius:24px;background:#4FC3F7;color:#0E1116;font-size:16px;font-weight:600}
            .err{background:#3A1C22;border:1px solid #FF6B6B;color:#FFB3B3;border-radius:12px;padding:12px;margin-bottom:14px;font-size:14px;line-height:1.5}
            </style></head><body>
            <h1>$title</h1>
            $content
            </body></html>
            """.trimIndent()
        writeResponse(client, code, html)
    }

    private fun esc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun hintFor(label: String): String {
        if (label.contains("酷狗")) {
            return """
            <p>音源：$label（支持酷狗豪华 VIP Cookie 解锁会员曲与伴奏）。电脑取 Cookie 方法：<br>
            1. 电脑浏览器打开 <b>www.kugou.com</b>，确认右上角已登录你的豪华 VIP 账号；<br>
            2. 按 <b>F12</b> → <b>Network（网络）</b> → 按 F5 刷新页面 → 随便点一个 kugou.com 请求 → <b>Request Headers</b> → 复制 <b>Cookie:</b> 后面整串；<br>
            3. 粘贴到下面点提交。电视会自动验证 VIP 曲能否解锁，通过才保存。<br>
            <span style="color:#FFD166">提示：KuGoo 一长串里的 t= 就是登录凭证，程序会自动拆出来，整串粘贴即可；也支持 Cookie: 前缀、Application Cookies 表格复制、Cookie-Editor JSON。校验失败本页可直接重填，不用回电视重新生成链接。</span></p>
            """.trimIndent()
        }
        return """
            <p>音源：$label。正确取法（电脑浏览器）：<br>
            1. 打开 <b>music.163.com</b> 并登录；<br>
            2. 按 F12 → Network → 随便点一个请求 → Request Headers → 复制 <b>Cookie:</b> 后面的整串；<br>
            3. 粘贴到下面。Cookie 里应能看到 <b>MUSIC_U=</b> 字段，否则说明没登录。<br>
            <span style="color:#FFD166">注意：从 Application → Cookies 面板全选复制、多行、带 Cookie: 前缀都可以，程序会自动解析。</span></p>
        """.trimIndent()
    }

    private fun formBody(hint: String, errorBanner: String = "", oldCookie: String = ""): String {
        val ph = if (hint.contains("酷狗")) "Cookie: KuGoo=...; KugooID=...; kg_mid=...（整串粘贴即可）" else "MUSIC_U=...; ...（整串粘贴即可）"
        return """
        $errorBanner
        $hint
        <form method="POST" action="/fill">
          <textarea name="cookie" placeholder="$ph">${esc(oldCookie)}</textarea>
          <button type="submit">校验并保存到电视</button>
        </form>
        """.trimIndent()
    }

    private fun writeResponse(client: Socket, code: Int, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $code OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n" +
            "Cache-Control: no-store\r\n\r\n"
        val out: OutputStream = client.getOutputStream()
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun isPrivate(address: InetAddress): Boolean {
        if (address.isLoopbackAddress) return true
        if (address is Inet4Address) {
            val b = address.address.map { it.toInt() and 0xFF }
            if (b[0] == 10) return true
            if (b[0] == 192 && b[1] == 168) return true
            if (b[0] == 172 && b[1] in 16..31) return true
            if (b[0] == 169 && b[1] == 254) return false
            return false
        }
        return address.isSiteLocalAddress
    }

    companion object {
        private const val TAG = "LanCookieServer"
        private const val TIMEOUT_MS = 5 * 60 * 1000L

        /** 取本机局域网 IPv4 地址，用于在电视上显示访问地址。 */
        fun localIpv4(): String {
            return try {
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
}
