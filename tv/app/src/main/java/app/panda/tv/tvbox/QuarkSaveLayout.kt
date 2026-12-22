package app.panda.tv.tvbox

import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType

/**
 * 夸克转存目录布局（本 fork 新增，独立文件，零上游冲突）。
 *
 * 用户约定：转存统一放到根目录下的「Padas转存」，并按其类型分类：
 *   电影 / 电视剧 / 综艺 / 短剧 / 动漫 / 纪录片
 * 分类目录「按需创建」：只有真的转存了该类资源时才建对应子目录。
 *
 * 兼容：若用户没建「Padas转存」（或删了），转存时自动在根目录创建；
 * 根目录朗读失败等异常时回退到根目录（"0"），不阻塞转存。
 */
object QuarkSaveLayout {
    const val ROOT_DIR = "Padas转存"
    const val DIR_MOVIE = "电影"
    const val DIR_TV = "电视剧"
    const val DIR_VARIETY = "综艺"
    const val DIR_SHORT = "短剧"
    const val DIR_ANIME = "动漫"
    const val DIR_DOC = "纪录片"
    const val DIR_OTHER = "其他"

    /** 转存落点：根目录 fid + 分类名 + 分类子目录 fid + 可读文案（我的网盘 / Padas转存 / 电影）。 */
    data class Target(
        val rootFid: String,
        val category: String,
        val dirFid: String,
        val label: String,
    )

    fun isShortDrama(item: MediaItem): Boolean {
        val hay = (listOf(item.title) + item.genres).joinToString(" ").lowercase()
        return hay.contains("短剧") || hay.contains("微短剧")
    }

    /** 条目类型 → 分类目录名；短剧（标题/标签含「短剧」「微短剧」）优先归「短剧」。 */
    fun categoryFor(item: MediaItem): String = when {
        isShortDrama(item) -> DIR_SHORT
        item.type == MediaType.MOVIE -> DIR_MOVIE
        item.type == MediaType.TV -> DIR_TV
        item.type == MediaType.VARIETY -> DIR_VARIETY
        item.type == MediaType.ANIME -> DIR_ANIME
        item.type == MediaType.DOC -> DIR_DOC
        else -> DIR_OTHER
    }

    /**
     * 只有标题（如分享搜索结果）时的兜底分类：没有条目类型可依据，按标题关键词粗判。
     * 短剧 > 综艺/动漫/纪录片 > 电视剧（集数/连载特征）> 电影。
     */
    private val TV_TITLE_RE = Regex("""第\s*[0-9一二三四五六七八九十百零两]+\s*[集话期季部]|全\s*\d+\s*集|更新至|连载|电视剧|剧集|\bEP?\d+\b""", RegexOption.IGNORE_CASE)

    fun categoryForTitle(title: String): String {
        val t = title.trim()
        return when {
            t.contains("短剧") || t.contains("微短剧") -> DIR_SHORT
            t.contains("综艺") -> DIR_VARIETY
            t.contains("动漫") || t.contains("番剧") || t.contains("动画片") -> DIR_ANIME
            t.contains("纪录片") -> DIR_DOC
            TV_TITLE_RE.containsMatchIn(t) -> DIR_TV
            else -> DIR_MOVIE
        }
    }

    /** 在根目录列表里找转存根目录：优先精确「Padas转存」，其次名字含「转存」且非「来自：分享」的目录。 */
    fun pickRootDir(rootFiles: List<QuarkShareKit.QuarkFile>): QuarkShareKit.QuarkFile? {
        val dirs = rootFiles.filter { it.dir }
        return dirs.firstOrNull { it.name.trim() == ROOT_DIR }
            ?: dirs.firstOrNull { it.name.contains("转存") && !it.name.contains("来自") }
    }

    fun findDir(children: List<QuarkShareKit.QuarkFile>, name: String): QuarkShareKit.QuarkFile? =
        children.firstOrNull { it.dir && it.name.trim() == name }

    /**
     * 解析本次转存的目标目录：
     *   根目录找「Padas转存」→ 没有则创建；分类子目录没有则创建（按需）。
     * 任一步失败都降级：分类失败 → 存到转存根目录；根失败 → 存到网盘根目录。
     */
    suspend fun resolveTarget(kit: QuarkShareKit, item: MediaItem): Target =
        resolveTargetForCategory(kit, categoryFor(item))

    /** 仅标题场景（夸克分享搜索页）用的落点解析：分类由 [categoryForTitle] 粗判，目录规则与条目转存一致。 */
    suspend fun resolveTargetForTitle(kit: QuarkShareKit, title: String): Target =
        resolveTargetForCategory(kit, categoryForTitle(title))

    suspend fun resolveTargetForCategory(kit: QuarkShareKit, category: String): Target {
        val rootFiles = kit.listFiles("0").getOrNull().orEmpty()
        val root = pickRootDir(rootFiles) ?: run {
            val fid = kit.ensureDir("0", ROOT_DIR).getOrNull()
                ?: return Target("0", category, "0", "我的网盘")
            QuarkShareKit.QuarkFile(fid, ROOT_DIR, dir = true, size = 0, category = 0)
        }
        val children = kit.listFiles(root.fid).getOrNull().orEmpty()
        val catDir = findDir(children, category)
        val catFid = catDir?.fid
            ?: kit.ensureDir(root.fid, category).getOrNull()
            ?: return Target(root.fid, category, root.fid, "我的网盘 / ${root.name}")
        return Target(root.fid, category, catFid, "我的网盘 / ${root.name} / $category")
    }
}
