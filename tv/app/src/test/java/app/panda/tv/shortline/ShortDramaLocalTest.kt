package app.panda.tv.shortline

import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.net.PublicNetwork
import dev.openhongguo.Stream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

class ShortDramaLocalTest {

    // ------------------------------------------------------------ A 内核返回解析

    @Test
    fun kernelSearchParsesAndDropsIncompleteRows() {
        val body = """
            {"query":"短剧","count":3,"has_more":false,"results":[
              {"series_id":"7001","title":"闪婚","cover":"https://img/a.jpg","episode_cnt":68,"horiz_cover":"https://img/h.jpg"},
              {"series_id":"","title":"无 id 的行","episode_cnt":10},
              {"series_id":"7002","title":"  ","episode_cnt":10},
              {"series_id":"7003","title":"重生","horiz_cover":"https://img/b.jpg","episode_cnt":"12"}
            ]}
        """.trimIndent()
        val items = ShortLineKernelParser.parseSearch(body)
        assertEquals(2, items.size)
        assertEquals(ShortLineItem("7001", "闪婚", cover = "https://img/a.jpg", episodes = 68), items[0])
        assertEquals("https://img/b.jpg", items[1].cover)
        assertEquals(12, items[1].episodes)
        assertTrue(ShortLineKernelParser.parseSearch("{\"results\":[]}").isEmpty())
        assertTrue(ShortLineKernelParser.parseSearch("oops").isEmpty())
    }

    @Test
    fun kernelEpisodesSortByIndexAndNumberPositionally() {
        val body = """
            {"meta":{"series_id":"7001","title":"闪婚","cover":"https://img/c.jpg"},
             "episodes":[
               {"index":2,"vid":"v2","title":"第二集"},
               {"index":1,"vid":"v1","title":""},
               {"index":3,"vid":"v3","title":"大结局"}
             ]}
        """.trimIndent()
        assertEquals(listOf("v1", "v2", "v3"), ShortLineKernelParser.episodeVids(body))
        val detail = ShortLineKernelParser.parseDetail("7001", body)
        assertEquals("闪婚", detail.title)
        assertEquals("https://img/c.jpg", detail.cover)
        assertEquals(listOf(1, 2, 3), detail.episodes.map { it.number })
        assertEquals(listOf("第1集", "第二集", "大结局"), detail.episodes.map { it.label })
    }

    // ------------------------------------------------------------ B SDK 选流

    private fun stream(definition: String, url: String = "https://cdn/$definition.mp4", hls: Boolean = false, dash: Boolean = false, height: Int = 720) =
        Stream(definition, "", "bytevc1", 720, height, 0L, 0L, url, "", hls, dash, true, "cenc-aes-ctr")

    @Test
    fun sdkPickerPrefers720AndSkipsHlsDash() {
        val picked = ShortLineSdkPicker.pick(
            listOf(
                stream("1080p", height = 1080),
                stream("720p", hls = true),
                stream("720p", height = 720),
                stream("480p", height = 480),
            ),
        )
        assertEquals("720p", picked?.definition)
        assertEquals("https://cdn/720p.mp4", picked?.url)
    }

    @Test
    fun sdkPickerFallsBackToOtherDefinitionsAndRejectsEmpty() {
        assertEquals("1080p", ShortLineSdkPicker.pick(listOf(stream("1080p", height = 1080)))?.definition)
        assertNull(ShortLineSdkPicker.pick(listOf(stream("720p", dash = true), stream("480p", url = " "))))
        assertNull(ShortLineSdkPicker.pick(emptyList()))
    }

    // ------------------------------------------------------------ 本地条目 → 播放候选

    private val sampleItem = ShortLineItem(id = "7001", title = "闪婚", cover = "https://img/a.jpg", episodes = 3)

    @Test
    fun routeCarriesFeedCategoryIntoGenres() {
        val hot = ShortDramaRoute.toMediaItem(ShortLineKey.LOCAL_B, sampleItem.copy(category = ShortLineCategories.HOT))
        assertEquals(listOf(ShortLineCategories.HOT), hot.genres)
        val cat = ShortDramaRoute.toMediaItem(ShortLineKey.LOCAL_B, sampleItem.copy(category = "霸总"))
        assertEquals(listOf("霸总"), cat.genres)
        val plain = ShortDramaRoute.toMediaItem(ShortLineKey.LOCAL_B, sampleItem)
        assertTrue(plain.genres.isEmpty())
        // 分类词与分类 chip 对齐，且互不重复
        assertEquals(6, ShortLineCategories.KEYWORDS.size)
        assertEquals(ShortLineCategories.KEYWORDS.size + ShortLineCategories.EXTRA.size, (ShortLineCategories.KEYWORDS + ShortLineCategories.EXTRA).distinct().size)
    }

    @Test
    fun routeBuildsLocalMediaItemAndDecodesBack() {
        val media = ShortDramaRoute.toMediaItem(ShortLineKey.LOCAL_B, sampleItem)
        assertTrue(ShortDramaRoute.isShortDrama(media.id))
        assertEquals("闪婚", media.title)
        assertEquals(MediaType.TV, media.type)
        assertEquals(3, media.episodes)
        assertEquals("https://img/a.jpg", media.poster)
        val (origin, remote) = ShortDramaRoute.decode(media.id)!!
        assertEquals(ShortLineKey.LOCAL_B, origin)
        assertEquals("7001", remote)
        assertNull(ShortDramaRoute.decode("db-123"))
        assertNull(ShortDramaRoute.candidate(MediaItem("db-123", "x", MediaType.TV, emptyList())))
    }

    @Test
    fun routeCandidateCarriesTvBoxSiteAndRawIdsPerEpisode() {
        val media = ShortDramaRoute.toMediaItem(ShortLineKey.LOCAL_A, sampleItem)
        val candidate = ShortDramaRoute.candidate(media)
        assertNotNull(candidate)
        val line = candidate!!.lines.single()
        assertEquals(3, line.episodes.size)
        for ((i, ep) in line.episodes.withIndex()) {
            assertEquals(i + 1, ep.number)
            assertEquals("tvbox", ep.format)
            assertEquals("shortline:local-a", ep.tvBoxSiteKey)
            assertEquals("", ep.tvBoxPlayFlag)
            val (remote, number) = ShortLineProtocol.decodeRawId(ep.tvBoxRawId!!)
            assertEquals("7001", remote)
            assertEquals(i + 1, number)
        }
    }

    @Test
    fun routeSiteFallbackOnlyForShortLineKeys() {
        val site = ShortDramaRoute.siteFallback("shortline:local-b")
        assertNotNull(site)
        assertEquals("shortline:local-b", site!!.key)
        assertTrue(site.manualOnly)
        assertNull(ShortDramaRoute.siteFallback("tvbox:quark"))
        assertNull(ShortDramaRoute.siteFallback(null))
    }

    // ------------------------------------------------------------ 本机媒体出口（文件 + Range）

    @Test
    fun mediaServerServesFileWithRangesAnd404ForUnknownToken() {
        val server = ShortLineLocalMediaServer()
        val file = Files.createTempFile("shortline-media", ".mp4").toFile()
        try {
            file.writeBytes(ByteArray(100) { it.toByte() })
            val url = URL(server.registerFile(file))
            assertEquals("127.0.0.1", url.host)
            assertEquals("/proxy", url.path)
            assertTrue(url.port > 0)

            // 带 Range：206 + Content-Range + 精确字节
            val ranged = (url.openConnection() as HttpURLConnection).apply { setRequestProperty("Range", "bytes=10-19") }
            assertEquals(206, ranged.responseCode)
            assertEquals("bytes 10-19/100", ranged.getHeaderField("Content-Range"))
            val bytes = ranged.inputStream.use { it.readBytes() }
            assertEquals(10, bytes.size)
            assertEquals(10.toByte(), bytes[0])
            assertEquals(19.toByte(), bytes[9])

            // 不带 Range：200 全量
            val full = (url.openConnection() as HttpURLConnection)
            assertEquals(200, full.responseCode)
            assertEquals(100, full.inputStream.use { it.readBytes() }.size)

            // 未知令牌：404
            val missing = URL("http://127.0.0.1:${url.port}/proxy?t=nope")
            assertEquals(404, (missing.openConnection() as HttpURLConnection).responseCode)

            // 越界 Range：416
            val bad = (url.openConnection() as HttpURLConnection).apply { setRequestProperty("Range", "bytes=200-300") }
            assertEquals(416, bad.responseCode)
        } finally {
            server.stop()
            file.delete()
        }
    }

    // ------------------------------------------------------------ 播放层放行本机代理

    @Test
    fun loopbackProxyRecognitionOnlyAllowsLocalMediaServerShape() {
        assertTrue(PublicNetwork.isLoopbackProxy("http://127.0.0.1:18080/proxy?t=a1"))
        assertTrue(PublicNetwork.isLoopbackProxy("http://127.0.0.1:1/proxy?t=b7"))
        assertFalse(PublicNetwork.isLoopbackProxy("http://127.0.0.1:18080/proxy"))
        assertFalse(PublicNetwork.isLoopbackProxy("http://127.0.0.1:18080/stream?vid=1"))
        assertFalse(PublicNetwork.isLoopbackProxy("https://127.0.0.1:18080/proxy?t=a1"))
        assertFalse(PublicNetwork.isLoopbackProxy("http://192.168.1.2:18080/proxy?t=a1"))
        assertFalse(PublicNetwork.isLoopbackProxy("http://localhost:18080/proxy?t=a1"))
        assertFalse(PublicNetwork.isLoopbackProxy("http://example.com/proxy?t=a1"))
    }

    @Test
    fun loopbackProxyOpensLocalMediaWithRanges() {
        val server = ShortLineLocalMediaServer()
        val file = Files.createTempFile("shortline-loopback", ".mp4").toFile()
        try {
            file.writeBytes(ByteArray(64) { (it + 1).toByte() })
            val url = server.registerFile(file)
            val resp = PublicNetwork.openLoopbackProxy(url, headers = mapOf("Range" to "bytes=4-11"))
            try {
                assertEquals(206, resp.statusCode)
                assertEquals(8L, resp.contentLength)
                assertEquals("bytes 4-11/64", resp.contentRange)
                val bytes = resp.stream.use { it.readBytes() }
                assertEquals(8, bytes.size)
                assertEquals(5.toByte(), bytes[0])
                assertEquals(12.toByte(), bytes[7])
            } finally {
                resp.close()
            }
            // 非本机代理形态直接拒绝
            val rejected = runCatching { PublicNetwork.openLoopbackProxy("http://127.0.0.1:${URL(url).port}/other") }.exceptionOrNull()
            assertNotNull(rejected)
        } finally {
            server.stop()
            file.delete()
        }
    }
}
