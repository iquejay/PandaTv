package app.panda.tv.shortline

import app.panda.tv.data.Normalize
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.tvbox.QuarkSaveLayout
import app.panda.tv.tvbox.QuarkTransferStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortDramaBlocksTest {

    @Test
    fun `more key round trips through encode and decode`() {
        val keys = listOf(
            ShortDramaMoreKey.RANK,
            ShortDramaMoreKey.NEW,
            ShortDramaMoreKey.DISCOVER,
            ShortDramaMoreKey.MY_QUARK,
            ShortDramaMoreKey.CONTINUE,
            ShortDramaMoreKey.CATEGORY("霸总"),
        )
        for (key in keys) {
            assertEquals(key, ShortDramaMoreKey.decode(key.encode()))
        }
        assertNull(ShortDramaMoreKey.decode(""))
        assertNull(ShortDramaMoreKey.decode("CATEGORY:"))
        assertEquals("热播榜", ShortDramaMoreKey.RANK.title)
        assertEquals("霸总", ShortDramaMoreKey.CATEGORY("霸总").title)
    }

    @Test
    fun `block factories keep source tags and ranked flags`() {
        val items = listOf(MediaItem(id = "sl:local-b|abc", title = "一道划痕，满城风雨", type = MediaType.TV, genres = emptyList()))
        val rank = ShortDramaBlock.rankRow(items)
        assertEquals("rank", rank.key)
        assertEquals(ShortDramaMoreKey.RANK, rank.moreKey)
        assertTrue(rank.ranked)
        assertEquals(ShortLineCategories.HOT, rank.sourceTag)

        val category = ShortDramaBlock.categoryRow("霸总", items)
        assertEquals("cat:霸总", category.key)
        assertEquals(ShortDramaMoreKey.CATEGORY("霸总"), category.moreKey)
        assertFalse(category.ranked)
        assertEquals("霸总", category.sourceTag)

        assertTrue(ShortDramaBlock.rankRow(items).sameContent(ShortDramaBlock.rankRow(items)))
        assertFalse(ShortDramaBlock.rankRow(items).sameContent(ShortDramaBlock.rankRow(items.take(0))))
    }

    @Test
    fun `cursor helpers stop when a page is empty or cursor does not advance`() {
        assertEquals("2", ShortDramaBlockCursor.nextPage(listOf(ShortLineItem("a", "A")), 1))
        assertEquals("", ShortDramaBlockCursor.nextPage(emptyList(), 1))
        assertEquals("next", ShortDramaBlockCursor.nextSdkCursor("next", hasMore = true, prev = ""))
        assertEquals("", ShortDramaBlockCursor.nextSdkCursor("next", hasMore = false, prev = ""))
        assertEquals("", ShortDramaBlockCursor.nextSdkCursor("same", hasMore = true, prev = "same"))
        assertEquals("", ShortDramaBlockCursor.nextSdkCursor("  ", hasMore = true, prev = ""))
    }

    @Test
    fun `quark row items only contain short drama transfers`() {
        // 写入侧：短剧分享转存落到「PandaTV转存/短剧」，记录分类为短剧
        val savedShort = QuarkTransferStore.Record(
            itemId = "ql:short-1",
            itemTitle = "闪婚",
            savedName = "闪婚",
            topFid = "f1",
            savedAt = 10L,
            category = QuarkSaveLayout.DIR_SHORT,
        )
        // 旧记录无分类字段：标题带短剧标记 → 仍算短剧
        val legacyShort = QuarkTransferStore.Record(
            itemId = "ql:short-2",
            itemTitle = "霸总的契约新娘 短剧",
            savedName = "霸总的契约新娘",
            topFid = "f2",
            savedAt = 9L,
        )
        // 电影 / 电视剧 / 综艺记录不得混入
        val movie = QuarkTransferStore.Record(itemId = "ql:movie", itemTitle = "满江红", savedName = "满江红 4K", topFid = "f3", savedAt = 8L, category = QuarkSaveLayout.DIR_MOVIE)
        val tv = QuarkTransferStore.Record(itemId = "ql:tv", itemTitle = "九门", savedName = "九门 全30集", topFid = "f4", savedAt = 7L, category = QuarkSaveLayout.DIR_TV)
        val variety = QuarkTransferStore.Record(itemId = "ql:var", itemTitle = "奔跑吧", savedName = "奔跑吧", topFid = "f5", savedAt = 6L, category = QuarkSaveLayout.DIR_VARIETY)

        val items = ShortDramaBlock.quarkItems(listOf(savedShort, legacyShort, movie, tv, variety))
        assertEquals(listOf("ql:short-1", "ql:short-2"), items.map { it.id })
        assertEquals(listOf("闪婚", "霸总的契约新娘 短剧"), items.map { it.title })
        assertTrue(items.all { QuarkSaveLayout.DIR_SHORT in it.genres })
        assertEquals("myquark", ShortDramaBlock.quarkRow(items).key)
        assertEquals(ShortDramaMoreKey.MY_QUARK, ShortDramaBlock.quarkRow(items).moreKey)
    }

    @Test
    fun `local item posters on external signed hosts are allowed only for local ids`() {
        val signed = "https://p3-reading-sign.fqnovelpic.com/novel-pic/abc~tplv-81nmtwyey9-superreso-aifit:400:0.heic?lk3s=64477e16"
        // 默认（豆瓣条目）不放行外部图床
        assertNull(Normalize.imageUrl(signed))
        // 短剧封面走显式放行
        assertEquals(signed, Normalize.imageUrl(signed, allowExternal = true))
        // 非 http/https 协议的伪封面一律拒绝
        assertNull(Normalize.imageUrl("javascript:alert(1)", allowExternal = true))
        assertNull(Normalize.imageUrl("file:///sdcard/a.jpg", allowExternal = true))
        // 带 userInfo 的 URL 始终拒绝
        assertNull(Normalize.imageUrl("https://user:pass@example.org/a.jpg", allowExternal = true))
    }

    @Test
    fun `short drama artwork normalizes transfer and share titles for poster lookup`() {
        assertEquals("霸总娇妻是大佬", ShortDramaArtwork.coreTitle("【热门短剧】霸总娇妻是大佬"))
        assertEquals("霸总的天降娇妻超飒绝", ShortDramaArtwork.coreTitle("霸总的天降娇妻超飒绝 (15集) | 短剧"))
        assertEquals("霸总的替嫁娇妻", ShortDramaArtwork.coreTitle("霸总的替嫁娇妻（合集）"))
        assertEquals("霸总娇妻是大佬", ShortDramaArtwork.displayTitle("【热门短剧】霸总娇妻是大佬"))

        assertTrue(ShortDramaArtwork.matches("【热门短剧】霸总娇妻是大佬", "霸总娇妻是大佬"))
        assertTrue(ShortDramaArtwork.matches("战神，我从北境归来", "战神，我从北境归来 短剧"))
        assertFalse(ShortDramaArtwork.matches("霸总", "霸总娇妻是大佬"))
        assertFalse(ShortDramaArtwork.matches("战神归来", "霸总的天降娇妻超飒绝"))
    }
}
