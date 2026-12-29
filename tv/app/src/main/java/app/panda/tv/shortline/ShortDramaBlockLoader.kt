package app.panda.tv.shortline

import app.panda.tv.model.MediaItem
import app.panda.tv.shortline.ShortDramaMoreKey.CATEGORY
import app.panda.tv.shortline.ShortDramaMoreKey.CONTINUE
import app.panda.tv.shortline.ShortDramaMoreKey.DISCOVER
import app.panda.tv.shortline.ShortDramaMoreKey.MY_QUARK
import app.panda.tv.shortline.ShortDramaMoreKey.NEW
import app.panda.tv.shortline.ShortDramaMoreKey.RANK

/** 二级页 / 分块首页的一页数据；cursor 为空表示没有更多。 */
data class ShortDramaBlockPage(
    val items: List<MediaItem> = emptyList(),
    val cursor: String = "",
)

/** 游标与分页的纯逻辑（JVM 单测）。 */
object ShortDramaBlockCursor {
    /** 关键词分页：page 从 1 开始，只有返回非空才给出下一页页码。 */
    fun nextPage(items: List<ShortLineItem>, page: Int): String =
        if (items.isEmpty()) "" else "${page + 1}"

    /** 原生 SDK 游标：hasMore 为真且游标变化时才继续。 */
    fun nextSdkCursor(next: String?, hasMore: Boolean, prev: String): String {
        if (!hasMore) return ""
        val n = next.orEmpty().trim()
        return if (n.isEmpty() || n == prev) "" else n
    }
}

/**
 * 短剧分块取数：保留来源标签，不打平。
 * - 热播榜 / 最新上线 / 猜你想看 / 分类：优先原生 SDK（`ShortLineLocalSdk`）独立通道与游标；
 * - 其它线路（local-a / gateway / cloud）退回关键词搜索逐页，保证线路切换后仍可用；
 * - 「我的夸克转存」「继续观看」由界面读本地记录与历史，不走网络。
 */
class ShortDramaBlockLoader(private val runtime: ShortLineRuntime) {

    private val origin: ShortLineKey get() = runtime.activeKey() ?: runtime.preferredKey()

    suspend fun page(key: ShortDramaMoreKey, cursor: String = ""): ShortDramaBlockPage {
        val source = runtime.sourceFor(origin)
        val sdk = source as? ShortLineLocalSdk
        return when (key) {
            RANK -> sdk?.rankPage(cursor)?.mapped(origin, ShortLineCategories.HOT)
                ?: fallback(source, ShortLineCategories.HOT, ShortLineCategories.HOT, cursor)
            NEW -> sdk?.newReleasesPage(cursor)?.mapped(origin, ShortLineCategories.NEW)
                ?: fallback(source, ShortLineCategories.HOT, ShortLineCategories.NEW, cursor)
            DISCOVER -> sdk?.discoverPage(cursor)?.mapped(origin, "")
                ?: fallback(source, ShortLineSource.HOME_KEYWORD, "", cursor)
            is CATEGORY -> sdk?.keywordPage(key.keyword, cursor)?.mapped(origin, key.keyword)
                ?: fallback(source, key.keyword, key.keyword, cursor)
            MY_QUARK, CONTINUE -> ShortDramaBlockPage()
        }
    }

    private suspend fun fallback(
        source: ShortLineSource?,
        keyword: String,
        category: String,
        cursor: String,
    ): ShortDramaBlockPage {
        val page = cursor.toIntOrNull()?.takeIf { it >= 1 } ?: 1
        val list = if (source == null) emptyList() else runCatching { source.search(keyword, page) }.getOrNull().orEmpty()
        val mapped = list.map { ShortDramaRoute.toMediaItem(origin, it.copy(category = category)) }
        return ShortDramaBlockPage(mapped, ShortDramaBlockCursor.nextPage(list, page))
    }

    private fun ShortLineFeedPage.mapped(origin: ShortLineKey, category: String): ShortDramaBlockPage =
        ShortDramaBlockPage(
            items = items.map { ShortDramaRoute.toMediaItem(origin, if (category.isNotEmpty()) it.copy(category = category) else it) },
            cursor = cursor,
        )
}
