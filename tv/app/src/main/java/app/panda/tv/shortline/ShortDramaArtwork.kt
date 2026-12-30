package app.panda.tv.shortline

import app.panda.tv.PandaTvApp
import app.panda.tv.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 转存 / 网盘公开分享短剧条目的海报补齐。
 *
 * 这两类条目本身只有标题（WPZSOU 与夸克转存记录都不带封面），因此按清洗后的剧名
 * 尝试从内置短剧源、豆瓣建议里反查同一部剧的封面；结果按剧名缓存，查不到时由卡片
 * 自身渲染文字封面，不阻塞列表展示。
 */
object ShortDramaArtwork {

    private val cache = ConcurrentHashMap<String, String?>()

    private val BRACKET = Regex("""[\[【(（{][^\[\]【】()（）{}]*[\]】)）}]""")
    private val EPISODE = Regex("""(?:全|共|更新至|第)?\s*\d+\s*(?:集|话|期)(?:全)?""")
    private val NOISE = Regex("""(?:微短剧|迷你剧|短剧|合集|完整版|高清|超清|4K|1080P|720P|480P)""", RegexOption.IGNORE_CASE)
    private val PUNCT = Regex("""[\s\-_—·|/\\.,，。:：!！?？、\"'“”‘’《》]""")

    /** 清洗片名：去【热门短剧】、(15集)、集数与标点，得到用于匹配的核心剧名。 */
    fun coreTitle(raw: String): String {
        var s = raw.trim()
        s = BRACKET.replace(s, " ")
        s = EPISODE.replace(s, " ")
        s = NOISE.replace(s, " ")
        return PUNCT.replace(s, "")
    }

    /** 卡片文字封面用的短标题：去广告前缀与集数尾巴，保留可读剧名。 */
    fun displayTitle(raw: String): String = coreTitle(raw).ifBlank { raw.trim() }

    /** 候选标题是否与目标剧名指向同一部短剧（精确相等，或长度接近且包含）。 */
    fun matches(candidate: String, target: String): Boolean {
        val a = coreTitle(candidate)
        val b = coreTitle(target)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        val short = minOf(a.length, b.length)
        if (short < 4) return false
        return (a in b || b in a) && kotlin.math.abs(a.length - b.length) <= 2
    }

    /** 为缺失封面的条目批量补海报，最多并发 3 路、处理前 [limit] 条。 */
    suspend fun fill(
        app: PandaTvApp,
        runtime: ShortLineRuntime,
        items: List<MediaItem>,
        limit: Int = 12,
    ): List<MediaItem> = coroutineScope {
        val missing = items.indices.filter { items[it].poster.isNullOrBlank() && items[it].backdrop.isNullOrBlank() }
            .take(limit)
        if (missing.isEmpty()) return@coroutineScope items
        val gate = Semaphore(3)
        val jobs = missing.associateWith { idx ->
            async { gate.withPermit { resolve(app, runtime, items[idx].title) } }
        }
        val out = items.toMutableList()
        missing.forEach { idx ->
            val poster = jobs[idx]?.await()
            if (!poster.isNullOrBlank()) out[idx] = out[idx].copy(poster = poster)
        }
        out
    }

    private suspend fun resolve(app: PandaTvApp, runtime: ShortLineRuntime, title: String): String? {
        val core = coreTitle(title)
        if (core.length < 2) return null
        // ConcurrentHashMap 不接受 null 值：用空串缓存「查无海报」的结果。
        synchronized(cache) { cache[core] }?.let { return it.ifEmpty { null } }

        var poster: String? = null
        val key = runtime.activeKey() ?: runtime.preferredKey()
        val source = runtime.sourceFor(key)
        if (source != null) {
            val candidates = runCatching { withContext(Dispatchers.IO) { source.search(core, 1) } }.getOrNull().orEmpty()
            poster = candidates.firstOrNull { matches(it.title, title) }?.cover?.trim().takeIf { !it.isNullOrBlank() }
        }
        if (poster == null) {
            poster = runCatching { withContext(Dispatchers.IO) { app.douban.suggest(core) } }.getOrNull()
                ?.firstOrNull { !it.poster.isNullOrBlank() && matches(it.title, title) }?.poster
        }
        synchronized(cache) { cache[core] = poster.orEmpty() }
        return poster
    }
}
