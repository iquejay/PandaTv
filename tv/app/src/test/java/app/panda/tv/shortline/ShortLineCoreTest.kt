package app.panda.tv.shortline

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ShortLineCoreTest {

    private class FakeSource(
        override val key: ShortLineKey,
        var probeOk: Boolean = true,
        var items: List<ShortLineItem> = listOf(ShortLineItem("r1", "闪婚", episodes = 10)),
        var playResult: (String, Int) -> ShortLinePlay = { id, _ -> ShortLinePlay("https://cdn.example/$id.mp4", "mp4") },
        var searchFails: Boolean = false,
    ) : ShortLineSource {
        var playCalls = 0
        override suspend fun probe(): Boolean = probeOk
        override suspend fun search(keyword: String, page: Int): List<ShortLineItem> {
            if (searchFails) throw ShortLineException("search down")
            return items
        }
        override suspend fun detail(id: String): ShortLineDetail = ShortLineDetail(id, "t")
        override suspend fun play(id: String, episode: Int): ShortLinePlay {
            playCalls++
            return playResult(id, episode)
        }
    }

    // ------------------------------------------------------------ 协议解析 / 校验

    @Test
    fun protocolParsesEndpoints() {
        assertTrue(ShortLineProtocol.parseProbe("""{"ok":true,"version":"1"}"""))
        assertFalse(ShortLineProtocol.parseProbe("""{"ok":false}"""))
        assertFalse(ShortLineProtocol.parseProbe("not json"))

        val items = ShortLineProtocol.parseSearch(
            """{"list":[{"id":"a1","title":"闪婚","cover":"https://c/1.jpg","year":2025,"episodes":64},{"title":"缺id"},{"id":"b2","title":"二"}]}""",
        )
        assertEquals(listOf("a1", "b2"), items.map { it.id })
        assertEquals(64, items[0].episodes)
        assertEquals(2025, items[0].year)

        val detail = ShortLineProtocol.parseDetail(
            """{"id":"a1","title":"闪婚","cover":"c","episodes":[{"number":1,"label":"第1集","playUrl":"p1"},{"label":"第2集"}]}""",
        )
        assertEquals(2, detail.episodes.size)
        assertEquals(1, detail.episodes[0].number)
        assertEquals(2, detail.episodes[1].number)

        val play = ShortLineProtocol.parsePlay("""{"url":"https://x/v.m3u8","format":"hls","headers":{"Referer":"https://r"}}""")
        assertEquals("https://x/v.m3u8", play.url)
        assertEquals("https://r", play.headers["Referer"])
    }

    @Test
    fun directMediaValidationRejectsEncryptedAndNonHttp() {
        assertTrue(ShortLineProtocol.isDirectMediaUrl("https://cdn/a.mp4"))
        assertTrue(ShortLineProtocol.isDirectMediaUrl("http://127.0.0.1:8080/stream?vid=1", "mp4"))
        assertFalse(ShortLineProtocol.isDirectMediaUrl("https://cdn/a.mp4", "vvc"))
        assertFalse(ShortLineProtocol.isDirectMediaUrl("https://cdn/a?x=encrypted"))
        assertFalse(ShortLineProtocol.isDirectMediaUrl("ftp://cdn/a.mp4"))
        assertFalse(ShortLineProtocol.isDirectMediaUrl("https://cdn/a", "bytevc2"))
    }

    @Test
    fun idsRoundTrip() {
        val itemId = ShortLineProtocol.encodeItemId(ShortLineKey.LOCAL_B, "7712033187060255768")
        assertTrue(itemId.startsWith("sl:local-b|"))
        assertEquals("7712033187060255768", ShortLineProtocol.decodeRemoteId(itemId))
        assertNull(ShortLineProtocol.decodeRemoteId("own:abc"))

        val raw = ShortLineProtocol.encodeRawId("7712033187060255768", 3)
        val (remoteId, ep) = ShortLineProtocol.decodeRawId(raw)
        assertEquals("7712033187060255768", remoteId)
        assertEquals(3, ep)
        assertEquals("plain-id" to 5, ShortLineProtocol.decodeRawId("plain-id", 5))
    }

    // ------------------------------------------------------------ 互备链与状态机

    private fun failover(
        configured: (ShortLineKey) -> Boolean = { true },
        initial: Map<ShortLineKey, ShortLineHealth> = emptyMap(),
        clock: () -> Long = { 0L },
    ) = ShortLineFailover(registered = configured, clock = clock, initial = initial)

    @Test
    fun chainRotatesFromPreferredAndFiltersUnconfigured() {
        val f = failover(configured = { !it.requiresConfig || it == ShortLineKey.CLOUD })
        assertEquals(listOf(ShortLineKey.LOCAL_A, ShortLineKey.LOCAL_B, ShortLineKey.CLOUD), f.chain())
        assertEquals(listOf(ShortLineKey.LOCAL_B, ShortLineKey.CLOUD, ShortLineKey.LOCAL_A), f.chain(ShortLineKey.LOCAL_B))
        assertEquals(listOf(ShortLineKey.CLOUD, ShortLineKey.LOCAL_A, ShortLineKey.LOCAL_B), f.chain(ShortLineKey.CLOUD))
        assertEquals(ShortLineStatus.UNCONFIGURED, f.status(ShortLineKey.GATEWAY))
    }

    @Test
    fun probeSuccessActivatesFirstAvailableLineOnly() {
        val f = failover()
        f.onProbeSuccess(ShortLineKey.LOCAL_B)
        assertEquals(ShortLineKey.LOCAL_B, f.activeKey())
        assertEquals(ShortLineStatus.ACTIVE, f.status(ShortLineKey.LOCAL_B))
        // 链序更靠前的 local-a 探测通过后接管 ACTIVE，local-b 降为备用
        f.onProbeSuccess(ShortLineKey.LOCAL_A)
        assertEquals(ShortLineKey.LOCAL_A, f.activeKey())
        assertEquals(ShortLineStatus.STANDBY, f.status(ShortLineKey.LOCAL_B))
        // 链序靠后的线路通过只标备用，不抢 ACTIVE
        f.onProbeSuccess(ShortLineKey.CLOUD)
        assertEquals(ShortLineKey.LOCAL_A, f.activeKey())
        assertEquals(ShortLineStatus.STANDBY, f.status(ShortLineKey.CLOUD))
    }

    @Test
    fun threeLineFailuresTriggerUnavailableWithBackoff() {
        var now = 1_000L
        val f = failover(clock = { now })
        f.onLineFailure(ShortLineKey.LOCAL_A)
        f.onLineFailure(ShortLineKey.LOCAL_A, now)
        assertEquals(ShortLineStatus.STANDBY, f.status(ShortLineKey.LOCAL_A))
        f.onLineFailure(ShortLineKey.LOCAL_A, now)
        assertEquals(ShortLineStatus.UNAVAILABLE, f.status(ShortLineKey.LOCAL_A))
        assertEquals(now + 60_000L, f.snapshot()[ShortLineKey.LOCAL_A]!!.backoffUntil)

        // 退避期内不作为探测 / 起播候选
        now += 30_000L
        assertFalse(f.probeCandidates().contains(ShortLineKey.LOCAL_A))
        assertFalse(f.playOrder().contains(ShortLineKey.LOCAL_A))

        // 退避到期 → 可重探；再失败退避翻倍
        now += 31_000L
        assertTrue(f.probeCandidates().contains(ShortLineKey.LOCAL_A))
        f.onLineFailure(ShortLineKey.LOCAL_A, now)
        assertEquals(now + 120_000L, f.snapshot()[ShortLineKey.LOCAL_A]!!.backoffUntil)
        assertEquals(2, f.snapshot()[ShortLineKey.LOCAL_A]!!.unavailableCount)
        assertEquals(ShortLineFailover.MAX_BACKOFF_MS, ShortLineFailover.backoffMs(50))
    }

    @Test
    fun probeOrPlaySuccessClearsFailuresAndRecovers() {
        var now = 0L
        val f = failover(clock = { now })
        repeat(3) { f.onLineFailure(ShortLineKey.LOCAL_A, now) }
        assertEquals(ShortLineStatus.UNAVAILABLE, f.status(ShortLineKey.LOCAL_A))
        f.onProbeSuccess(ShortLineKey.LOCAL_A, now)
        assertEquals(ShortLineStatus.ACTIVE, f.status(ShortLineKey.LOCAL_A))
        assertEquals(0, f.snapshot()[ShortLineKey.LOCAL_A]!!.failures)
        assertEquals(0, f.snapshot()[ShortLineKey.LOCAL_A]!!.unavailableCount)
        assertEquals(0L, f.snapshot()[ShortLineKey.LOCAL_A]!!.backoffUntil)
    }

    @Test
    fun manualSelectionOnlyChangesPreference() {
        val f = failover()
        f.onProbeSuccess(ShortLineKey.LOCAL_A)
        f.selectPreferred(ShortLineKey.GATEWAY)
        assertEquals(ShortLineKey.GATEWAY, f.preferred)
        assertEquals(ShortLineKey.GATEWAY, f.chain().first())
        assertEquals(ShortLineKey.LOCAL_A, f.activeKey())
    }

    @Test
    fun playOrderPutsActiveFirstThenChainOrder() {
        var now = 0L
        val f = failover(clock = { now })
        f.onProbeSuccess(ShortLineKey.LOCAL_B)
        assertEquals(listOf(ShortLineKey.LOCAL_B, ShortLineKey.LOCAL_A, ShortLineKey.GATEWAY, ShortLineKey.CLOUD), f.playOrder())
        repeat(3) { f.onLineFailure(ShortLineKey.LOCAL_A, now) }
        assertEquals(listOf(ShortLineKey.LOCAL_B, ShortLineKey.GATEWAY, ShortLineKey.CLOUD), f.playOrder())
    }

    // ------------------------------------------------------------ 探测三连

    @Test
    fun probeRequiresReachableSearchAndPlayableStream() = runBlocking {
        val bad = FakeSource(ShortLineKey.LOCAL_A, probeOk = false)
        assertFalse(ShortLineProbe.run(bad).ok)
        val empty = FakeSource(ShortLineKey.LOCAL_A, items = emptyList())
        assertFalse(ShortLineProbe.run(empty).ok)
        val encrypted = FakeSource(ShortLineKey.LOCAL_A, playResult = { _, _ -> ShortLinePlay("https://x/e.mp4", "bytevc2") })
        val failed = ShortLineProbe.run(encrypted)
        assertFalse(failed.ok)
        assertTrue(failed.reason.contains("非明文"))
        val good = FakeSource(ShortLineKey.LOCAL_A)
        val ok = ShortLineProbe.run(good)
        assertTrue(ok.ok)
        assertEquals(1, good.playCalls)
    }

    // ------------------------------------------------------------ 起播兜底顺延

    // ------------------------------------------------------------ 首页推荐流默认实现（关键词分页退回）

    @Test
    fun defaultFeedFallsBackToKeywordSearchPages() = runBlocking {
        val pages = mapOf(
            1 to listOf(ShortLineItem("a", "A")),
            2 to listOf(ShortLineItem("b", "B")),
            3 to emptyList<ShortLineItem>(),
        )
        val calls = ArrayList<Pair<String, Int>>()
        val src = object : ShortLineSource {
            override val key = ShortLineKey.GATEWAY
            override suspend fun probe() = true
            override suspend fun search(keyword: String, page: Int): List<ShortLineItem> {
                calls.add(keyword to page)
                return pages[page].orEmpty()
            }
            override suspend fun detail(id: String) = ShortLineDetail(id, "t")
            override suspend fun play(id: String, episode: Int) = ShortLinePlay("https://cdn/a.mp4", "mp4")
        }
        val first = src.feed("")
        assertEquals(listOf("a"), first.items.map { it.id })
        assertEquals("2", first.cursor)
        val second = src.feed(first.cursor)
        assertEquals(listOf("b"), second.items.map { it.id })
        assertEquals("3", second.cursor)
        val third = src.feed(second.cursor)
        assertTrue(third.items.isEmpty())
        assertEquals("", third.cursor)
        assertEquals(listOf(ShortLineSource.HOME_KEYWORD to 1, ShortLineSource.HOME_KEYWORD to 2, ShortLineSource.HOME_KEYWORD to 3), calls)
    }

    @Test
    fun playBridgeFallsBackToNextLineWithSameEpisode() = runBlocking {
        var now = 0L
        val f = failover(clock = { now })
        f.onProbeSuccess(ShortLineKey.LOCAL_A, now)
        val calls = ArrayList<String>()
        val a = FakeSource(ShortLineKey.LOCAL_A, playResult = { _, _ ->
            calls.add("local-a")
            throw ShortLineException("timeout")
        })
        val b = FakeSource(ShortLineKey.LOCAL_B, playResult = { id, ep ->
            calls.add("local-b:${id}:${ep}")
            ShortLinePlay("https://cdn/$id/$ep.mp4", "mp4")
        })
        val bridge = ShortLinePlayBridge(f, { key -> if (key == ShortLineKey.LOCAL_A) a else if (key == ShortLineKey.LOCAL_B) b else null }, { now })
        val rawId = ShortLineProtocol.encodeRawId("remote-1", 7)
        val (play, used) = bridge.play(rawId)
        assertEquals(ShortLineKey.LOCAL_B, used)
        assertEquals("https://cdn/remote-1/7.mp4", play.url)
        assertEquals(listOf("local-a", "local-b:remote-1:7"), calls)
        // local-a 记一次失败但未达 3 次，仍可用；local-b 成功清零
        assertEquals(1, f.snapshot()[ShortLineKey.LOCAL_A]!!.failures)
        assertEquals(0, f.snapshot()[ShortLineKey.LOCAL_B]!!.failures)
        // 失败计数未达 3 次：LOCAL_A 仍是生效线路（下一次起播仍先试 A，累计 3 次才退避下线）
        assertEquals(ShortLineKey.LOCAL_A, f.activeKey())
    }

    @Test
    fun playBridgeSkipsNonPlayableAndThrowsWhenAllFail() = runBlocking {
        val f = failover()
        f.onProbeSuccess(ShortLineKey.LOCAL_A)
        val a = FakeSource(ShortLineKey.LOCAL_A, playResult = { _, _ -> ShortLinePlay("https://x/enc.mp4", "vvc") })
        val b = FakeSource(ShortLineKey.LOCAL_B, playResult = { _, _ -> throw ShortLineException("quota") })
        val bridge = ShortLinePlayBridge(f, { key -> if (key == ShortLineKey.LOCAL_A) a else if (key == ShortLineKey.LOCAL_B) b else null })
        try {
            bridge.play(ShortLineProtocol.encodeRawId("r", 1))
            fail("expected failure")
        } catch (e: ShortLineException) {
            assertTrue(e.message!!.contains("quota"))
        }
        assertEquals(1, f.snapshot()[ShortLineKey.LOCAL_A]!!.failures)
        assertEquals(1, f.snapshot()[ShortLineKey.LOCAL_B]!!.failures)
    }
}
