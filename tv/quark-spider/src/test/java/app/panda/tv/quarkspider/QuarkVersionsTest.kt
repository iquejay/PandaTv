package app.panda.tv.quarkspider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QuarkVersionsTest {

    private fun f(name: String, fid: String = name) = QuarkVersions.File(fid, name)

    @Test
    fun detectsQualityVersionsOfSameMovie() {
        val out = QuarkVersions.detect(
            listOf(
                f("沙丘2.2024.1080p.WEB-DL.mkv", "a"),
                f("沙丘2.2024.2160p.HDR.mkv", "b"),
            ),
        )
        assertEquals(listOf("4K HDR", "1080P"), out!!.map { it.label })
        assertEquals(listOf("b", "a"), out.map { it.fid })
    }

    @Test
    fun detectsDirectorCutAndOriginal() {
        val out = QuarkVersions.detect(
            listOf(
                f("流浪地球2.mkv", "a"),
                f("流浪地球2.导演剪辑版.1080p.mkv", "b"),
            ),
        )
        assertEquals(listOf("导演剪辑版 1080P", "原版"), out!!.map { it.label })
    }

    @Test
    fun rejectsDifferentMovies() {
        assertNull(
            QuarkVersions.detect(
                listOf(
                    f("沙丘2.2024.1080p.mkv", "a"),
                    f("星际穿越.2014.1080p.mkv", "b"),
                ),
            ),
        )
    }

    @Test
    fun rejectsSingleFileOrBlankBase() {
        assertNull(QuarkVersions.detect(listOf(f("沙丘2.1080p.mkv", "a"))))
        assertNull(
            QuarkVersions.detect(
                listOf(
                    f("4K.mkv", "a"),
                    f("1080p.mkv", "b"),
                ),
            ),
        )
    }

    @Test
    fun duplicateLabelsStayUnique() {
        val out = QuarkVersions.detect(
            listOf(
                f("片名.1080p.国语.mkv", "a"),
                f("片名.1080p.粤语.mkv", "b"),
            ),
        )
        assertEquals(2, out!!.map { it.label }.distinct().size)
    }

    @Test
    fun stripsCommonTagsFromTitle() {
        val base = QuarkVersions.baseName("沙丘2.2024.4K.HDR.mkv")
        assertEquals("沙丘2 2024", base)
        assertEquals(QuarkVersions.baseName("沙丘2.2024.1080p.mkv"), base)
    }
}
