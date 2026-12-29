package app.panda.tv.shortline

import app.panda.tv.data.Normalize
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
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
}
