package app.panda.tv.tvbox

import android.content.Context
import app.panda.tv.model.Json
import app.panda.tv.net.PublicNetwork
import app.panda.tv.storage.writeAtomic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

data class LiveLineHealth(val url: String, val alive: Boolean, val latencyMs: Int? = null, val detail: String = "")

/**
 * 单频道测活结果。`lineLatencyMs`：url → 首包延迟（毫秒），-1 表示该线路失效。
 * `alive` 表示至少一条线路可播；检查结果 6 小时内有效。
 */
data class LiveChannelHealth(
    val channelId: String,
    val alive: Boolean,
    val latencyMs: Int? = null,
    val aliveLines: Int = 0,
    val totalLines: Int = 0,
    val detail: String = "",
    val checkedAt: Long = 0L,
    val lineLatencyMs: Map<String, Int> = emptyMap(),
) {
    fun isFresh(now: Long = System.currentTimeMillis()): Boolean = checkedAt > 0 && now - checkedAt <= TTL_MS

    companion object {
        const val TTL_MS = 6 * 60 * 60 * 1000L
    }
}

data class LiveHealthSnapshot(
    val sourceId: String,
    val checkedAt: Long,
    val totalChannels: Int,
    val aliveChannels: Int,
    val deadChannels: Int,
    val medianLatencyMs: Int? = null,
) {
    fun isFresh(now: Long = System.currentTimeMillis()): Boolean = checkedAt > 0 && now - checkedAt <= LiveChannelHealth.TTL_MS
}

data class LiveHealthResult(
    val sourceId: String,
    val snapshot: LiveHealthSnapshot,
    val channels: List<LiveChannelHealth>,
)

/** 每日自动检测直播源的偏好（默认关，仅 Wi-Fi/有线且 24 小时内最多一次）。 */
object LiveHealthPrefs {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("tv-live-health", Context.MODE_PRIVATE)

    fun autoDaily(ctx: Context): Boolean = prefs(ctx).getBoolean("auto_daily", false)

    fun setAutoDaily(ctx: Context, enabled: Boolean) {
        prefs(ctx).edit().putBoolean("auto_daily", enabled).apply()
    }

    fun lastAutoAt(ctx: Context): Long = prefs(ctx).getLong("last_auto_at", 0L)

    fun markAuto(ctx: Context, at: Long = System.currentTimeMillis()) {
        prefs(ctx).edit().putLong("last_auto_at", at).apply()
    }
}

/**
 * 直播源测活：逐频道对每条线路做首包探测（GET + Range bytes=0-1023，只读前 512 字节）。
 * 结果写 live-health.json；显示时按「可用线路在前、按 TTFB 升序」重排，默认隐藏没有活线的频道。
 */
class LiveHealthStore(
    private val file: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val listeners = ArrayList<() -> Unit>()
    private var channels: Map<String, LiveChannelHealth> = emptyMap()
    private var summaries: Map<String, LiveHealthSnapshot> = emptyMap()

    init {
        load()
    }

    fun subscribe(listener: () -> Unit): () -> Unit {
        synchronized(lock) { listeners.add(listener) }
        return { synchronized(lock) { listeners.remove(listener) } }
    }

    fun channel(sourceId: String, channelId: String, now: Long = clock()): LiveChannelHealth? =
        synchronized(lock) { channels["$sourceId|$channelId"] }?.takeIf { it.isFresh(now) }

    fun summary(sourceId: String, now: Long = clock()): LiveHealthSnapshot? =
        synchronized(lock) { summaries[sourceId] }?.takeIf { it.isFresh(now) }

    fun summaryRaw(sourceId: String): LiveHealthSnapshot? = synchronized(lock) { summaries[sourceId] }

    fun save(result: LiveHealthResult) {
        val targets: List<() -> Unit>
        synchronized(lock) {
            val nextChannels = channels.toMutableMap()
            nextChannels.keys.removeAll { it.startsWith("${result.sourceId}|") }
            for (channel in result.channels) nextChannels["${result.sourceId}|${channel.channelId}"] = channel
            val nextSummaries = summaries.toMutableMap()
            nextSummaries[result.sourceId] = result.snapshot
            channels = nextChannels
            summaries = nextSummaries
            persistLocked()
            targets = listeners.toList()
        }
        for (target in targets) target()
    }

    fun clearSource(sourceId: String) {
        val targets: List<() -> Unit>
        synchronized(lock) {
            val prefix = "$sourceId|"
            val nextChannels = channels.filterKeys { !it.startsWith(prefix) }
            if (nextChannels.size == channels.size && sourceId !in summaries) return
            channels = nextChannels
            summaries = summaries - sourceId
            persistLocked()
            targets = listeners.toList()
        }
        for (target in targets) target()
    }

    /**
     * 按体检结果生成展示用 playlist：
     * - 有活线的频道保留，其线路重排为「活线按延迟升序 → 未知 → 死线」；
     * - 默认隐藏没有任何活线的频道；[showAll] = true 时全部保留（死线仍排后）。
     * 全部频道都失效时原样返回，避免页面空白。
     */
    fun apply(sourceId: String?, playlist: ParsedLivePlaylist, showAll: Boolean = false, now: Long = clock()): ParsedLivePlaylist {
        if (sourceId == null) return playlist
        val fresh = synchronized(lock) { channels }
            .filterKeys { it.startsWith("$sourceId|") }
            .mapKeys { it.key.removePrefix("$sourceId|") }
            .filterValues { it.isFresh(now) }
        if (fresh.isEmpty()) return playlist

        fun orderedLines(channel: LiveChannel): List<LiveStreamLine> {
            val lat = fresh[channel.id]?.lineLatencyMs ?: return channel.lines
            if (lat.isEmpty()) return channel.lines
            return channel.lines.sortedWith(
                compareBy<LiveStreamLine> { line ->
                    when (lat[line.url]) {
                        null -> 1
                        -1 -> 2
                        else -> 0
                    }
                }.thenBy { line -> lat[line.url]?.takeIf { it >= 0 } ?: Int.MAX_VALUE }
            )
        }

        val mapped = playlist.channels.mapNotNull { channel ->
            val health = fresh[channel.id]
            when {
                health == null -> channel
                !showAll && !health.alive -> null
                else -> channel.copy(lines = orderedLines(channel))
            }
        }
        if (mapped.isEmpty()) return playlist
        val byId = mapped.associateBy { it.id }
        val rebuilt = playlist.groups.mapNotNull { group ->
            val list = group.channels.mapNotNull { byId[it.id] }
            if (list.isEmpty()) null else group.copy(channels = list)
        }.ifEmpty { listOf(LiveChannelGroup(name = "全部", channels = mapped)) }
        return playlist.copy(channels = mapped, groups = rebuilt)
    }

    private fun load() {
        if (!file.exists()) return
        try {
            val root = Json.parseObject(file.readText(Charsets.UTF_8))
            val loadedChannels = LinkedHashMap<String, LiveChannelHealth>()
            for (raw in Json.list(root["channels"])) {
                val row = Json.row(raw)
                val key = Json.text(row["key"]) ?: continue
                val latencies = LinkedHashMap<String, Int>()
                val rawLat = row["lineLatencyMs"] as? Map<*, *>
                rawLat?.forEach { (k, v) -> if (k != null) latencies[k.toString()] = (v as? Number)?.toInt() ?: -1 }
                loadedChannels[key] = LiveChannelHealth(
                    channelId = Json.text(row["channelId"]).orEmpty(),
                    alive = row["alive"] as? Boolean ?: false,
                    latencyMs = (row["latencyMs"] as? Number)?.toInt(),
                    aliveLines = (row["aliveLines"] as? Number)?.toInt() ?: 0,
                    totalLines = (row["totalLines"] as? Number)?.toInt() ?: 0,
                    detail = Json.text(row["detail"]).orEmpty(),
                    checkedAt = (row["checkedAt"] as? Number)?.toLong() ?: 0L,
                    lineLatencyMs = latencies,
                )
            }
            val loadedSummaries = LinkedHashMap<String, LiveHealthSnapshot>()
            for (raw in Json.list(root["summaries"])) {
                val row = Json.row(raw)
                val sourceId = Json.text(row["sourceId"]) ?: continue
                loadedSummaries[sourceId] = LiveHealthSnapshot(
                    sourceId = sourceId,
                    checkedAt = (row["checkedAt"] as? Number)?.toLong() ?: 0L,
                    totalChannels = (row["totalChannels"] as? Number)?.toInt() ?: 0,
                    aliveChannels = (row["aliveChannels"] as? Number)?.toInt() ?: 0,
                    deadChannels = (row["deadChannels"] as? Number)?.toInt() ?: 0,
                    medianLatencyMs = (row["medianLatencyMs"] as? Number)?.toInt(),
                )
            }
            channels = loadedChannels
            summaries = loadedSummaries
        } catch (_: Exception) {
            channels = emptyMap()
            summaries = emptyMap()
        }
    }

    private fun persistLocked() {
        val payload = linkedMapOf<String, Any?>(
            "channels" to channels.map { (key, health) ->
                linkedMapOf<String, Any?>(
                    "key" to key,
                    "channelId" to health.channelId,
                    "alive" to health.alive,
                    "latencyMs" to health.latencyMs,
                    "aliveLines" to health.aliveLines,
                    "totalLines" to health.totalLines,
                    "detail" to health.detail,
                    "checkedAt" to health.checkedAt,
                    "lineLatencyMs" to health.lineLatencyMs,
                )
            },
            "summaries" to summaries.values.map { snapshot ->
                linkedMapOf<String, Any?>(
                    "sourceId" to snapshot.sourceId,
                    "checkedAt" to snapshot.checkedAt,
                    "totalChannels" to snapshot.totalChannels,
                    "aliveChannels" to snapshot.aliveChannels,
                    "deadChannels" to snapshot.deadChannels,
                    "medianLatencyMs" to snapshot.medianLatencyMs,
                )
            },
        )
        writeAtomic(file, Json.stringify(payload).toByteArray(Charsets.UTF_8))
    }
}

/** 直播线路首包探测（GET + Range，只读少量字节）。 */
internal class LiveHealthProbe(private val clock: () -> Long = { System.currentTimeMillis() }) {

    fun probeLine(line: LiveStreamLine): LiveLineHealth {
        val started = System.nanoTime()
        fun elapsed() = ((System.nanoTime() - started) / 1_000_000L).toInt()
        return try {
            val headers = line.headers.toMutableMap()
            if (line.userAgent.isNotBlank()) headers["User-Agent"] = line.userAgent
            if (line.referer.isNotBlank()) headers["Referer"] = line.referer
            headers["Range"] = "bytes=0-1023"
            val response = PublicNetwork.openPublic(
                line.url, "GET", headers, connectTimeoutMs = 2_500, readTimeoutMs = 3_500, followRedirects = true,
            )
            try {
                val latency = elapsed()
                val code = response.statusCode
                if (code !in 200..206) return LiveLineHealth(line.url, false, latency, "HTTP $code")
                val buffer = ByteArray(512)
                val read = runCatching { response.stream.read(buffer) }.getOrDefault(-1)
                if (read > 0) LiveLineHealth(line.url, true, latency, "")
                else LiveLineHealth(line.url, false, latency, "无数据")
            } finally {
                response.close()
            }
        } catch (error: Throwable) {
            LiveLineHealth(line.url, false, elapsed(), error.message.orEmpty().take(48).ifBlank { "无法连接" })
        }
    }

    suspend fun probePlaylist(
        sourceId: String,
        playlist: ParsedLivePlaylist,
        concurrency: Int = 8,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): LiveHealthResult = withContext(Dispatchers.IO) {
        val semaphore = Semaphore(concurrency.coerceAtLeast(1))
        val checkedAt = clock()
        val total = playlist.channels.size
        var done = 0
        val results = coroutineScope {
            playlist.channels.map { channel ->
                async {
                    semaphore.withPermit {
                        val perLine = channel.lines.map { probeLine(it) }
                        val lineLatency = LinkedHashMap<String, Int>()
                        for (item in perLine) lineLatency[item.url] = if (item.alive) (item.latencyMs ?: 0) else -1
                        val alive = perLine.filter { it.alive }
                        val best = alive.mapNotNull { it.latencyMs }.minOrNull()
                        val health = LiveChannelHealth(
                            channelId = channel.id,
                            alive = alive.isNotEmpty(),
                            latencyMs = best,
                            aliveLines = alive.size,
                            totalLines = channel.lines.size,
                            detail = if (alive.isEmpty()) (perLine.firstOrNull { it.detail.isNotBlank() }?.detail ?: "全部线路失效") else "",
                            checkedAt = checkedAt,
                            lineLatencyMs = lineLatency,
                        )
                        synchronized(this@LiveHealthProbe) {
                            done += 1
                            onProgress(done, total)
                        }
                        health
                    }
                }
            }.awaitAll()
        }
        val aliveChannels = results.count { it.alive }
        val latencies = results.mapNotNull { it.latencyMs }.sorted()
        val median = if (latencies.isEmpty()) null else latencies[latencies.size / 2]
        val snapshot = LiveHealthSnapshot(
            sourceId = sourceId,
            checkedAt = checkedAt,
            totalChannels = results.size,
            aliveChannels = aliveChannels,
            deadChannels = results.size - aliveChannels,
            medianLatencyMs = median,
        )
        LiveHealthResult(sourceId, snapshot, results)
    }
}
