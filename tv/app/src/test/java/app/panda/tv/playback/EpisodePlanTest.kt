package app.panda.tv.playback

import app.panda.tv.model.EpisodeSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EpisodePlanTest {

    @Test fun extrasAreSeparatedFromMainEpisodes() {
        val plan = EpisodePlanner.plan(
            listOf("第1集", "第2集", "第3集", "加更·第3集番外", "第4集", "特别篇：幕后花絮"),
        )
        requireNotNull(plan)
        assertEquals(listOf(true, true, true, false, true, false), plan.map { it.main })
        assertEquals(EpisodeSlot.GROUP_EXTRA, plan[3].group)
        assertEquals(listOf("正片", "加更·先导"), EpisodePlanner.groups(plan))
        assertEquals(listOf(1, 2, 3, 5), EpisodePlanner.numbers(plan, EpisodeSlot.GROUP_MAIN))
        assertEquals(listOf(4, 6), EpisodePlanner.numbers(plan, EpisodeSlot.GROUP_EXTRA))
        assertEquals(EpisodeSlot.GROUP_EXTRA, EpisodePlanner.groupOf(plan, 4))
        assertEquals(EpisodeSlot.GROUP_MAIN, EpisodePlanner.groupOf(plan, 2))
    }

    @Test fun playableFilterKeepsOnlyAvailableNumbers() {
        val plan = EpisodePlanner.plan(listOf("第1集", "第2集", "加更1", "第3集"))
        assertEquals(listOf(1, 4), EpisodePlanner.numbers(plan, EpisodeSlot.GROUP_MAIN, listOf(1, 3, 4)))
        assertEquals(listOf(3), EpisodePlanner.numbers(plan, EpisodeSlot.GROUP_EXTRA, listOf(1, 3, 4)))
    }

    @Test fun singleGroupReturnsNoPlan() {
        assertNull(EpisodePlanner.plan(listOf("第1集", "第2集", "第3集")))
        assertNull(EpisodePlanner.plan(listOf("加更1", "加更2")))
        assertNull(EpisodePlanner.plan(emptyList()))
    }

    @Test fun groupsOfNullIsEmpty() {
        assertEquals(emptyList<String>(), EpisodePlanner.groups(null))
    }
}
