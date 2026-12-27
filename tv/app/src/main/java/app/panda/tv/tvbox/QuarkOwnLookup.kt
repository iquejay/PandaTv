package app.panda.tv.tvbox

/**
 * 夸克网盘快路径数据源（§3.5）：播放页手选「夸克网盘」时不再全盘 BFS 扫盘，
 * 先按本地转存记录（topFid）直定位目录 / 文件；没有记录时按剧名在根目录、旧分享夹与
 * 「PandaTV转存 / 分类」布局里兜底查找。命中后宿主构造 `own:` vod 交插件 detail 只读该目录。
 */
object QuarkOwnLookup {

    data class Saved(val fid: String, val name: String, val isFolder: Boolean)

    private val STRIP_RE = Regex("[\\s·\\-_：:，,。.（）()【】\\[\\]《》!！?？@丨|]")
    private val VIDEO_EXT = setOf("mp4", "mkv", "mov", "avi", "ts", "flv", "wmv", "m4v", "webm", "rmvb", "mpg", "mpeg", "3gp")

    private fun normalize(s: String): String = s.lowercase().replace(STRIP_RE, "")

    internal fun isVideoName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in VIDEO_EXT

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
     * 查找条目对应的网盘目录 / 视频。记录指向的目录已不存在（读到空列表）时清掉失效记录再按剧名兜底；
     * 读取失败（网络 / 接口异常）时不删记录，直接走兜底查找。
     */
    suspend fun find(
        ops: QuarkDirOps,
        store: QuarkTransferStore?,
        itemId: String,
        title: String,
    ): Saved? {
        if (store != null && itemId.isNotBlank()) {
            val record = store.get(itemId)
            if (record != null && record.topFid.isNotBlank()) {
                val name = record.savedName.ifBlank { record.itemTitle.ifBlank { title } }
                if (!record.isDir) return Saved(record.topFid, name, isFolder = false)
                val children = runCatching { ops.list(record.topFid) }.getOrNull()
                if (children != null) {
                    if (children.isNotEmpty()) return Saved(record.topFid, name, isFolder = true)
                    store.remove(itemId)
                }
            }
        }
        return findByName(ops, title)
    }

    private suspend fun findByName(ops: QuarkDirOps, title: String): Saved? {
        val needle = normalize(title)
        if (needle.isBlank()) return null
        val root = runCatching { ops.list("0") }.getOrNull().orEmpty()
        var bestDir: Pair<QuarkDirEntry, Int>? = null
        var bestVideo: Pair<QuarkDirEntry, Int>? = null
        fun consider(f: QuarkDirEntry, bonus: Int = 0) {
            val s = scoreName(f.name, needle) + bonus
            if (s <= 0) return
            if (f.dir) {
                if (bestDir == null || s > bestDir!!.second) bestDir = f to s
            } else if (isVideoName(f.name)) {
                if (bestVideo == null || s > bestVideo!!.second) bestVideo = f to s
            }
        }
        root.forEach { consider(it) }
        root.filter { it.dir && (it.name.contains("来自") || it.name.contains("分享")) }.forEach { stash ->
            runCatching { ops.list(stash.fid) }.getOrNull().orEmpty().forEach { consider(it) }
        }
        QuarkSaveLayout.pickRootDir(root)?.let { saveRoot ->
            runCatching { ops.list(saveRoot.fid) }.getOrNull().orEmpty()
                .filter { it.dir }
                .forEach { category ->
                    runCatching { ops.list(category.fid) }.getOrNull().orEmpty().forEach { consider(it, bonus = 2) }
                }
        }
        bestDir?.first?.let { return Saved(it.fid, it.name, isFolder = true) }
        bestVideo?.first?.let { return Saved(it.fid, it.name, isFolder = false) }
        return null
    }
}
