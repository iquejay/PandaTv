package app.panda.tv.shortline

import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.tvbox.QuarkSaveLayout
import app.panda.tv.tvbox.QuarkTransferStore

/** 短剧「更多」二级页的取数入口；可用短字符串序列化进导航 Bundle。 */
sealed class ShortDramaMoreKey {
    data object RANK : ShortDramaMoreKey()
    data object NEW : ShortDramaMoreKey()
    data object DISCOVER : ShortDramaMoreKey()
    data object MY_QUARK : ShortDramaMoreKey()
    data object CONTINUE : ShortDramaMoreKey()
    data class CATEGORY(val keyword: String) : ShortDramaMoreKey()

    val title: String
        get() = when (this) {
            RANK -> "热播榜"
            NEW -> "最新上线"
            DISCOVER -> "猜你想看"
            MY_QUARK -> "我的夸克转存"
            CONTINUE -> "继续观看"
            is CATEGORY -> keyword
        }

    fun encode(): String = when (this) {
        RANK -> "RANK"
        NEW -> "NEW"
        DISCOVER -> "DISCOVER"
        MY_QUARK -> "MY_QUARK"
        CONTINUE -> "CONTINUE"
        is CATEGORY -> "CATEGORY:$keyword"
    }

    companion object {
        fun decode(raw: String?): ShortDramaMoreKey? = when {
            raw == null -> null
            raw == "RANK" -> RANK
            raw == "NEW" -> NEW
            raw == "DISCOVER" -> DISCOVER
            raw == "MY_QUARK" -> MY_QUARK
            raw == "CONTINUE" -> CONTINUE
            raw.startsWith("CATEGORY:") -> raw.removePrefix("CATEGORY:").takeIf { it.isNotBlank() }?.let(::CATEGORY)
            else -> null
        }
    }
}

/** 短剧首页的一行分块横滑数据；[moreKey] 为空时行尾不显示「更多」。 */
data class ShortDramaBlock(
    val key: String,
    val title: String,
    val items: List<MediaItem>,
    val moreKey: ShortDramaMoreKey? = null,
    val ranked: Boolean = false,
    val sourceTag: String = "",
) {
    /** 同 key 的块内容是否一致（用于避免刷新时整列表重建）。 */
    fun sameContent(other: ShortDramaBlock): Boolean =
        key == other.key && title == other.title && items == other.items && ranked == other.ranked

    companion object {
        fun continueRow(items: List<MediaItem>) =
            ShortDramaBlock("continue", "继续观看", items, moreKey = ShortDramaMoreKey.CONTINUE, sourceTag = "history")

        fun rankRow(items: List<MediaItem>) =
            ShortDramaBlock("rank", "热播榜", items, moreKey = ShortDramaMoreKey.RANK, ranked = true, sourceTag = ShortLineCategories.HOT)

        fun newRow(items: List<MediaItem>) =
            ShortDramaBlock("new", "最新上线", items, moreKey = ShortDramaMoreKey.NEW, sourceTag = ShortLineCategories.NEW)

        fun categoryRow(keyword: String, items: List<MediaItem>) =
            ShortDramaBlock("cat:$keyword", keyword, items, moreKey = ShortDramaMoreKey.CATEGORY(keyword), sourceTag = keyword)

        fun discoverRow(items: List<MediaItem>) =
            ShortDramaBlock("discover", "猜你想看", items, moreKey = ShortDramaMoreKey.DISCOVER, sourceTag = "discover")

        fun quarkRow(items: List<MediaItem>) =
            ShortDramaBlock("myquark", "我的夸克转存", items, moreKey = ShortDramaMoreKey.MY_QUARK, sourceTag = "quark")

        /**
         * 转存记录 → 短剧条目：只收真实落点分类为「短剧」的记录（旧记录按标题短剧标记兜底），
         * 电影 / 电视剧 / 综艺等一律不进短剧页「我的夸克转存」行与搜索结果。
         */
        fun quarkItems(records: List<QuarkTransferStore.Record>): List<MediaItem> =
            records.filter { QuarkSaveLayout.isShortDramaTransfer(it) }.map { r ->
                MediaItem(
                    id = r.itemId,
                    title = r.itemTitle.ifBlank { r.savedName }.ifBlank { "未命名" },
                    type = MediaType.TV,
                    genres = listOf(QuarkSaveLayout.DIR_SHORT),
                    year = null,
                )
            }
    }
}
