package app.panda.tv.ui

import app.panda.tv.model.Playback
import app.panda.tv.model.Quality
import app.panda.tv.tvbox.MediaHit
import app.panda.tv.tvbox.QuarkEpisodeParser
import app.panda.tv.tvbox.QuarkPlaybackMapper
import app.panda.tv.tvbox.QuarkPlaybackMapper.toPlayback
import app.panda.tv.tvbox.QuarkShareKit
import app.panda.tv.tvbox.TvBoxManager
import app.panda.tv.tvbox.TvBoxSite
import app.panda.tv.tvbox.TvBoxVod
import app.panda.tv.tvbox.WpzSouSearch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 详情页「线路 tab」+「夸克网盘」资源区的数据层。
 * 独立文件（本 fork 新增，零上游冲突）：
 *  - 站点线路懒探测（只返回真有资源的站点）
 *  - 我的网盘匹配（剧名 → 目录 → 聚合成集）
 *  - 公开分享搜索（过滤失效）+ 一键转存并取首个可播视频
 */
object DetailSourceHub {

    data class SiteLine(val site: TvBoxSite, val vod: TvBoxVod, val episodes: List<String>)

    data class DiskMatch(val title: String, val entries: List<QuarkEpisodeParser.Entry>)

    data class TransferOutcome(
        val ok: Boolean,
        val msg: String,
        val firstVideo: QuarkShareKit.QuarkFile? = null,
        val title: String = "",
    )

    private fun normalize(s: String): String =
        s.lowercase().replace(Regex("[\\s·\\-_：:，,。.（）()【】\\[\\]《》!！?？]"), "")

    /** 从 TVBox 站点的 playFrom/playUrl 取第一条线路的集 url 列表。 */
    fun episodesOf(vod: TvBoxVod): List<String> {
        val urls = vod.playUrl.substringBefore("$$$")
        if (urls.isBlank()) return emptyList()
        return urls.split("#").mapNotNull { seg ->
            seg.substringAfterLast("$").trim().takeIf { it.isNotBlank() }
        }
    }

    /** 懒探测：并行（6 并发、限时 12s）搜各站点，只收有结果且片名对得上的站点。 */
    suspend fun probeSites(tvBox: TvBoxManager, title: String): List<SiteLine> {
        val sites = withContext(Dispatchers.IO) {
            runCatching { tvBox.loadActiveConfigBlocking()?.sites }.getOrNull().orEmpty()
        }.filter { it.searchable && !it.manualOnly && it.key.isNotBlank() }
            .distinctBy { it.key }
            .take(60)
        if (sites.isEmpty() || title.isBlank()) return emptyList()
        val needle = normalize(title)
        val found = java.util.Collections.synchronizedList(mutableListOf<Pair<Int, SiteLine>>())
        withTimeoutOrNull(12_000) {
            coroutineScope {
                val gate = Semaphore(6)
                sites.mapIndexed { idx, site ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val hits = withTimeoutOrNull(5_000) {
                                runCatching { tvBox.search(site, title, quick = true) }.getOrNull().orEmpty()
                            }.orEmpty()
                            if (hits.isEmpty()) return@withPermit
                            val ship = hits.firstOrNull {
                                val n = normalize(it.name)
                                n.isNotBlank() && (n.contains(needle) || needle.contains(n))
                            } ?: return@withPermit
                            found.add(idx to SiteLine(site, ship, episodesOf(ship)))
                        }
                    }
                }.awaitAll()
            }
        }
        return found.sortedBy { it.first }.map { it.second }
    }

    /** 我的网盘按剧名匹配目录并聚合成集；无匹配返回 null。 */
    suspend fun diskMatch(kit: QuarkShareKit, title: String): DiskMatch? = withContext(Dispatchers.IO) {
        val needle = normalize(title)
        if (needle.isBlank()) return@withContext null
        val root = kit.listFiles("0").getOrNull().orEmpty()
        val folders = root.filter { it.dir }.mapNotNull { f ->
            val n = normalize(f.name)
            val hit = when {
                n == needle -> 2
                n.contains(needle) && needle.length >= 2 -> 1
                else -> 0
            }
            if (hit > 0) f to hit else null
        }
        val folder = folders.sortedWith(compareByDescending<Pair<QuarkShareKit.QuarkFile, Int>> { it.second }.thenByDescending { it.first.name.length }).firstOrNull()?.first
            ?: return@withContext null
        var files = kit.listFiles(folder.fid).getOrNull().orEmpty()
        if (files.none { kit.isVideo(it) }) {
            val sub = files.firstOrNull { it.dir } ?: return@withContext null
            files = kit.listFiles(sub.fid).getOrNull().orEmpty()
        }
        val group = QuarkEpisodeParser.group(files, folder.name) ?: return@withContext null
        if (group.episodes.isEmpty()) null else DiskMatch(group.title.ifBlank { folder.name }, group.episodes)
    }

    private fun toPlaybacks(list: List<QuarkShareKit.QuarkPlay>, historyId: String): List<Playback> {
        val all = list.map { it.toPlayback(historyId) }
        val better = all.filter { it.quality != Quality.Q480P }
        return better.ifEmpty { all }
    }

    suspend fun resolveEntry(kit: QuarkShareKit, entry: QuarkEpisodeParser.Entry): List<Playback> = withContext(Dispatchers.IO) {
        val list = kit.resolvePlay(entry.file.fid, entry.file.name).getOrDefault(emptyList())
        toPlaybacks(list, QuarkPlaybackMapper.historyId(entry.file.fid))
    }

    suspend fun resolveFile(kit: QuarkShareKit, file: QuarkShareKit.QuarkFile): List<Playback> = withContext(Dispatchers.IO) {
        val list = kit.resolvePlay(file.fid, file.name).getOrDefault(emptyList())
        toPlaybacks(list, QuarkPlaybackMapper.historyId(file.fid))
    }

    /** 公开分享搜索；已失效/违规的资源直接不返回（界面不展示）。 */
    suspend fun searchShares(keyword: String): List<MediaHit> = withContext(Dispatchers.IO) {
        val hits = WpzSouSearch().search(keyword).getOrDefault(emptyList())
        hits.filter { hit ->
            val s = (hit.linkStatus + " " + hit.title).lowercase()
            !(s.contains("失效") || s.contains("违规") || s.contains("删除") || s.contains("dead") || s.contains("invalid"))
        }.take(6)
    }

    /** 一键转存：解析分享链接 → 存到我的网盘 → 找到首个可播视频。 */
    suspend fun transfer(kit: QuarkShareKit, hit: MediaHit): TransferOutcome {
        val link = withContext(Dispatchers.IO) { WpzSouSearch().resolveLink(hit.id) }
            .getOrElse { return TransferOutcome(false, "转链失败：${it.message ?: "资源失效"}") }
        val saved = runCatching { kit.saveShare(link) }
            .getOrElse { return TransferOutcome(false, it.message ?: "转存失败") }
        if (!saved.ok) return TransferOutcome(false, saved.msg)
        val video = withContext(Dispatchers.IO) { firstSavedVideo(kit, saved.topFids, hit.title) }
        return TransferOutcome(true, saved.msg, video, saved.title.ifEmpty { hit.title })
    }

    private suspend fun firstSavedVideo(kit: QuarkShareKit, topFids: List<String>, title: String): QuarkShareKit.QuarkFile? = withContext(Dispatchers.IO) {
        val top = topFids.firstOrNull() ?: return@withContext null
        val direct = runCatching { kit.listFiles(top).getOrNull() }.getOrNull().orEmpty()
        direct.filter { kit.isVideo(it) }.minByOrNull { it.name }?.let { return@withContext it }
        direct.filter { it.dir }.flatMap { d ->
            runCatching { kit.listFiles(d.fid).getOrNull() }.getOrNull().orEmpty().filter { kit.isVideo(it) }
        }.minByOrNull { it.name }?.let { return@withContext it }
        // top 本身可能就是单个视频 fid
        val probe = runCatching { kit.resolvePlay(top, title).getOrDefault(emptyList()) }.getOrDefault(emptyList())
        if (probe.isNotEmpty()) QuarkShareKit.QuarkFile(top, title, false, 0, 0) else null
    }
}
