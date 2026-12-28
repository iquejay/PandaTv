package app.panda.tv.tvbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareFoldTest {
    private fun hit(id: String, title: String, score: Int = 0, size: String = "1GB") =
        MediaHit(id = id, title = title, is4K = score >= 100, score = score, size = size, updatedAt = "2026-12-20", linkStatus = "available")

    @Test fun groupsSameTitleAndYearIntoOneVersionGroup() {
        val hits = listOf(
            hit("a", "【4K HDR】满江红.2023.2160p.60fps", score = 130, size = "12GB"),
            hit("b", "满江红.2023.1080p.WEB-DL", score = 30, size = "4GB"),
            hit("c", "流浪地球2.2023.4K", score = 100),
            hit("d", "满江红.2023.720p", score = 0, size = "2GB"),
        )
        val groups = ShareFold.group(hits)
        assertEquals(2, groups.size)
        val first = groups[0]
        assertEquals("满江红", first.title)
        assertEquals(2023, first.year)
        assertEquals(3, first.count)
        assertEquals("a", first.best.id)
        assertEquals("满江红 (2023) · 3 个分享版本", first.label)
        assertEquals(listOf("a", "b", "d"), first.hits.map { it.id })
        assertEquals(1, groups[1].count)
        assertEquals("流浪地球2", groups[1].title)
    }

    @Test fun differentYearIsNotFolded() {
        val groups = ShareFold.group(
            listOf(
                hit("a", "某片.2023.4K"),
                hit("b", "某片.2024.1080p"),
            ),
        )
        assertEquals(2, groups.size)
        assertTrue(groups.all { it.count == 1 })
    }

    @Test fun singleHitGroupKeepsOriginalTitleAndIsNotCalledFolded() {
        val group = ShareFold.group(listOf(hit("x", "独行月球.2022.4K"))).single()
        assertEquals(1, group.count)
        assertEquals("独行月球 (2022) · 1 个分享版本", group.label)
    }

    @Test fun keyIgnoresCaseAndQualityTags() {
        assertEquals(
            ShareFold.keyOf(hit("a", "满江红.2023.4K")),
            ShareFold.keyOf(hit("b", "满江红 2023 1080p")),
        )
    }
}
