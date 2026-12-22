package app.panda.tv.ui

import app.panda.tv.model.MediaItem
import app.panda.tv.model.Playback
import app.panda.tv.model.Quality
import app.panda.tv.tvbox.MediaHit
import app.panda.tv.tvbox.QuarkEpisodeParser
import app.panda.tv.tvbox.QuarkPlaybackMapper
import app.panda.tv.tvbox.QuarkPlaybackMapper.toPlayback
import app.panda.tv.tvbox.QuarkSaveLayout
import app.panda.tv.tvbox.QuarkShareKit
import app.panda.tv.tvbox.QuarkTransferStore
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
 *  - 我的网盘匹配（转存记录 topFid 优先 → 剧名目录兜底 → 聚合成集）
 *  - 公开分享搜索（过滤失效）+ 一键转存并取首个可播视频
 */
object DetailSourceHub {

    data class SiteLine(val site: TvBoxSite, val vod: TvBoxVod, val episodes: List<String>)

    /** unitLabel：分集聚合为「集」，单片/多版本视频为「视频」。 */
    data class DiskMatch(
        val title: String,
        val entries: List<QuarkEpisodeParser.Entry>,
        val unitLabel: String = "集",
    )

    data class TransferOutcome(
        val ok: Boolean,
        val msg: String,
        val firstVideo: QuarkShareKit.QuarkFile? = null,
        val title: String = "",
        /** 转存任务返回的顶层 fid（目录或单个视频），用于持久化后再次进入直接读盘。 */
        val topFid: String = "",
        val isDir: Boolean = false,
        /** 实际落点文案，如「我的网盘 / Padas转存 / 电影」。 */
        val savedTo: String = "",
    )

    private fun normalize(s: String): String =
        s.lowercase().replace(Regex("[\\s·\\-_：:，,。.（）()【】\\[\\]《》!！?？@丨|]"), "")

    /** 从 TVBox 站点的 playFrom/playUrl 取第一条线路的集 url 列表。 */
    fun episodesOf(vod: TvBoxVod): List<String> {
        val urls = vod.playUrl.substringBefore("$$$")
        if (urls.isBlank()) return emptyList()
        return urls.split("#").mapNotNull { seg ->
            seg.substringAfterLast("$").trim().takeIf { it.isNotBlank() }
        }
    }

    /**
     * 懒探测：并行（6 并发、限时 15s）搜各站点，只收搜得到、片名对得上且真有可播集的站点。
     * 注意：很多采集站/聚合线路的搜索结果不带 playUrl，需要补一次 detail 才能拿到选集；
     * 补完仍没有可播集的线路视为不可用、不展示。
     */
    suspend fun probeSites(tvBox: TvBoxManager, title: String): List<SiteLine> {
        val sites = withContext(Dispatchers.IO) {
            runCatching { tvBox.loadActiveConfigBlocking()?.sites }.getOrNull().orEmpty()
        }.filter { it.searchable && !it.manualOnly && it.key.isNotBlank() }
            .distinctBy { it.key }
            .take(60)
        if (sites.isEmpty() || title.isBlank()) return emptyList()
        val needle = normalize(title)
        val found = java.util.Collections.synchronizedList(mutableListOf<Pair<Int, SiteLine>>())
        withTimeoutOrNull(15_000) {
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
                            var vod = ship
                            var eps = episodesOf(ship)
                            if (eps.isEmpty()) {
                                val full = withTimeoutOrNull(6_000) {
                                    runCatching { tvBox.detail(site, ship.id) }.getOrNull()
                                }
                                if (full != null) {
                                    vod = full
                                    eps = episodesOf(full)
                                }
                            }
                            if (eps.isEmpty()) return@withPermit
                            found.add(idx to SiteLine(site, vod, eps))
                        }
                    }
                }.awaitAll()
            }
        }
        return found.sortedBy { it.first }.map { it.second }
    }

    private suspend fun collectVideos(kit: QuarkShareKit, children: List<QuarkShareKit.QuarkFile>): List<QuarkShareKit.QuarkFile> {
        val direct = children.filter { kit.isVideo(it) }
        if (direct.isNotEmpty()) return direct
        return children.filter { it.dir }.take(8).flatMap { d ->
            runCatching { kit.listFiles(d.fid).getOrNull() }.getOrNull().orEmpty().filter { kit.isVideo(it) }
        }
    }

    /** 视频列表 → 剧集（可识别集号）或单片/多版本（按文件名展示）。 */
    private fun buildMatch(videos: List<QuarkShareKit.QuarkFile>, folderName: String, fallbackTitle: String): DiskMatch {
        val group = QuarkEpisodeParser.group(videos, folderName)
        if (group != null && group.episodes.isNotEmpty()) {
            return DiskMatch(group.title.ifBlank { folderName.ifBlank { fallbackTitle } }, group.episodes, "集")
        }
        val ordered = videos.sortedBy { it.name }
        val entries = ordered.mapIndexed { i, f ->
            val label = if (ordered.size == 1) "正片" else f.name.substringBeforeLast('.', f.name).take(28)
            QuarkEpisodeParser.Entry(number = i + 1, label = label, main = true, file = f)
        }
        return DiskMatch(folderName.ifBlank { fallbackTitle }, entries, "视频")
    }

    /**
     * 我的网盘按剧名匹配目录并聚合成集；无匹配返回 null。
     * 兜底路径：根目录名字匹配的目录/视频，外加「来自：分享」类转存夹里看一层。
     * 注意：分享方常把目录改名成拆字/谐音，剧名匹配不到属常态——优先走 [savedMatch] 的转存记录。
     */
    suspend fun diskMatch(kit: QuarkShareKit, title: String): DiskMatch? = withContext(Dispatchers.IO) {
        val needle = normalize(title)
        if (needle.isBlank()) return@withContext null
        val root = runCatching { kit.listFiles("0").getOrNull() }.getOrNull().orEmpty()
        fun score(name: String): Int {
            val n = normalize(name)
            return when {
                n.isBlank() -> 0
                n == needle -> 3
                n.contains(needle) && needle.length >= 2 -> 2
                needle.contains(n) && n.length >= 2 -> 1
                else -> 0
            }
        }
        var bestDir: Pair<QuarkShareKit.QuarkFile, Int>? = null
        var bestVideo: Pair<QuarkShareKit.QuarkFile, Int>? = null
        fun consider(f: QuarkShareKit.QuarkFile, bonus: Int = 0) {
            val s = score(f.name) + bonus
            if (s <= 0) return
            if (f.dir) {
                if (bestDir == null || s > bestDir!!.second) bestDir = f to s
            } else if (kit.isVideo(f)) {
                if (bestVideo == null || s > bestVideo!!.second) bestVideo = f to s
            }
        }
        root.forEach { consider(it) }
        root.filter { it.dir && (it.name.contains("来自") || it.name.contains("分享")) }.forEach { stash ->
            runCatching { kit.listFiles(stash.fid).getOrNull() }.getOrNull().orEmpty().forEach { consider(it) }
        }
        // 新布局：Padas转存 / 分类（电影、电视剧…）/ 条目目录
        QuarkSaveLayout.pickRootDir(root)?.let { saveRoot ->
            runCatching { kit.listFiles(saveRoot.fid).getOrNull() }.getOrNull().orEmpty()
                .filter { it.dir }
                .forEach { categoryDir ->
                    runCatching { kit.listFiles(categoryDir.fid).getOrNull() }.getOrNull().orEmpty().forEach { consider(it) }
                }
        }
        bestDir?.first?.let { dir ->
            val children = runCatching { kit.listFiles(dir.fid).getOrNull() }.getOrNull().orEmpty()
            val videos = collectVideos(kit, children)
            if (videos.isNotEmpty()) return@withContext buildMatch(videos, dir.name, title)
        }
        bestVideo?.first?.let { video ->
            return@withContext buildMatch(listOf(video), video.name, title)
        }
        null
    }

    /**
     * 按本地转存记录（topFid）读取刚转存到网盘的内容。
     * 不依赖目录名，分享被改名也能认出来；内容已被删除/失效时返回 null。
     */
    suspend fun savedMatch(kit: QuarkShareKit, record: QuarkTransferStore.Record): DiskMatch? = withContext(Dispatchers.IO) {
        val topFid = record.topFid.takeIf { it.isNotBlank() } ?: return@withContext null
        val fallback = record.itemTitle.ifBlank { record.savedName }.ifBlank { "已转存内容" }
        if (record.isDir) {
            val children = runCatching { kit.listFiles(topFid).getOrNull() }.getOrNull() ?: return@withContext null
            val videos = collectVideos(kit, children)
            if (videos.isEmpty()) return@withContext null
            buildMatch(videos, record.savedName.ifBlank { fallback }, fallback)
        } else {
            val name = record.savedName.ifBlank { fallback }
            buildMatch(listOf(QuarkShareKit.QuarkFile(topFid, name, dir = false, size = 0, category = 1)), name, fallback)
        }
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

    /**
     * 一键转存：解析分享链接 → 存到「我的网盘 / Padas转存 / 分类」（按需建目录）
     * → 找到首个可播视频（并返回顶层 fid 供持久化）。
     */
    suspend fun transfer(kit: QuarkShareKit, hit: MediaHit, item: MediaItem): TransferOutcome {
        val link = withContext(Dispatchers.IO) { WpzSouSearch().resolveLink(hit.id) }
            .getOrElse { return TransferOutcome(false, "转链失败：${it.message ?: "资源失效"}") }
        val target = runCatching { QuarkSaveLayout.resolveTarget(kit, item) }.getOrNull()
            ?: QuarkSaveLayout.Target("0", QuarkSaveLayout.categoryFor(item), "0", "我的网盘")
        val saved = runCatching { kit.saveShare(link, toPdirFid = target.dirFid, targetLabel = target.label) }
            .getOrElse { return TransferOutcome(false, it.message ?: "转存失败") }
        if (!saved.ok) return TransferOutcome(false, saved.msg)
        val savedName = saved.title.ifBlank { hit.title }
        val topFid = saved.topFids.firstOrNull().orEmpty()
        var isDir = false
        var video: QuarkShareKit.QuarkFile? = null
        if (topFid.isNotBlank()) {
            val children = withContext(Dispatchers.IO) {
                runCatching { kit.listFiles(topFid).getOrNull() }.getOrNull()
            }.orEmpty()
            if (children.isNotEmpty()) {
                isDir = true
                val videos = withContext(Dispatchers.IO) { collectVideos(kit, children) }
                if (videos.isNotEmpty()) video = buildMatch(videos, savedName, hit.title).entries.firstOrNull()?.file
            } else {
                // 顶层 fid 可能是单个视频文件：试取一次直链确认可播
                val probe = withContext(Dispatchers.IO) {
                    runCatching { kit.resolvePlay(topFid, savedName).getOrDefault(emptyList()) }.getOrDefault(emptyList())
                }
                if (probe.isNotEmpty()) {
                    video = QuarkShareKit.QuarkFile(topFid, savedName, dir = false, size = 0, category = 1)
                }
            }
        }
        if (video == null) {
            video = withContext(Dispatchers.IO) { firstSavedVideo(kit, saved.topFids, hit.title) }
        }
        return TransferOutcome(
            ok = true,
            msg = saved.msg,
            firstVideo = video,
            title = savedName,
            topFid = topFid,
            isDir = isDir,
            savedTo = target.label,
        )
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
