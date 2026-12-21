package app.panda.tv.tvbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SourceGovernanceTest {
    private fun tempDir(): File = Files.createTempDirectory("panda-source-test").toFile().apply { deleteOnExit() }

    // ---- SourceOverridesStore：自动失效禁用 / 手动禁用 / 移除墓碑 ----

    @Test
    fun autoDisableAfterTwoConsecutiveDeadChecks() {
        val store = SourceOverridesStore(File(tempDir(), "overrides.json"))
        val key = "route1:siteA"
        assertFalse(store.recordDead(key, "站点A"))
        assertFalse(store.isExcluded(key))
        assertTrue(store.recordDead(key, "站点A"))
        val entry = store.get(key)
        assertNotNull(entry)
        assertTrue(entry!!.disabled)
        assertEquals(SiteOverride.REASON_DEAD, entry.disabledReason)
        assertEquals(2, entry.deadStreak)
        // 已自动禁用后再失败：不重复报“新触发”，原因保持 dead
        assertFalse(store.recordDead(key, "站点A"))
        assertTrue(store.isExcluded(key))
    }

    @Test
    fun aliveResetsStreakButDoesNotAutoEnable() {
        val store = SourceOverridesStore(File(tempDir(), "overrides.json"))
        val key = "route1:siteB"
        store.recordDead(key, "站点B")
        store.recordDead(key, "站点B")
        assertTrue(store.isExcluded(key))
        store.recordAlive(key, "站点B")
        assertEquals(0, store.get(key)!!.deadStreak)
        // 体检成功不自动复活：仍需用户点「启用」
        assertTrue(store.isExcluded(key))
        // 启用后清掉所有标记
        store.setEnabled(key, "站点B", true)
        assertFalse(store.isExcluded(key))
        assertNull(store.get(key))
    }

    @Test
    fun manualDisableKeepsReasonAndBlocksAutoReason() {
        val store = SourceOverridesStore(File(tempDir(), "overrides.json"))
        val key = "route1:siteC"
        store.setEnabled(key, "站点C", false)
        assertEquals(SiteOverride.REASON_MANUAL, store.get(key)!!.disabledReason)
        // 手动禁用期间体检失败只累计次数，不改成 dead
        store.recordDead(key, "站点C")
        store.recordDead(key, "站点C")
        assertEquals(SiteOverride.REASON_MANUAL, store.get(key)!!.disabledReason)
        assertEquals(2, store.get(key)!!.deadStreak)
        store.recordAlive(key, "站点C")
        assertEquals(SiteOverride.REASON_MANUAL, store.get(key)!!.disabledReason)
        assertTrue(store.isExcluded(key))
    }

    @Test
    fun removedTombstoneSurvivesReimportAndCanBeRestored() {
        val dir = tempDir()
        val file = File(dir, "overrides.json")
        val store = SourceOverridesStore(file)
        val key = "route1:siteD"
        store.remove(key, "站点D")
        assertTrue(store.isRemoved(key))
        assertTrue(store.isExcluded(key))
        // 墓碑期间体检失败不产生新禁用记录
        assertFalse(store.recordDead(key, "站点D"))
        store.recordAlive(key, "站点D")
        assertTrue(store.isRemoved(key))

        // 重新加载（模拟重新导入后的新进程读取）
        val reloaded = SourceOverridesStore(file)
        assertTrue(reloaded.isRemoved(key))
        assertEquals("站点D", reloaded.get(key)!!.name)
        reloaded.restore(key)
        assertFalse(reloaded.isRemoved(key))
        assertFalse(reloaded.isExcluded(key))

        // 清理墓碑只删 removed，不影响普通禁用
        reloaded.setEnabled("route1:siteE", "站点E", false)
        reloaded.remove("route1:siteF", "站点F")
        reloaded.purgeRemoved()
        assertNull(reloaded.get("route1:siteF"))
        assertTrue(reloaded.isExcluded("route1:siteE"))
    }

    // ---- TvBoxHealthStore：TTL / 排序权重 ----

    @Test
    fun healthSortKeyOrdersOkByLatencyThenUnknownSlowDead() {
        var now = 1_000_000L
        val store = TvBoxHealthStore(File(tempDir(), "health.json")) { now }
        store.putAll(
            listOf(
                SiteHealth("tvbox:okFast", SiteHealth.State.OK, 120, now),
                SiteHealth("tvbox:okSlowish", SiteHealth.State.OK, 900, now),
                SiteHealth("tvbox:slow", SiteHealth.State.SLOW, 4200, now),
                SiteHealth("tvbox:dead", SiteHealth.State.DEAD, 5000, now, "超时", SiteHealth.FailKind.TIMEOUT),
            )
        )
        val ordered = listOf("tvbox:dead", "tvbox:unknown", "tvbox:slow", "tvbox:okSlowish", "tvbox:okFast").sortedBy { key ->
            store.sortKeyIfFresh(key) ?: SiteHealth.UNKNOWN_ORDER
        }
        assertEquals(
            listOf("tvbox:okFast", "tvbox:okSlowish", "tvbox:unknown", "tvbox:slow", "tvbox:dead"),
            ordered,
        )
        // 6 小时后过期 → 不再影响排序
        now += SiteHealth.TTL_MS + 1
        assertNull(store.sortKeyIfFresh("tvbox:okFast"))
        assertEquals(SiteHealth.UNKNOWN_ORDER, store.sortKeyIfFresh("tvbox:dead") ?: SiteHealth.UNKNOWN_ORDER)
        assertEquals(SiteHealth.FailKind.TIMEOUT, store.getRaw("tvbox:dead")!!.failKind)
    }

    @Test
    fun healthStorePersistsAndTrims() {
        val file = File(tempDir(), "health.json")
        val now = 2_000_000L
        val store = TvBoxHealthStore(file) { now }
        store.put(SiteHealth("tvbox:a", SiteHealth.State.OK, 88, now))
        store.put(SiteHealth("tvbox:b", SiteHealth.State.DEAD, 3000, now, "HTTP 403", SiteHealth.FailKind.HTTP_4XX))
        val reloaded = TvBoxHealthStore(file) { now }
        val a = reloaded.get("tvbox:a")
        assertNotNull(a)
        assertEquals(SiteHealth.State.OK, a!!.state)
        assertEquals(88, a.latencyMs)
        val b = reloaded.get("tvbox:b")!!
        assertEquals(SiteHealth.FailKind.HTTP_4XX, b.failKind)
        assertEquals("HTTP 403", b.detail)
    }

    // ---- LiveHealthStore：隐藏失效频道 / 线路按延迟重排 ----

    private fun channel(id: String, vararg urls: String) =
        LiveChannel(id = id, name = id, group = "央视", lines = urls.map { LiveStreamLine(it) })

    private fun playlist(vararg channels: LiveChannel) =
        ParsedLivePlaylist(channels = channels.toList(), groups = listOf(LiveChannelGroup("央视", channels.toList())))

    @Test
    fun liveHealthHidesDeadChannelsAndSortsLines() {
        val store = LiveHealthStore(File(tempDir(), "live-health.json"))
        val now = System.currentTimeMillis()
        val raw = playlist(
            channel("c1", "u1-dead", "u1-slow", "u1-fast"),
            channel("c2", "u2-dead"),
            channel("c3", "u3-ok"),
        )
        store.save(
            LiveHealthResult(
                sourceId = "src",
                snapshot = LiveHealthSnapshot("src", now, 3, 2, 1, 300),
                channels = listOf(
                    LiveChannelHealth("c1", true, 300, 2, 3, "", now, mapOf("u1-dead" to -1, "u1-slow" to 800, "u1-fast" to 300)),
                    LiveChannelHealth("c2", false, null, 0, 1, "HTTP 404", now, mapOf("u2-dead" to -1)),
                    LiveChannelHealth("c3", true, 200, 1, 1, "", now, mapOf("u3-ok" to 200)),
                ),
            )
        )
        val display = store.apply("src", raw)
        assertEquals(listOf("c1", "c3"), display.channels.map { it.id })
        assertEquals(listOf("u1-fast", "u1-slow", "u1-dead"), display.channels.first().lines.map { it.url })
        assertEquals(listOf("c1", "c3"), display.groups.single().channels.map { it.id })

        val all = store.apply("src", raw, showAll = true)
        assertEquals(listOf("c1", "c2", "c3"), all.channels.map { it.id })
        assertEquals(listOf("u1-fast", "u1-slow", "u1-dead"), all.channels.first().lines.map { it.url })
        // 原始 playlist 不被修改
        assertEquals(listOf("u1-dead", "u1-slow", "u1-fast"), raw.channels.first().lines.map { it.url })
    }

    @Test
    fun liveHealthKeepsAllWhenEveryChannelIsDeadOrUnknown() {
        val store = LiveHealthStore(File(tempDir(), "live-health.json"))
        val raw = playlist(channel("c1", "u1"), channel("c2", "u2"))
        // 无体检数据：原样返回
        assertEquals(raw.channels.map { it.id }, store.apply("src", raw).channels.map { it.id })
        // 全部失效：保留原样，避免页面空白
        val now = System.currentTimeMillis()
        store.save(
            LiveHealthResult(
                "src", LiveHealthSnapshot("src", now, 2, 0, 2, null),
                listOf(
                    LiveChannelHealth("c1", false, null, 0, 1, "", now, mapOf("u1" to -1)),
                    LiveChannelHealth("c2", false, null, 0, 1, "", now, mapOf("u2" to -1)),
                ),
            )
        )
        assertEquals(listOf("c1", "c2"), store.apply("src", raw).channels.map { it.id })
    }

    @Test
    fun liveHealthStoreRoundTripsAndExpires() {
        val dir = tempDir()
        val file = File(dir, "live-health.json")
        val now = 5_000_000L
        val store = LiveHealthStore(file) { now }
        store.save(
            LiveHealthResult(
                "src", LiveHealthSnapshot("src", now, 1, 1, 0, 250),
                listOf(LiveChannelHealth("c1", true, 250, 1, 2, "", now, mapOf("u1" to 250, "u2" to -1))),
            )
        )
        val reloaded = LiveHealthStore(file) { now }
        val snapshot = reloaded.summary("src")
        assertNotNull(snapshot)
        assertEquals(1, snapshot!!.aliveChannels)
        assertEquals(250, snapshot.medianLatencyMs)
        val health = reloaded.channel("src", "c1")
        assertNotNull(health)
        assertEquals(250, health!!.lineLatencyMs["u1"])
        assertEquals(-1, health.lineLatencyMs["u2"])
        // 6 小时后过期
        assertNull(reloaded.summary("src", now + LiveChannelHealth.TTL_MS + 1))
    }
}
