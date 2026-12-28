package app.panda.tv.shortline

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 短剧技术预览线路的本机媒体出口（§4.12）。
 *
 * 只监听 `127.0.0.1` 的一个临时端口、只接受 `GET /proxy?t=<令牌>`，与 `PlaybackService` 对 TVBox
 * 本机代理直链的放行规则（`http://127.0.0.1:<port>/proxy`）一致，因此两条内置线路的输出无需改动播放层。
 *
 * 两种上游：
 *  - 转发模式（A 内置内核）：把 `Range` 转到内核 `/stream?...&api_key=...`，原样回传状态行、响应头与字节；
 *  - 文件模式（B 本机解密）：按 `Range` 返回解密后的明文 MP4 临时文件（206 分段）。
 *
 * 令牌只在本进程内有意义，不持久化、不展示、不写日志。
 */
class ShortLineLocalMediaServer {

    private data class Target(val upstreamUrl: String? = null, val file: File? = null)

    private val targets = ConcurrentHashMap<String, Target>()
    @Volatile private var socket: ServerSocket? = null
    @Volatile private var workers: ExecutorService? = null
    @Volatile private var portValue: Int = 0
    private val seq = AtomicInteger(0)

    val port: Int get() = portValue

    @Synchronized
    fun ensureStarted(): Int {
        val cur = socket
        if (cur != null && !cur.isClosed) return portValue
        val server = ServerSocket(0, 24, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newFixedThreadPool(6) { runnable ->
            Thread(runnable, "shortline-media").apply { isDaemon = true }
        }
        socket = server
        workers = pool
        portValue = server.localPort
        Thread({ acceptLoop(server, pool) }, "shortline-media-accept").apply { isDaemon = true }.start()
        return portValue
    }

    /** 登记一条转发目标（A 内核流的本机 URL），返回播放层可用的本机代理地址。 */
    fun registerUpstream(upstreamUrl: String): String {
        val p = ensureStarted()
        val token = "a" + seq.incrementAndGet()
        targets[token] = Target(upstreamUrl = upstreamUrl)
        if (targets.size > MAX_TARGETS) trim()
        return "http://127.0.0.1:$p/proxy?t=$token"
    }

    /** 登记一个本机明文文件（B 解密产物），返回播放层可用的本机代理地址。 */
    fun registerFile(file: File): String {
        val p = ensureStarted()
        val token = "b" + seq.incrementAndGet()
        targets[token] = Target(file = file)
        if (targets.size > MAX_TARGETS) trim()
        return "http://127.0.0.1:$p/proxy?t=$token"
    }

    fun clearUpstreams() {
        targets.entries.removeAll { it.value.upstreamUrl != null }
    }

    @Synchronized
    fun stop() {
        runCatching { socket?.close() }
        socket = null
        workers?.shutdownNow()
        workers = null
        portValue = 0
        targets.clear()
    }

    private fun trim() {
        // 只清最旧的转发项；文件项由解密缓存持有，数量本身受短期缓存上限约束。
        val removable = targets.entries.filter { it.value.upstreamUrl != null }.take(64)
        removable.forEach { targets.remove(it.key) }
    }

    private fun acceptLoop(server: ServerSocket, pool: ExecutorService) {
        while (!server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: Exception) {
                break
            }
            try {
                pool.execute { handle(client) }
            } catch (_: Exception) {
                runCatching { client.close() }
            }
        }
    }

    private data class Request(val method: String, val path: String, val query: Map<String, String>, val range: String?)

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 8000
            val input = BufferedInputStream(client.getInputStream())
            val out = BufferedOutputStream(client.getOutputStream())
            val req = readRequest(input)
            if (req == null) {
                respondText(out, 400, "Bad Request", "bad request".toByteArray())
                return
            }
            if (req.method != "GET" && req.method != "HEAD") {
                respondText(out, 405, "Method Not Allowed", ByteArray(0))
                return
            }
            if (req.path != "/proxy") {
                respondText(out, 404, "Not Found", ByteArray(0))
                return
            }
            val target = req.query["t"]?.let { targets[it] }
            if (target == null) {
                respondText(out, 404, "Not Found", ByteArray(0))
                return
            }
            if (target.file != null) serveFile(out, req, target.file) else serveUpstream(out, req, target.upstreamUrl.orEmpty())
            out.flush()
        } catch (_: Exception) {
        } finally {
            runCatching { client.close() }
        }
    }

    private fun serveUpstream(out: OutputStream, req: Request, url: String) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = if (req.method == "HEAD") "HEAD" else "GET"
            connectTimeout = 8000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("Accept-Encoding", "identity")
            req.range?.let { setRequestProperty("Range", it) }
        }
        try {
            val code = conn.responseCode
            val stream: InputStream? = if (code in 200..299) conn.inputStream else conn.errorStream
            val head = StringBuilder("HTTP/1.1 ").append(code).append(' ').append(statusText(code)).append("\r\n")
            conn.contentType?.let { head.append("Content-Type: ").append(it).append("\r\n") }
            conn.getHeaderField("Content-Range")?.let { head.append("Content-Range: ").append(it).append("\r\n") }
            conn.getHeaderField("Content-Length")?.let { head.append("Content-Length: ").append(it).append("\r\n") }
            conn.getHeaderField("Accept-Ranges")?.let { head.append("Accept-Ranges: ").append(it).append("\r\n") }
            if (conn.getHeaderField("Accept-Ranges") == null) head.append("Accept-Ranges: bytes\r\n")
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (req.method != "HEAD" && stream != null) {
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
            }
            runCatching { stream?.close() }
        } finally {
            conn.disconnect()
        }
    }

    private fun serveFile(out: OutputStream, req: Request, file: File) {
        if (!file.isFile) {
            respondText(out, 404, "Not Found", ByteArray(0))
            return
        }
        val total = file.length()
        var start = 0L
        var end = total - 1
        var partial = false
        val range = req.range
        if (!range.isNullOrBlank()) {
            val m = RANGE_RE.find(range)
            if (m == null) {
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                return
            }
            partial = true
            val a = m.groupValues[1]
            val b = m.groupValues[2]
            if (a.isEmpty()) {
                // bytes=-N：最后 N 字节
                val suffix = b.toLongOrNull() ?: 0L
                start = (total - suffix).coerceAtLeast(0L)
            } else {
                start = a.toLongOrNull() ?: 0L
                end = if (b.isEmpty()) total - 1 else (b.toLongOrNull() ?: (total - 1)).coerceAtMost(total - 1)
            }
            if (start > end || start >= total) {
                out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                return
            }
        }
        val length = end - start + 1
        val head = StringBuilder()
        if (partial) head.append("HTTP/1.1 206 Partial Content\r\n") else head.append("HTTP/1.1 200 OK\r\n")
        head.append("Content-Type: video/mp4\r\n")
        head.append("Accept-Ranges: bytes\r\n")
        if (partial) head.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(total).append("\r\n")
        head.append("Content-Length: ").append(length).append("\r\n")
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        if (req.method == "HEAD") return
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(16 * 1024)
            var left = length
            while (left > 0) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n <= 0) break
                out.write(buf, 0, n)
                left -= n
            }
        }
    }

    private fun respondText(out: OutputStream, code: Int, message: String, body: ByteArray) {
        val head = "HTTP/1.1 $code $message\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun readRequest(input: BufferedInputStream): Request? {
        val line = readLine(input) ?: return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val target = parts[1]
        val path = target.substringBefore('?')
        val query = HashMap<String, String>()
        val qs = target.substringAfter('?', "")
        if (qs.isNotEmpty()) {
            for (pair in qs.split('&')) {
                val idx = pair.indexOf('=')
                val k = if (idx >= 0) pair.substring(0, idx) else pair
                val v = if (idx >= 0) pair.substring(idx + 1) else ""
                query[decode(k)] = decode(v)
            }
        }
        var range: String? = null
        while (true) {
            val header = readLine(input) ?: break
            if (header.isEmpty()) break
            val idx = header.indexOf(':')
            if (idx > 0 && header.substring(0, idx).trim().equals("range", ignoreCase = true)) {
                range = header.substring(idx + 1).trim()
            }
        }
        return Request(method, path, query, range)
    }

    private fun decode(value: String): String = runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length > 8 * 1024) return null
            sb.append(c.toChar())
        }
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        416 -> "Range Not Satisfiable"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        else -> "OK"
    }

    companion object {
        private const val MAX_TARGETS = 512
        private val RANGE_RE = Regex("bytes=(\\d*)-(\\d*)")
    }
}
