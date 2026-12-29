package app.panda.tv.shortline

import android.content.Context
import android.util.Log
import app.panda.tv.model.Json
import dev.openhongguo.DiscoverOptions
import dev.openhongguo.EpisodeOptions
import dev.openhongguo.NewReleaseQuery
import dev.openhongguo.OpenhongguoClient
import dev.openhongguo.SearchOptions
import dev.openhongguo.SeriesSummary
import dev.openhongguo.ShortRankQuery
import dev.openhongguo.Stream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** openhongguo 流的挑选规则（纯逻辑，可 JVM 单测）。 */
object ShortLineSdkPicker {
    private val PREFERRED = listOf("720p", "480p", "360p", "1080p", "540p", "270p")

    /** 只要标准 MP4 流（非 HLS / DASH），按清晰度偏好排序：720p > 480p > 360p > 1080p > 其余。 */
    fun pick(streams: List<Stream>): Stream? {
        val candidates = streams.filter { !it.hls && !it.dash && it.url.isNotBlank() }
        if (candidates.isEmpty()) return null
        fun rank(s: Stream): Int {
            val idx = PREFERRED.indexOf(s.definition.lowercase())
            return if (idx >= 0) idx else PREFERRED.size
        }
        return candidates.sortedWith(compareBy({ rank(it) }, { it.height })).first()
    }
}

/**
 * 本机直连 B（原生 SDK，§4.12）：`openhongguo` Android AAR 完成搜索 / 分集 / 取流与 `contentKey` 派生，
 * Kotlin 本机完成 CENC 解密（[ShortLineCenc]），解密后的明文 MP4 落临时缓存并经
 * [ShortLineLocalMediaServer] 以 `Range` 206 输出给播放器。零配置，A 故障时自动接管。
 */
class ShortLineLocalSdk(
    private val context: Context,
    private val mediaServer: ShortLineLocalMediaServer,
    private val clock: () -> Long = System::currentTimeMillis,
) : ShortLineSource {

    override val key: ShortLineKey = ShortLineKey.LOCAL_B

    private val client: OpenhongguoClient by lazy { OpenhongguoClient.create(context.applicationContext) }
    private val cacheDir: File by lazy { File(context.filesDir, "shortline-b-cache").apply { mkdirs() } }
    private val episodeIds = ConcurrentHashMap<String, List<Pair<Int, String>>>()
    private val searchCursors = ConcurrentHashMap<String, MutableList<String>>()
    private val lock = Mutex()

    override suspend fun probe(): Boolean = withContext(Dispatchers.IO) {
        try {
            client.search("短剧", SearchOptions(pageSize = 1))
            true
        } catch (t: Throwable) {
            Log.i(TAG, "[shortline] sdk probe fail: ${t.message}")
            false
        }
    }

    override suspend fun search(keyword: String, page: Int): List<ShortLineItem> = withContext(Dispatchers.IO) {
        val p = page.coerceAtLeast(1)
        // 搜索接口按游标翻页：page 1 不带游标，后续页用上一页返回的 cursor（内存缓存，随结果页翻页用）。
        val cursor = if (p == 1) null else synchronized(searchCursors) { searchCursors[keyword]?.getOrNull(p - 1) }?.takeIf { it.isNotEmpty() }
        if (p > 1 && cursor == null) return@withContext emptyList()
        val result = runCatching { client.search(keyword, SearchOptions(cursor = cursor, pageSize = PAGE_SIZE)) }.getOrElse {
            throw ShortLineException("SDK 搜索失败：${it.message.orEmpty().take(40)}", lineLevel = true)
        }
        val next = if (result.hasMore) result.cursor.orEmpty().trim().takeIf { it.isNotEmpty() && it != cursor }.orEmpty() else ""
        synchronized(searchCursors) {
            if (p == 1 || searchCursors.size > 64) searchCursors.clear()
            val list = searchCursors.getOrPut(keyword) { mutableListOf("") }
            while (list.size <= p) list.add("")
            list[p] = next
        }
        val mapped = result.items.mapNotNull { s -> summaryItem(s) }.toMutableList()
        // 搜索页部分条目不带签名封面；用详情接口 best-effort 补齐首屏封面，避免海报墙大面积退化为文字占位。
        fillMissingCovers(mapped)
        mapped
    }

    // ------------------------------------------------------------ 首页推荐流（推荐 + 热播榜 + 新剧 + 多分类关键词）

    /** 分块首页 / 二级页独立取数：热播榜 `shortRank(content="all", board=null)`。 */
    suspend fun rankPage(cursor: String = ""): ShortLineFeedPage = channelPage(CH_RANK, "all", cursor)

    /** 最新上线 `newReleases(date=null)`。 */
    suspend fun newReleasesPage(cursor: String = ""): ShortLineFeedPage = channelPage(CH_NEW, "", cursor)

    /** 猜你想看 `discover(channel=null)`。 */
    suspend fun discoverPage(cursor: String = ""): ShortLineFeedPage = channelPage(CH_DISCOVER, "", cursor)

    /** 分类 / 关键词搜索 `search(keyword, SearchOptions(cursor))`。 */
    suspend fun keywordPage(keyword: String, cursor: String = ""): ShortLineFeedPage = channelPage(CH_KEYWORD, keyword, cursor)

    private suspend fun channelPage(type: String, param: String, cursor: String): ShortLineFeedPage {
        val (items, next) = withContext(Dispatchers.IO) {
            runCatching { feedChannel(FeedChannel(type, param, cursor)) }.getOrDefault(emptyList<ShortLineItem>() to "")
        }
        return ShortLineFeedPage(items = items, cursor = next)
    }

    private data class FeedChannel(val type: String, val param: String, val cursor: String)

    /**
     * 首页推荐流：一次取一批（首次 9 路、之后 6 路）并发拉取各通道的下一页，
     * 按游标队列轮转翻页，直到所有通道都没有更多。分类标签写在 [ShortLineItem.category] 上，
     * 由界面按「热播 / 最新 / 分类词」再筛选。
     */
    override suspend fun feed(cursor: String): ShortLineFeedPage = withContext(Dispatchers.IO) {
        val queue = decodeFeedQueue(cursor)
        if (queue.isEmpty()) return@withContext ShortLineFeedPage()
        val take = if (cursor.isEmpty()) FEED_FIRST_BATCH else FEED_BATCH
        val batch = queue.take(take)
        val rest = queue.drop(take).toMutableList()
        val results = coroutineScope {
            batch.map { ch ->
                async { withTimeoutOrNull(FEED_CHANNEL_TIMEOUT_MS) { runCatching { feedChannel(ch) }.getOrNull() } }
            }.map { it.await() }
        }
        val items = ArrayList<ShortLineItem>()
        for (i in batch.indices) {
            val page = results[i]
            if (page == null) {
                // 失败 / 超时的通道留到下一批重试，不丢分类。
                rest.add(batch[i])
                continue
            }
            items.addAll(page.first)
            if (page.second.isNotEmpty()) rest.add(batch[i].copy(cursor = page.second))
        }
        val next = if (rest.isEmpty()) "" else encodeFeedQueue(rest)
        Log.i(TAG, "[shortline] feed batch=${batch.joinToString(",") { it.type }} items=${items.size} rest=${rest.size}")
        ShortLineFeedPage(items = items, cursor = next)
    }

    /** 拉取一个推荐通道的下一页：返回（本页条目, 下一页游标；空串=该通道没有更多）。 */
    private suspend fun feedChannel(ch: FeedChannel): Pair<List<ShortLineItem>, String> {
        val c = ch.cursor.ifEmpty { null }
        return when (ch.type) {
            CH_DISCOVER -> {
                val page = client.discover(DiscoverOptions(cursor = c, channel = null))
                page.items.mapNotNull { summaryItem(it) } to nextCursor(page.cursor, page.hasMore, ch.cursor)
            }
            CH_RANK -> {
                val page = client.shortRank(ShortRankQuery(content = ch.param.ifEmpty { "all" }, board = null, cursor = c))
                page.items.mapNotNull { r ->
                    val id = r.seriesId.orEmpty().trim()
                    val title = r.title.orEmpty().trim()
                    if (id.isEmpty() || title.isEmpty()) null
                    else ShortLineItem(
                        id = id,
                        title = title,
                        cover = r.coverUrl.orEmpty().trim(),
                        episodes = r.episodeCount,
                        category = ShortLineCategories.HOT,
                    )
                } to nextCursor(page.cursor, page.hasMore, ch.cursor)
            }
            CH_NEW -> {
                val page = client.newReleases(NewReleaseQuery(date = ch.param.ifEmpty { null }, cursor = c))
                page.items.mapNotNull { r ->
                    val id = r.seriesId.orEmpty().trim()
                    val title = r.title.orEmpty().trim()
                    if (id.isEmpty() || title.isEmpty()) null
                    else ShortLineItem(
                        id = id,
                        title = title,
                        cover = r.coverUrl.orEmpty().trim(),
                        episodes = r.episodeCount,
                        category = ShortLineCategories.NEW,
                    )
                } to nextCursor(page.cursor, page.hasMore, ch.cursor)
            }
            CH_KEYWORD -> {
                val page = client.search(ch.param, SearchOptions(cursor = c, pageSize = FEED_PAGE_SIZE))
                val mapped = page.items.mapNotNull { s -> summaryItem(s)?.copy(category = ch.param) }.toMutableList()
                fillMissingCovers(mapped)
                mapped to nextCursor(page.cursor, page.hasMore, ch.cursor)
            }
            else -> emptyList<ShortLineItem>() to ""
        }
    }

    private fun nextCursor(next: String?, hasMore: Boolean, prev: String): String {
        if (!hasMore) return ""
        val n = next.orEmpty().trim()
        return if (n.isEmpty() || n == prev) "" else n
    }

    private fun summaryItem(s: SeriesSummary): ShortLineItem? {
        val id = s.id.orEmpty().trim()
        val title = s.title.orEmpty().trim()
        if (id.isEmpty() || title.isEmpty()) return null
        return ShortLineItem(id = id, title = title, cover = s.coverUrl.orEmpty().trim(), episodes = s.episodeCount)
    }

    private fun initialFeedQueue(): MutableList<FeedChannel> = buildList {
        add(FeedChannel(CH_DISCOVER, "", ""))
        add(FeedChannel(CH_RANK, "all", ""))
        add(FeedChannel(CH_NEW, "", ""))
        for (kw in ShortLineCategories.KEYWORDS + ShortLineCategories.EXTRA) add(FeedChannel(CH_KEYWORD, kw, ""))
    }.toMutableList()

    private fun encodeFeedQueue(queue: List<FeedChannel>): String =
        Json.stringify(
            mapOf(
                "v" to 1,
                "q" to queue.map { mapOf("t" to it.type, "p" to it.param, "c" to it.cursor) },
            ),
        )

    private fun decodeFeedQueue(cursor: String): MutableList<FeedChannel> {
        if (cursor.isBlank()) return initialFeedQueue()
        val root = runCatching { Json.parseObject(cursor) }.getOrNull() ?: return mutableListOf()
        return Json.list(root["q"]).mapNotNull { raw ->
            val row = Json.row(raw)
            val t = Json.text(row["t"]) ?: return@mapNotNull null
            FeedChannel(t, Json.text(row["p"]).orEmpty(), Json.text(row["c"]).orEmpty())
        }.toMutableList()
    }

    /** 搜索页部分条目不带签名封面；用详情接口 best-effort 补齐首屏封面，避免海报墙大面积退化为文字占位。 */
    private suspend fun fillMissingCovers(mapped: MutableList<ShortLineItem>) {
        val missingIdx = mapped.indices.filter { mapped[it].cover.isBlank() }.take(12)
        if (missingIdx.isEmpty()) return
        val gate = Semaphore(4)
        coroutineScope {
            val jobs = missingIdx.map { idx ->
                async {
                    gate.withPermit {
                        runCatching { client.getSeries(mapped[idx].id) }.getOrNull()?.coverUrl?.trim().orEmpty()
                    }
                }
            }
            missingIdx.forEachIndexed { n, idx ->
                val cover = jobs[n].await()
                if (cover.isNotEmpty()) mapped[idx] = mapped[idx].copy(cover = cover)
            }
        }
    }

    override suspend fun detail(id: String): ShortLineDetail = withContext(Dispatchers.IO) {
        val list = episodesOf(id)
        val series = runCatching { client.getSeries(id) }.getOrNull()
        val title = series?.title?.trim().orEmpty().ifEmpty { id }
        val cover = series?.coverUrl?.trim().orEmpty()
        ShortLineDetail(
            id = id,
            title = title,
            cover = cover,
            episodes = list.mapIndexed { i, (number, _) ->
                ShortLineEpisode(number = number, label = "第${number}集")
            },
        )
    }

    override suspend fun play(id: String, episode: Int): ShortLinePlay = withContext(Dispatchers.IO) {
        lock.withLock {
            val list = episodesOf(id)
            val epId = list.firstOrNull { it.first == episode }?.second
                ?: list.getOrNull(episode - 1)?.second
                ?: throw ShortLineException("第${episode}集不存在", lineLevel = false)
            val result = runCatching { client.resolvePlayback(epId) }.getOrElse {
                throw ShortLineException("SDK 取流失败：${it.message.orEmpty().take(40)}", lineLevel = true)
            }
            val playback = result.playback ?: throw ShortLineException("取流返回为空", lineLevel = true)
            val stream = ShortLineSdkPicker.pick(playback.streams)
                ?: throw ShortLineException("没有可直出的 MP4 流", lineLevel = false)
            if (!stream.protected) {
                return@withLock ShortLinePlay(url = stream.url, format = "mp4")
            }
            val keyHex = result.contentKey?.key?.trim().orEmpty()
            if (keyHex.isEmpty()) throw ShortLineException("未取到内容密钥", lineLevel = true)
            val cacheFile = File(cacheDir, cacheName(epId, stream.definition))
            if (!cacheFile.isFile || cacheFile.length() <= 0L) {
                val t0 = clock()
                val encrypted = download(stream.url)
                val plain = runCatching { ShortLineCenc.decryptAndStrip(encrypted, keyHex) }.getOrElse {
                    throw ShortLineException("解密失败：${it.message.orEmpty().take(40)}", lineLevel = false)
                }
                val tmp = File(cacheDir, cacheFile.name + ".part")
                tmp.writeBytes(plain.bytes)
                if (!tmp.renameTo(cacheFile)) {
                    tmp.delete()
                    throw ShortLineException("缓存写入失败", lineLevel = true)
                }
                Log.i(TAG, "[shortline] sdk play ep=$episode def=${stream.definition} enc=${encrypted.size}B -> ${plain.bytes.size}B in ${clock() - t0}ms")
                pruneCache(keep = cacheFile)
            }
            ShortLinePlay(url = mediaServer.registerFile(cacheFile), format = "mp4")
        }
    }

    private suspend fun episodesOf(seriesId: String): List<Pair<Int, String>> {
        episodeIds[seriesId]?.let { return it }
        val page = runCatching { client.listEpisodes(seriesId, EpisodeOptions(null, PAGE_SIZE)) }.getOrElse {
            throw ShortLineException("SDK 分集失败：${it.message.orEmpty().take(40)}", lineLevel = true)
        }
        val list = page.items.mapNotNull { ep ->
            val id = ep.id.trim()
            if (id.isEmpty()) null else ep.number to id
        }.sortedBy { it.first }
        episodeIds[seriesId] = list
        return list
    }

    private fun cacheName(epId: String, definition: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((epId + "|" + definition).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return digest.take(24) + ".mp4"
    }

    private fun download(url: String): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12)")
            setRequestProperty("Range", "bytes=0-")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                ?: throw ShortLineException("下载密文失败 HTTP $code", lineLevel = true)
            stream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    if (out.size() + n > MAX_DOWNLOAD) throw ShortLineException("分集体积超限", lineLevel = false)
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun pruneCache(keep: File) {
        val files = cacheDir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_CACHE_BYTES) break
            if (f == keep) continue
            total -= f.length()
            runCatching { f.delete() }
        }
    }

    private companion object {
        const val TAG = "PandaTV"
        const val PAGE_SIZE = 1000
        const val FEED_PAGE_SIZE = 30
        const val FEED_FIRST_BATCH = 9
        const val FEED_BATCH = 6
        const val FEED_CHANNEL_TIMEOUT_MS = 8_000L
        const val CH_DISCOVER = "d"
        const val CH_RANK = "r"
        const val CH_NEW = "n"
        const val CH_KEYWORD = "k"
        const val MAX_DOWNLOAD = 120L * 1024 * 1024
        const val MAX_CACHE_BYTES = 1_500L * 1024 * 1024
    }
}
