package app.panda.tv.shortline

import android.content.Context
import android.util.Log
import app.panda.tv.model.Json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.fellow99.nodebridge.NodeRuntime
import org.fellow99.nodebridge.NodeRuntimeOptions
import org.fellow99.nodebridge.ProcessMode
import org.fellow99.nodebridge.StartResult
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/** 内置内核（A / hongguo-web）返回体的纯解析（可 JVM 单测）。 */
object ShortLineKernelParser {

    fun parseSearch(body: String): List<ShortLineItem> {
        val root = runCatching { Json.parseObject(body) }.getOrNull() ?: return emptyList()
        return Json.list(root["results"]).mapNotNull { raw ->
            val row = Json.row(raw)
            val id = Json.text(row["series_id"])?.trim().orEmpty()
            val title = Json.text(row["title"])?.trim().orEmpty()
            if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
            ShortLineItem(
                id = id,
                title = title,
                cover = Json.text(row["cover"]) ?: Json.text(row["horiz_cover"]) ?: "",
                year = null,
                episodes = Json.positiveInt(row["episode_cnt"]) ?: 0,
            )
        }
    }

    /** 分集列表：按上游 `index` 升序，集号取排序后的位置（1 起），返回 `第N集 -> vid`。 */
    fun episodeVids(body: String): List<String> {
        val root = runCatching { Json.parseObject(body) }.getOrNull() ?: return emptyList()
        val rows = Json.list(root["episodes"]).map { Json.row(it) }
        val sorted = rows.sortedBy { (it["index"] as? Number)?.toLong() ?: 0L }
        return sorted.map { Json.text(it["vid"])?.trim().orEmpty() }
    }

    fun parseDetail(seriesId: String, body: String): ShortLineDetail {
        val root = runCatching { Json.parseObject(body) }.getOrNull() ?: throw ShortLineException("详情返回格式错误", lineLevel = false)
        val meta = Json.row(root["meta"])
        val rows = Json.list(root["episodes"]).map { Json.row(it) }
        val sorted = rows.sortedBy { (it["index"] as? Number)?.toLong() ?: 0L }
        val episodes = sorted.mapIndexed { i, row ->
            val number = i + 1
            val title = Json.text(row["title"])?.trim().orEmpty()
            ShortLineEpisode(number = number, label = title.ifEmpty { "第${number}集" })
        }
        val title = Json.text(meta["title"])?.trim().orEmpty().ifEmpty { seriesId }
        val cover = Json.text(meta["cover"])?.trim().orEmpty()
        return ShortLineDetail(id = seriesId, title = title, cover = cover, episodes = episodes)
    }
}

/**
 * 本机直连 A（内置内核，§4.12）：随 APK 打包 `hongguo-web` 纯 JS 内核 + `node-bridge` / `node-runtime`，
 * 首次使用时在电视本机起 `127.0.0.1:<port>`，完成签名、匿名设备身份轮换与 CENC 解密，直出明文 MP4 206。
 *
 * 播放地址统一经 [ShortLineLocalMediaServer] 转发到 `/proxy`（播放层认可的本机代理形态）；
 * 内核的 `api_key` 只在本进程内拼到转发地址，不写设置、不进界面。
 */
class ShortLineLocalKernel(
    private val context: Context,
    private val mediaServer: ShortLineLocalMediaServer,
    private val nodePort: Int = DEFAULT_PORT,
    private val clock: () -> Long = System::currentTimeMillis,
) : ShortLineSource {

    override val key: ShortLineKey = ShortLineKey.LOCAL_A

    private val base: String get() = "http://127.0.0.1:$nodePort"
    private val startLock = Mutex()
    @Volatile private var ready = false
    @Volatile private var apiKey: String = ""
    private val vids = ConcurrentHashMap<String, List<String>>()
    private val details = ConcurrentHashMap<String, ShortLineDetail>()

    override suspend fun probe(): Boolean = withContext(Dispatchers.IO) {
        try {
            ensureStarted()
            val res = request("$base/health", timeoutMs = 8_000)
            res.first == 200
        } catch (t: Throwable) {
            Log.i(TAG, "[shortline] kernel probe fail: ${t.message}")
            false
        }
    }

    override suspend fun search(keyword: String, page: Int): List<ShortLineItem> = withContext(Dispatchers.IO) {
        ensureStarted()
        val offset = ((page.coerceAtLeast(1)) - 1) * PAGE_SIZE
        val url = "$base/search?q=${enc(keyword)}&limit=$PAGE_SIZE&offset=$offset"
        val (code, body) = request(auth(url), timeoutMs = 15_000)
        if (code !in 200..299) throw ShortLineException("内核搜索失败 HTTP $code", lineLevel = true)
        ShortLineKernelParser.parseSearch(body)
    }

    override suspend fun detail(id: String): ShortLineDetail = withContext(Dispatchers.IO) {
        details[id]?.let { return@withContext it }
        ensureStarted()
        val (code, body) = request(auth("$base/episodes?series_id=${enc(id)}"), timeoutMs = 15_000)
        if (code !in 200..299) throw ShortLineException("内核分集失败 HTTP $code", lineLevel = true)
        val detail = ShortLineKernelParser.parseDetail(id, body)
        vids[id] = ShortLineKernelParser.episodeVids(body)
        details[id] = detail
        detail
    }

    override suspend fun play(id: String, episode: Int): ShortLinePlay = withContext(Dispatchers.IO) {
        ensureStarted()
        val list = vids[id] ?: run {
            detail(id)
            vids[id].orEmpty()
        }
        val vid = list.getOrNull(episode - 1).orEmpty()
        if (vid.isEmpty()) throw ShortLineException("第${episode}集不可播", lineLevel = false)
        // 起播前先探一小段：内核在无 ffmpeg 时对 ByteVC2 整集返回 415（内容级失败，不换线路）。
        val head = request("$base/stream?vid=${enc(vid)}&api_key=${enc(apiKey)}", timeoutMs = 12_000, range = "bytes=0-1")
        if (head.first !in 200..206) {
            Log.i(TAG, "[shortline] kernel stream reject vid=$vid http=${head.first}")
            throw ShortLineException("该集编码暂不可播（HTTP ${head.first}）", lineLevel = false)
        }
        val upstream = "$base/stream?vid=${enc(vid)}&api_key=${enc(apiKey)}"
        ShortLinePlay(url = mediaServer.registerUpstream(upstream), format = "mp4")
    }

    /** 释放本机内核（进程退出 / 停用线路时调用）。 */
    fun shutdown() {
        ready = false
        apiKey = ""
        runCatching { NodeRuntime.getInstance(context.applicationContext).shutdown("shortline-stop") }
    }

    private suspend fun ensureStarted() {
        if (ready && healthOk()) return
        startLock.withLock {
            if (ready && healthOk()) return
            val t0 = clock()
            val runtime = NodeRuntime.getInstance(context.applicationContext)
            if (!runtime.nativeAvailable) {
                throw ShortLineException("内置内核不可用（${runtime.nativeLoadError.orEmpty().take(80)}）", lineLevel = true)
            }
            val env = HashMap<String, String>()
            env["PORT"] = nodePort.toString()
            env["BIND_HOST"] = "127.0.0.1"
            env["HONGGUO_TRANSCODE"] = "auto"
            env["HONGGUO_DOWNLOAD_DIR"] = File(context.filesDir, "hg-download").absolutePath
            val options = NodeRuntimeOptions(
                "bootstrap.js",
                "boot-server.js",
                null,
                true,
                emptyList(),
                emptyList(),
                env,
                null,
                0L,
                300,
                false,
                ProcessMode.IN_PROCESS,
            )
            val started: StartResult = runtime.start(options)
            if (!started.ok) {
                throw ShortLineException("内置内核启动失败：${started.message.orEmpty().take(80)}", lineLevel = true)
            }
            val deadline = clock() + READY_WAIT_MS
            var ok = false
            while (clock() < deadline) {
                if (healthOk()) {
                    ok = true
                    break
                }
                Thread.sleep(500)
            }
            if (!ok) throw ShortLineException("内置内核启动超时", lineLevel = true)
            apiKey = fetchApiKey()
            ready = true
            Log.i(TAG, "[shortline] kernel ready port=$nodePort in ${clock() - t0}ms key=${if (apiKey.isNotEmpty()) "ok" else "none"}")
        }
    }

    private fun healthOk(): Boolean = runCatching { request("$base/health", timeoutMs = 2_000).first == 200 }.getOrDefault(false)

    private fun fetchApiKey(): String = runCatching {
        val (code, body) = request("$base/api-key", timeoutMs = 5_000)
        if (code != 200) "" else Json.text(Json.parseObject(body)["api_key"]).orEmpty()
    }.getOrDefault("")

    private fun auth(url: String): String =
        if (apiKey.isEmpty()) url else url + (if (url.contains('?')) "&" else "?") + "api_key=${enc(apiKey)}"

    /** 只读一次响应头（拿状态码）；`range` 非空时带 Range 头且不读正文。 */
    private fun request(url: String, timeoutMs: Int, range: String? = null): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Accept-Encoding", "identity")
            if (range != null) {
                setRequestProperty("Range", range)
                // 仅探测状态，避免把整集读进内存
                setRequestProperty("X-Shortline-Probe", "1")
            }
        }
        try {
            val code = conn.responseCode
            if (range != null) return code to ""
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            return code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun enc(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    private companion object {
        const val TAG = "PandaTV"
        const val DEFAULT_PORT = 18080
        const val PAGE_SIZE = 30
        const val READY_WAIT_MS = 180_000L
    }
}
