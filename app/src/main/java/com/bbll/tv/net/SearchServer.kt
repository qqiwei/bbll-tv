package com.bbll.tv.net

import android.util.Log
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * 「手机输入 → 电视搜索」用的极简局域网 HTTP 服务。
 *
 * 流程：
 *   1. 电视启动本服务，得到地址 `http://<电视IP>:<port>/t/<一次性口令>/`，画成二维码；
 *   2. 手机扫同一 WiFi 下打开该地址，在网页里输入关键词；
 *   3. 网页 POST 回来，`onSearch` 回调把关键词交给电视端搜索；
 *   4. 电视搜索结果上屏，手机可以继续改词搜索。
 *
 * 只用 JDK 的 ServerSocket，不引任何 HTTP 库；只在搜索页存活（退出即 stop）。
 */
class SearchServer(
    private val onSearch: (String) -> Unit,
    private val onConnect: (String) -> Unit = {},
) {

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var running = false

    /** 实际绑定的端口（0 = 由系统分配）。 */
    var port: Int = 0
        private set

    /** 二维码里带的一次性口令，避免同网段其他设备乱发搜索。 */
    val token: String = randomToken()

    /** 最近一次打开页面的手机 IP，用来在电视上显示「已连接」。 */
    @Volatile
    var clientIp: String? = null
        private set

    val isRunning: Boolean get() = running

    fun start(): Boolean {
        if (running) return true
        return try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(0))
            serverSocket = socket
            port = socket.localPort
            running = true
            acceptThread = Thread({ acceptLoop(socket) }, "bbll-search-http").apply {
                isDaemon = true
                start()
            }
            Log.e("BBLL-SEARCH", "http 服务已启动，端口 $port")
            true
        } catch (e: Exception) {
            Log.e("BBLL-SEARCH", "启动失败: ${e.message}")
            running = false
            runCatching { serverSocket?.close() }
            serverSocket = null
            false
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        Log.e("BBLL-SEARCH", "http 服务已停止")
    }

    /** 手机扫码打开的地址。 */
    fun url(ip: String): String = "http://$ip:$port/t/$token/"

    // ------------------------------------------------------------ 接收/应答

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                break
            }
            Thread({ handle(client) }, "bbll-search-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 8000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]

            var contentLength = 0
            while (true) {
                val header = readLine(input) ?: break
                if (header.isEmpty()) break
                if (header.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = header.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }
            val body = readBody(input, contentLength)

            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "")
            val pagePath = "/t/$token"
            if (path != pagePath && path != "$pagePath/" && path != "$pagePath/search") {
                respond(socket, "403 Forbidden", page(notice = "没有权限：请重新扫描电视上的二维码。"))
                return
            }

            socket.inetAddress?.hostAddress?.let { ip ->
                if (ip.isNotBlank()) {
                    clientIp = ip
                    onConnect(ip)
                }
            }

            if (path.endsWith("/search")) {
                val keyword = (if (method == "POST") formValue(body, "q") else formValue(query, "q"))
                    .trim()
                if (keyword.isBlank()) {
                    respond(socket, "200 OK", page(notice = "关键词是空的，再输入一次。"))
                    return
                }
                respond(
                    socket,
                    "200 OK",
                    page(
                        keyword = keyword,
                        notice = "已发送「${escapeHtml(keyword)}」，结果请看电视。",
                    ),
                )
                onSearch(keyword)
            } else {
                respond(socket, "200 OK", page())
            }
        } catch (e: Exception) {
            Log.e("BBLL-SEARCH", "连接处理失败: ${e.message}")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    private fun readBody(input: InputStream, length: Int): String {
        if (length <= 0) return ""
        val size = length.coerceAtMost(64 * 1024)
        val buffer = ByteArray(size)
        var read = 0
        while (read < size) {
            val n = input.read(buffer, read, size - read)
            if (n <= 0) break
            read += n
        }
        return String(buffer, 0, read, Charsets.UTF_8)
    }

    private fun formValue(form: String, key: String): String {
        if (form.isBlank()) return ""
        for (pair in form.split('&')) {
            val name = pair.substringBefore('=')
            if (name != key) continue
            val raw = pair.substringAfter('=', "")
            return runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        }
        return ""
    }

    private fun respond(socket: Socket, status: String, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: text/html; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out: OutputStream = socket.getOutputStream()
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    private fun page(keyword: String = "", notice: String = ""): String {
        val noticeHtml = if (notice.isBlank()) "" else "<div class=\"notice\">$notice</div>"
        return """
            <!doctype html>
            <html lang="zh-CN"><head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>BBLL TV 搜索</title>
            <style>
              body{background:#11131a;color:#f2f4f8;margin:0;padding:24px;
                   font-family:-apple-system,"PingFang SC","Microsoft YaHei",sans-serif}
              h1{font-size:19px;margin:0 0 6px}
              .sub{color:#9aa3b5;font-size:13px;line-height:1.7;margin:0}
              form{display:flex;gap:8px;margin-top:20px}
              input{flex:1;min-width:0;background:#1e2130;border:1px solid #2c3145;
                    color:#f2f4f8;border-radius:10px;padding:13px 14px;font-size:16px;outline:none}
              input:focus{border-color:#00a1d6}
              button{background:#00a1d6;border:0;color:#fff;border-radius:10px;
                     padding:13px 20px;font-size:16px}
              .notice{background:#1e2130;border-radius:10px;padding:12px 14px;
                      color:#7fdcff;font-size:14px;margin-top:18px;word-break:break-all}
              .foot{color:#6b7385;font-size:12px;line-height:1.7;margin-top:22px}
            </style></head><body>
            <h1>BBLL TV 搜索</h1>
            <p class="sub">在下面输入关键词，点「搜索」，结果会显示在电视上。</p>
            $noticeHtml
            <form method="post" action="./search" accept-charset="utf-8">
              <input name="q" value="${escapeHtml(keyword)}" placeholder="输入视频关键词"
                     autocomplete="off" autocapitalize="off" autofocus required>
              <button type="submit">搜索</button>
            </form>
            <p class="foot">手机要和电视连同一个 WiFi；电视上按 BACK 会关闭这个页面。</p>
            </body></html>
        """.trimIndent()
    }

    companion object {

        private const val TOKEN_CHARS = "abcdefghjkmnpqrstuvwxyz23456789"

        private fun randomToken(): String {
            val random = SecureRandom()
            return buildString(8) {
                repeat(8) { append(TOKEN_CHARS[random.nextInt(TOKEN_CHARS.length)]) }
            }
        }

        /**
         * 电视的局域网 IPv4：优先 wlan / eth，其次任意 site-local。
         * 找不到就返回 null（界面提示检查网络）。
         */
        fun localIpv4(): String? {
            return try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
                val candidates = mutableListOf<Pair<String, Inet4Address>>()
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    val up = runCatching { nif.isUp }.getOrDefault(false)
                    if (!up || runCatching { nif.isLoopback }.getOrDefault(true)) continue
                    val addresses = nif.inetAddresses
                    while (addresses.hasMoreElements()) {
                        val address = addresses.nextElement() as? Inet4Address ?: continue
                        if (address.isLoopbackAddress) continue
                        candidates.add(nif.name.orEmpty() to address)
                    }
                }
                val preferred = candidates.firstOrNull { it.first.startsWith("wlan") }
                    ?: candidates.firstOrNull { it.first.startsWith("eth") }
                    ?: candidates.firstOrNull { it.second.isSiteLocalAddress }
                    ?: candidates.firstOrNull()
                preferred?.second?.hostAddress
            } catch (e: Exception) {
                Log.e("BBLL-SEARCH", "取局域网 IP 失败: ${e.message}")
                null
            }
        }
    }
}
