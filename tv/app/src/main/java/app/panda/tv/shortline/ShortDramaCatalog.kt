package app.panda.tv.shortline

import app.panda.tv.model.MediaItem

/**
 * 短剧海报墙当前会话的本地条目表（`sl:...` → MediaItem）。
 * `openPlayer` 只拿到条目 id；由这里找回标题 / 海报 / 集数，不写入豆瓣索引与自动选源。
 * 进程重建后查不到时由 [ShortLineRuntime.detailItem] 按远端 id 重新取详情兜底。
 */
object ShortDramaCatalog {
    private const val LIMIT = 512
    private val items = object : LinkedHashMap<String, MediaItem>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MediaItem>?): Boolean = size > LIMIT
    }

    @Synchronized
    fun remember(item: MediaItem) {
        if (ShortDramaRoute.isShortDrama(item.id)) items[item.id] = item
    }

    @Synchronized
    fun find(id: String): MediaItem? = items[id]
}
