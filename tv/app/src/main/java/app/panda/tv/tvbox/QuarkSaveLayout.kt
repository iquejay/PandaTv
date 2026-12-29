package app.panda.tv.tvbox

import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType

/** 宿主访问自己夸克网盘目录的最小只读/建目录接口（由 TvBoxManager 经内置插件 action 通道实现，单测可替身）。 */
interface QuarkDirOps {
    /** 列出目录子项；读取失败（网络 / 接口异常）返回 null，空目录返回空列表。 */
    suspend fun list(fid: String): List<QuarkDirEntry>?

    /** 确保 [parentFid] 下存在名为 [name] 的子目录，返回其 fid；失败返回 null。 */
    suspend fun ensureDir(parentFid: String, name: String): String?
}

data class QuarkDirEntry(val fid: String, val name: String, val dir: Boolean, val size: Long = 0L, val updatedAt: Long = 0L)

/**
 * 夸克转存目录布局（§3.4）。
 *
 * 约定：转存统一放到根目录下的「PandaTV转存」，按类型分类：
 *   电影 / 电视剧 / 综艺 / 短剧 / 动漫 / 纪录片 / 其他
 * 分类目录按需创建；旧拼写「Padas转存」只读兼容（继续沿用已有目录，不新建）。
 */
object QuarkSaveLayout {
    const val ROOT_DIR = "PandaTV转存"
    const val LEGACY_ROOT_DIR = "Padas转存"
    const val DIR_MOVIE = "电影"
    const val DIR_TV = "电视剧"
    const val DIR_VARIETY = "综艺"
    const val DIR_SHORT = "短剧"
    const val DIR_ANIME = "动漫"
    const val DIR_DOC = "纪录片"
    const val DIR_OTHER = "其他"

    /** 转存落点：转存根目录 fid + 分类名 + 分类子目录 fid + 可读文案。 */
    data class Target(
        val rootFid: String,
        val category: String,
        val dirFid: String,
        val label: String,
    )

    private val SHORT_TITLE_RE = Regex("短剧|微短剧|迷你剧")

    /** 标题是否带短剧标记（短剧 / 微短剧 / 迷你剧）。 */
    fun isShortDramaTitle(title: String?): Boolean = !title.isNullOrBlank() && SHORT_TITLE_RE.containsMatchIn(title)

    /**
     * 转存记录是否短剧：有分类字段时以真实落点分类为准；旧记录（无分类字段）才按标题短剧标记兜底。
     * 短剧页「我的夸克转存」只展示这里判为短剧的记录，电影 / 电视剧 / 综艺等不混入。
     */
    fun isShortDramaTransfer(record: QuarkTransferStore.Record): Boolean =
        if (record.category.isNotBlank()) {
            record.category == DIR_SHORT
        } else {
            isShortDramaTitle(record.hitTitle) || isShortDramaTitle(record.savedName) || isShortDramaTitle(record.itemTitle)
        }

    fun isShortDrama(item: MediaItem): Boolean =
        isShortDramaTitle(item.title) || item.genres.any { isShortDramaTitle(it) }

    /** 条目类型 → 分类目录名；短剧（标题 / 标签含「短剧」「微短剧」）优先归「短剧」。 */
    fun categoryFor(item: MediaItem): String = when {
        isShortDrama(item) -> DIR_SHORT
        item.type == MediaType.MOVIE -> DIR_MOVIE
        item.type == MediaType.TV -> DIR_TV
        item.type == MediaType.VARIETY -> DIR_VARIETY
        item.type == MediaType.ANIME -> DIR_ANIME
        item.type == MediaType.DOC -> DIR_DOC
        else -> DIR_OTHER
    }

    private val TV_TITLE_RE =
        Regex("""第\s*[0-9一二三四五六七八九十百零两]+\s*[集话期季部]|全\s*\d+\s*集|更新至|连载|电视剧|剧集|\bEP?\d+\b""", RegexOption.IGNORE_CASE)

    /** 仅标题（如分享搜索结果）的兜底分类：短剧 > 综艺/动漫/纪录片 > 电视剧（集数/连载特征）> 电影。 */
    fun categoryForTitle(title: String): String {
        val t = title.trim()
        return when {
            isShortDramaTitle(t) -> DIR_SHORT
            t.contains("综艺") -> DIR_VARIETY
            t.contains("动漫") || t.contains("番剧") || t.contains("动画片") -> DIR_ANIME
            t.contains("纪录片") -> DIR_DOC
            TV_TITLE_RE.containsMatchIn(t) -> DIR_TV
            else -> DIR_MOVIE
        }
    }

    /** 分享搜索结果是否短剧（短剧页「网盘公开分享」线路用）：分类判定归类为短剧即算。 */
    fun isShortDramaShareTitle(title: String?): Boolean = isShortDramaTitle(title) || categoryForTitle(title.orEmpty()) == DIR_SHORT

    /** 找转存根目录：精确「PandaTV转存」→ 旧拼写「Padas转存」→ 其它名字含「转存」且非「来自：分享」的目录。 */
    fun pickRootDir(rootFiles: List<QuarkDirEntry>): QuarkDirEntry? {
        val dirs = rootFiles.filter { it.dir }
        val exact = dirs.firstOrNull { it.name.trim() == ROOT_DIR }
        if (exact != null) return exact
        val legacy = dirs.firstOrNull { it.name.trim() == LEGACY_ROOT_DIR }
        if (legacy != null) return legacy
        return dirs.firstOrNull { it.name.contains("转存") && !it.name.contains("来自") }
    }

    fun findDir(children: List<QuarkDirEntry>, name: String): QuarkDirEntry? =
        children.firstOrNull { it.dir && it.name.trim() == name }

    suspend fun resolveTarget(ops: QuarkDirOps, item: MediaItem): Target =
        resolveTargetForCategory(ops, categoryFor(item))

    suspend fun resolveTargetForTitle(ops: QuarkDirOps, title: String): Target =
        resolveTargetForCategory(ops, categoryForTitle(title))

    /**
     * 本次转存目标：根目录找「PandaTV转存」（旧「Padas转存」沿用）→ 没有则创建；
     * 分类子目录没有则创建（按需）。任一步失败降级：分类失败 → 存到转存根目录；根失败 → 存到网盘根目录。
     */
    suspend fun resolveTargetForCategory(ops: QuarkDirOps, category: String): Target {
        val rootFiles = runCatching { ops.list("0") }.getOrNull().orEmpty()
        val root = pickRootDir(rootFiles) ?: run {
            val fid = ops.ensureDir("0", ROOT_DIR) ?: return Target("0", category, "0", "我的网盘")
            QuarkDirEntry(fid, ROOT_DIR, dir = true)
        }
        val children = runCatching { ops.list(root.fid) }.getOrNull().orEmpty()
        val catDir = findDir(children, category)
        val catFid = catDir?.fid
            ?: ops.ensureDir(root.fid, category)
            ?: return Target(root.fid, category, root.fid, "我的网盘 / ${root.name}")
        return Target(root.fid, category, catFid, "我的网盘 / ${root.name} / $category")
    }
}
