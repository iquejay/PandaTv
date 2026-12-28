package app.panda.tv.tvbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareSearchTest {

    @Test
    fun parseFiltersUnavailableAndSortsByQualityThenTime() {
        val json = """
            {"items":[
              {"id":"a1","title":"满江红 2023 1080P 中字","updatedAt":"2026-12-01T10:00:00Z","linkStatus":"available"},
              {"id":"a2","title":"满江红 4K HDR 60FPS 2.3GB","updatedAt":"2026-11-01T10:00:00Z","linkStatus":"available"},
              {"id":"a3","title":"满江红 4K 已失效","updatedAt":"2026-12-20T10:00:00Z","linkStatus":"invalid"},
              {"id":"a4","title":"满江红 4K HDR 60FPS 2.3GB","updatedAt":"2026-10-01T10:00:00Z","linkStatus":"available"},
              {"id":"a5","title":"满江红 预告 纯享","updatedAt":"2026-12-25T10:00:00Z"}
            ]}
        """.trimIndent()
        val hits = ShareHitParser.parse(json)
        // a3 失效被滤掉；a4 与 a2 标题重复去重；4K 分最高排最前
        assertEquals(listOf("a2", "a1", "a5"), hits.map { it.id })
        assertTrue(hits.first().is4K)
        assertEquals("2.3GB", hits.first().size)
        assertFalse(hits[1].is4K)
    }

    @Test
    fun parseMalformedJsonReturnsEmpty() {
        assertTrue(ShareHitParser.parse("not-json").isEmpty())
        assertTrue(ShareHitParser.parse("{}").isEmpty())
    }

    @Test
    fun shareSortByLatestAndSize() {
        val hits = listOf(
            MediaHit("a", "A", false, 10, "1.5GB", "2026-12-01", "available"),
            MediaHit("b", "B", false, 30, "700MB", "2026-12-20", "available"),
            MediaHit("c", "C", false, 20, "12GB", "2026-11-11", "available"),
        )
        assertEquals(listOf("b", "c", "a"), ShareHitSort.apply(hits, ShareSort.GENERAL).map { it.id })
        assertEquals(listOf("b", "a", "c"), ShareHitSort.apply(hits, ShareSort.LATEST).map { it.id })
        assertEquals(listOf("c", "a", "b"), ShareHitSort.apply(hits, ShareSort.SIZE).map { it.id })
        assertEquals(0L, ShareHitSort.sizeBytes(""))
        assertEquals(1536L, ShareHitSort.sizeBytes("1.5KB"))
    }

    @Test
    fun shareLinkParserHandlesUrlTextAndBareId() {
        assertEquals("4f9a2b1c", QuarkShareLinkParser.shareId("https://pan.quark.cn/s/4f9a2b1c?pwd=8k2m"))
        assertEquals("8k2m", QuarkShareLinkParser.passcode("https://pan.quark.cn/s/4f9a2b1c?pwd=8k2m"))
        assertEquals("ab12cd34", QuarkShareLinkParser.shareId("分享给你 https://pan.quark.cn/s/ab12cd34 提取码：9x9x"))
        assertEquals("9x9x", QuarkShareLinkParser.passcode("分享给你 https://pan.quark.cn/s/ab12cd34 提取码：9x9x"))
        assertEquals("ab12cd34", QuarkShareLinkParser.shareId("  ab12cd34  "))
        assertTrue(QuarkShareLinkParser.looksValid("pan.quark.cn/s/ab12cd34"))
        assertNull(QuarkShareLinkParser.shareId("https://example.com/s/ab12cd34"))
        assertNull(QuarkShareLinkParser.shareId("这个不是链接"))
        assertFalse(QuarkShareLinkParser.looksValid("too short"))
        assertEquals("", QuarkShareLinkParser.passcode("https://pan.quark.cn/s/ab12cd34"))
    }

    @Test
    fun normalizerCleansQualityTagsAndYear() {
        assertEquals("满江红", QuarkNameNormalizer.cleanTitle("【4K HDR】满江红.2023.2160p.60fps.H265"))
        assertEquals("满江红", QuarkNameNormalizer.cleanTitle("满江红 2023 1080P 中字.mp4"))
        assertEquals(2023, QuarkNameNormalizer.yearOf("满江红.2023.4K"))
        assertEquals(2026, QuarkNameNormalizer.yearOf("某剧（2026）全40集"))
        assertNull(QuarkNameNormalizer.yearOf("无年份片名"))
    }

    @Test
    fun normalizedTopNameOnlyRenamesWhenCleaner() {
        assertEquals("满江红（2023）", QuarkNameNormalizer.normalizedTopName("满江红.2023.4K.HDR.60fps", isDir = true))
        assertNull(QuarkNameNormalizer.normalizedTopName("满江红", isDir = true))
        assertNull(QuarkNameNormalizer.normalizedTopName("满江红（2023）", isDir = true))
        assertEquals("满江红.mp4", QuarkNameNormalizer.normalizedTopName("满江红.2023.4K.mp4", isDir = false))
        assertNull(QuarkNameNormalizer.normalizedTopName("满江红.mp4", isDir = false))
        // 清洗后过短（单字）放弃改名，避免把文件改坏
        assertNull(QuarkNameNormalizer.normalizedTopName("4K", isDir = true))
    }
}
