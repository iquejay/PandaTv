package app.panda.tv.tvbox

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 播放页手选「夸克网盘」线路的快路径（QuarkOwnLookup）：
 * 命中转存记录 topFid 直接定位目录，跳过插件全盘 searchOwn；
 * 记录失效清理后按 Padas转存/分类 布局兜底。
 */
class QuarkOwnLookupTest {
    @get:Rule val temp = TemporaryFolder()

    private fun fileJson(vararg rows: Map<String, Any?>): String {
        val list = rows.joinToString(",") { row ->
            row.entries.joinToString(",", "{", "}") { (k, v) ->
                val value = when (v) {
                    is Boolean, is Number -> v.toString()
                    else -> "\"" + v.toString().replace("\"", "\\\"") + "\""
                }
                "\"$k\":$value"
            }
        }
        return """{"status":200,"data":{"list":[$list]}}"""
    }

    private fun row(fid: String, name: String, dir: Boolean, category: Int = if (dir) 0 else 1): Map<String, Any?> =
        mapOf("fid" to fid, "file_name" to name, "dir" to dir, "size" to 1024, "category" to category)

    private fun kit(responses: Map<String, String>, onRequest: (String) -> Unit = {}): QuarkShareKit {
        val store = CloudDriveStore(File(temp.root, "cloud-drives-${System.nanoTime()}.json"))
        store.save(CloudDriveProvider.QUARK, "__puus=test-cookie", "tester")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val pdir = req.url.queryParameter("pdir_fid").orEmpty()
            onRequest(pdir)
            val body = responses[pdir] ?: """{"status":500,"message":"not found"}"""
            Response.Builder()
                .request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(("application/json; charset=utf-8").toMediaType().let { body.toResponseBody(it) })
                .build()
        }.build()
        return QuarkShareKit(store, client)
    }

    private fun store(): QuarkTransferStore = QuarkTransferStore(File(temp.root, "quark-transfers-${System.nanoTime()}.json"))

    @Test
    fun `transfer record topFid resolves saved folder without scanning drive`() = runBlocking {
        val kit = kit(mapOf("dir-movie" to fileJson(row("v1", "曼 将 宏.2023.1080p.mp4", dir = false))))
        val store = store()
        store.put(QuarkTransferStore.Record(
            itemId = "35766491", itemTitle = "满江红", savedName = "沈腾2023满江红（2023）",
            topFid = "dir-movie", isDir = true, savedAt = 1L,
        ))
        val saved = QuarkOwnLookup.find(kit, store, "35766491", "满江红")
        assertNotNull(saved)
        assertEquals("dir-movie", saved!!.fid)
        assertTrue(saved.isFolder)
        assertEquals("沈腾2023满江红（2023）", saved.name)
        assertNotNull(store.get("35766491"))
    }

    @Test
    fun `deleted saved folder clears stale record and falls back to Padas layout`() = runBlocking {
        val requests = ArrayList<String>()
        val kit = kit(
            mapOf(
                "gone" to """{"status":200,"data":{"list":[]}}""",
                "0" to fileJson(row("padas", "Padas转存", dir = true), row("other", "其它", dir = true)),
                "padas" to fileJson(row("cat-movie", "电影", dir = true), row("cat-tv", "电视剧", dir = true)),
                "cat-movie" to fileJson(row("saved-entry", "沈腾2023满江红（2023）", dir = true)),
                "cat-tv" to fileJson(row("tv-entry", "另一部剧", dir = true)),
            ),
            onRequest = { requests.add(it) },
        )
        val store = store()
        store.put(QuarkTransferStore.Record(
            itemId = "35766491", itemTitle = "满江红", savedName = "旧目录",
            topFid = "gone", isDir = true, savedAt = 1L,
        ))
        val saved = QuarkOwnLookup.find(kit, store, "35766491", "满江红")
        assertNotNull(saved)
        assertEquals("saved-entry", saved!!.fid)
        assertTrue(saved.isFolder)
        assertNull("失效记录应被清理", store.get("35766491"))
        assertTrue("根目录应被读取", "0" in requests)
        assertFalse("已删目录不应被当成视频直接用", "gone" in requests.drop(1))
    }

    @Test
    fun `without record finds saved video file under Padas category`() = runBlocking {
        val kit = kit(
            mapOf(
                "0" to fileJson(row("padas", "Padas转存", dir = true)),
                "padas" to fileJson(row("cat-movie", "电影", dir = true)),
                "cat-movie" to fileJson(row("v-file", "满江红.2023.2160p.mp4", dir = false)),
            ),
        )
        val saved = QuarkOwnLookup.find(kit, store(), "9999", "满江红")
        assertNotNull(saved)
        assertEquals("v-file", saved!!.fid)
        assertFalse(saved.isFolder)
    }

    @Test
    fun `scoreName tolerates punctuation and partial titles`() {
        assertEquals(3, QuarkOwnLookup.scoreName("满江红（2023）", "满江红2023"))
        assertEquals(2, QuarkOwnLookup.scoreName("沈腾2023满江红（2023）", "满江红"))
        assertEquals(0, QuarkOwnLookup.scoreName("无关资源", "满江红"))
    }
}
