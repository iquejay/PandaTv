package app.panda.tv.quarkspider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuarkEpisodesTest {

    private fun file(name: String, fid: String = name) = QuarkEpisodes.File(fid, name, false, 100L)

    @Test
    fun recognizesVideoExtensions() {
        assertTrue(QuarkEpisodes.isVideoName("第1集.mp4"))
        assertTrue(QuarkEpisodes.isVideoName("EP02.MKV"))
        assertFalse(QuarkEpisodes.isVideoName("封面.jpg"))
        assertFalse(QuarkEpisodes.isVideoName("说明.txt"))
    }

    @Test
    fun groupsChineseEpisodeNumbersInOrder() {
        val group = QuarkEpisodes.group(
            listOf(file("剧名 第3集.mp4"), file("剧名 第1集.mp4"), file("剧名 第2集.mp4")),
            "兜底标题",
        )
        assertNotNull(group)
        assertEquals(3, group!!.entries.size)
        assertEquals(listOf("第1集", "第2集", "第3集"), group.entries.map { it.label })
        assertEquals(listOf("剧名 第1集.mp4", "剧名 第2集.mp4", "剧名 第3集.mp4"), group.entries.map { it.file.name })
    }

    @Test
    fun groupsSxxExxAndDropsDuplicatesKeepingLargest() {
        val group = QuarkEpisodes.group(
            listOf(
                QuarkEpisodes.File("f1", "Show.S01E01.720p.mp4", false, 100L),
                QuarkEpisodes.File("f2", "Show.S01E01.1080p.mp4", false, 300L),
                QuarkEpisodes.File("f3", "Show.S01E02.1080p.mp4", false, 300L),
            ),
            "fallback",
        )
        assertNotNull(group)
        assertEquals(2, group!!.entries.size)
        assertEquals("f2", group.entries[0].file.fid)
        assertEquals("第1集", group.entries[0].label)
        assertEquals("第2集", group.entries[1].label)
    }

    @Test
    fun returnsNullWhenFewerThanTwoRecognizableEntries() {
        assertNull(QuarkEpisodes.group(listOf(file("唯一的视频.mp4")), "标题"))
        assertNull(QuarkEpisodes.group(emptyList(), "标题"))
    }

    @Test
    fun skipsDirectories() {
        val dir = QuarkEpisodes.File("d1", "第1集", true, 0L)
        val group = QuarkEpisodes.group(listOf(dir, file("第1集.mp4"), file("第2集.mp4")), "标题")
        assertNotNull(group)
        assertEquals(2, group!!.entries.size)
        assertTrue(group.entries.none { it.file.dir })
    }

    @Test
    fun capsAtMaxEpisodes() {
        val files = (1..130).map { file("剧名 第${it}集.mp4") }
        val group = QuarkEpisodes.group(files, "标题")!!
        assertEquals(QuarkEpisodes.MAX_EPISODES, group.entries.size)
    }
}
