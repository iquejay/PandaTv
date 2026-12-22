package app.panda.tv.tvbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 播放页手选「夸克网盘」线路时的快路径数据源（本 fork 新增，独立文件）。
 *
 * 旧路径：手工选夸克 → 插件 csp_Quark.searchContent → searchOwn 广度优先翻整个网盘（最多 120 个目录）
 * + 公开分享搜索，单次耗时超过插件 IPC 9s 超时，导致永远切不过去。
 *
 * 新路径：先用本地转存记录（QuarkTransferStore.topFid）直接定位目录/文件；
 * 没有记录时按剧名在根目录、旧分享夹和「Padas转存 / 分类」布局里兜底找目录。
 * 命中后交给插件 detail（own: 前缀）只读这一个目录，不再全盘扫描。
 */
object QuarkOwnLookup {

    /** 自己的网盘里找到的条目：目录或单个视频文件。 */
    data class Saved(val fid: String, val name: String, val isFolder: Boolean)

    private val STRIP_RE = Regex("[\\s·\\-_：:，,。.（）()【】\\[\\]《》!！?？@丨|]")

    private fun normalize(s: String): String = s.lowercase().replace(STRIP_RE, "")

    /** 名字相似度（0 不匹配；3 完全一致；2 候选包含目标；1 目标包含候选）。 */
    internal fun scoreName(candidate: String, needle: String): Int {
        if (needle.isBlank()) return 0
        val n = normalize(candidate)
        if (n.isBlank()) return 0
        return when {
            n == needle -> 3
            n.contains(needle) && needle.length >= 2 -> 2
            needle.contains(n) && n.length >= 2 -> 1
            else -> 0
        }
    }

    /**
     * 查找条目对应的网盘目录/视频。
     * 记录指向的目录已不存在（读到空列表）时会顺手清掉失效记录，再按剧名兜底。
     */
    suspend fun find(
        kit: QuarkShareKit,
        store: QuarkTransferStore?,
        itemId: String,
        title: String,
    ): Saved? = withContext(Dispatchers.IO) {
        if (store != null && itemId.isNotBlank()) {
            val record = store.get(itemId)
            if (record != null && record.topFid.isNotBlank()) {
                val name = record.savedName.ifBlank { record.itemTitle.ifBlank { title } }
                if (!record.isDir) {
                    return@withContext Saved(record.topFid, name, isFolder = false)
                }
                val listed = kit.listFiles(record.topFid)
                val children = listed.getOrNull()
                if (children != null) {
                    if (children.isNotEmpty()) return@withContext Saved(record.topFid, name, isFolder = true)
                    // 网盘里已删/失效：清掉过期记录，走按剧名兜底
                    store.remove(itemId)
                }
                // 读取失败（网络/接口异常）时不删记录，直接走兜底查找
            }
        }
        findByName(kit, title)
    }

    private suspend fun findByName(kit: QuarkShareKit, title: String): Saved? {
        val needle = normalize(title)
        if (needle.isBlank()) return null
        val root = runCatching { kit.listFiles("0").getOrNull() }.getOrNull().orEmpty()
        var bestDir: Pair<QuarkShareKit.QuarkFile, Int>? = null
        var bestVideo: Pair<QuarkShareKit.QuarkFile, Int>? = null
        fun consider(f: QuarkShareKit.QuarkFile, bonus: Int = 0) {
            val s = scoreName(f.name, needle) + bonus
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
        // 新布局：Padas转存 / 分类 / 条目目录或文件（加 1 分优先于根目录同名旧夹）
        QuarkSaveLayout.pickRootDir(root)?.let { saveRoot ->
            runCatching { kit.listFiles(saveRoot.fid).getOrNull() }.getOrNull().orEmpty()
                .filter { it.dir }
                .forEach { category ->
                    runCatching { kit.listFiles(category.fid).getOrNull() }.getOrNull().orEmpty()
                        .forEach { consider(it, bonus = 1) }
                }
        }
        bestDir?.first?.let { return Saved(it.fid, it.name, isFolder = true) }
        bestVideo?.first?.let { return Saved(it.fid, it.name, isFolder = false) }
        return null
    }
}
