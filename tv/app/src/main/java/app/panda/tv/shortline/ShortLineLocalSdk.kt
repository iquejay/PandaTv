package app.panda.tv.shortline

import android.content.Context
import android.util.Log
import dev.openhongguo.EpisodeOptions
import dev.openhongguo.OpenhongguoClient
import dev.openhongguo.SearchOptions
import dev.openhongguo.Stream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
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
        if (page > 1) return@withContext emptyList()
        val result = runCatching { client.search(keyword, SearchOptions(pageSize = PAGE_SIZE)) }.getOrElse {
            throw ShortLineException("SDK 搜索失败：${it.message.orEmpty().take(40)}", lineLevel = true)
        }
        val mapped = result.items.mapNotNull { s ->
            val id = s.id.trim()
            val title = s.title.trim()
            if (id.isEmpty() || title.isEmpty()) return@mapNotNull null
            ShortLineItem(id = id, title = title, cover = s.coverUrl.orEmpty(), episodes = s.episodeCount)
        }.toMutableList()
        // 搜索页部分条目不带签名封面；用详情接口 best-effort 补齐首屏封面，避免海报墙大面积退化为文字占位。
        val missingIdx = mapped.indices.filter { mapped[it].cover.isBlank() }.take(12)
        if (missingIdx.isNotEmpty()) {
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
        mapped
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
        const val MAX_DOWNLOAD = 120L * 1024 * 1024
        const val MAX_CACHE_BYTES = 1_500L * 1024 * 1024
    }
}
