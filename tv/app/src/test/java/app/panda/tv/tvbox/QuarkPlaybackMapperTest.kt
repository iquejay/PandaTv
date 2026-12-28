package app.panda.tv.tvbox

import app.panda.tv.model.Quality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QuarkPlaybackMapperTest {

    @Test fun mapsQuarkResolutionLabelsByMeasuredTiers() {
        assertEquals(Quality.Q4K, QuarkPlaybackMapper.quality("4k"))
        assertEquals(Quality.Q1080P, QuarkPlaybackMapper.quality("2k"))
        assertEquals(Quality.Q720P, QuarkPlaybackMapper.quality("super"))
        assertEquals(Quality.Q480P, QuarkPlaybackMapper.quality("high"))
        assertEquals(Quality.Q480P, QuarkPlaybackMapper.quality("normal"))
        assertEquals("720P", QuarkPlaybackMapper.tierLabel("SUPER"))
        assertEquals("实际清晰度 720P", QuarkPlaybackMapper.describe("super"))
    }

    @Test fun unknownOrBlankResolutionIsNotGuessed() {
        assertNull(QuarkPlaybackMapper.quality(null))
        assertNull(QuarkPlaybackMapper.quality(""))
        assertNull(QuarkPlaybackMapper.quality("ultra"))
        assertNull(QuarkPlaybackMapper.describe("ultra"))
    }
}
